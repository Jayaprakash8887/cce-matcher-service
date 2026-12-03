# Flow Diagrams

This document provides detailed sequence and flow diagrams for all major workflows in the CCE Matcher Service.

---

## 1. Inbound Clinical Event Processing (End-to-End)

This is the primary workflow — processing a clinical event from Kafka through the entire matcher engine pipeline.

```mermaid
sequenceDiagram
    autonumber
    participant EHR as CCE Collector Service
    participant Kafka as Apache Kafka
    participant Consumer as InboundEventConsumer
    participant FacilityRef as FacilityService
    participant Engine as MatcherEngine
    participant EventLog as MatcherEventLogService
    participant TriggerMatch as TriggerMatchingService
    participant Parser as PlanDefinitionParser
    participant ExprEval as FhirExpressionEvaluator<br/>(JSONLogic + FHIRPath)
    participant ProtoInst as ProtocolInstanceService
    participant StepInst as StepInstanceService
    participant FollowUps as OrderViolationDetector,<br/>ProgressiveInstantiationService,<br/>MandatoryStepBackfillService
    participant Intel as IntelligenceActionEvaluator
    participant DB as PostgreSQL

    EHR->>Kafka: Publish clinical event<br/>(CloudEvents v1.0)
    Kafka->>Consumer: Poll cce.events.inbound
    Consumer->>Consumer: Set MDC correlationId

    rect rgb(235, 245, 235)
        Note over Consumer,DB: Facility Registration (best-effort, non-fatal)
        Consumer->>FacilityRef: upsertFacility(cloudEvent)
        FacilityRef->>DB: SELECT facility by facility_id
        alt Facility not yet known
            FacilityRef->>DB: INSERT INTO facility
        else Facility name changed
            FacilityRef->>DB: UPDATE facility SET facility_name
        end
        Note over Consumer,FacilityRef: Failure is swallowed — matcher<br/>processing continues regardless
    end

    Consumer->>Engine: processInboundEvent(cloudEvent)

    rect rgb(240, 248, 255)
        Note over Engine,DB: Step 1 — Idempotency Check
        Engine->>EventLog: isDuplicate(cloudeventsId, source)
        EventLog->>DB: SELECT EXISTS(cloudeventsId, source)
        DB-->>EventLog: true/false
        EventLog-->>Engine: isDuplicate result
    end

    alt Duplicate Event
        Engine-->>Consumer: Skip (increment duplicate counter)
    else New Event
        rect rgb(245, 255, 245)
            Note over Engine,DB: Step 2 — Record Event
            Engine->>EventLog: recordEvent(cloudEvent, ZERO_MATCH)
            EventLog->>DB: INSERT INTO matcher_event_log
            DB-->>EventLog: MatcherEventLog entity
            EventLog-->>Engine: eventLog
        end

        rect rgb(255, 248, 240)
            Note over Engine: Step 3 — Extract Resource Info
            Engine->>Engine: ResourceTypeDetector.detect(data)
            Engine->>Engine: extractCodes(data)
            Note over Engine: Extracts codes from code, class, serviceType,<br/>clinicalStatus, verificationStatus, type, category,<br/>identifier and status fields
        end

        rect rgb(248, 240, 255)
            Note over Engine,DB: Step 4 — Tier 1 Structural Match
            Engine->>TriggerMatch: findStructuralMatches(resourceType, codes)
            TriggerMatch->>DB: SELECT FROM trigger_index<br/>WHERE resource_type AND code (GROUP BY + HAVING)
            DB-->>TriggerMatch: List<MatchedStep>
            TriggerMatch-->>Engine: structural matches
        end

        rect rgb(255, 245, 245)
            Note over Engine,ExprEval: Step 5 — Tier 2 Condition Evaluation
            loop For each structural match
                Engine->>Parser: extractSteps(planDefinition)<br/>(cached per protocolDefinitionId for this event)
                Parser-->>Engine: List<StepMetadata>
                alt Action's trigger has no condition
                    Engine->>Engine: Accept match as-is
                else Trigger has a condition
                    Engine->>ExprEval: evaluate(language, expression, eventData)
                    ExprEval-->>Engine: boolean
                end
            end
            Note over Engine,ExprEval: Condition-only triggers (no data[], scenario F3)<br/>are also evaluated here for every inbound event
            Engine->>TriggerMatch: getConditionOnlyTriggers()
            TriggerMatch-->>Engine: List<ConditionOnlyTrigger>
            loop For each condition-only trigger
                Engine->>ExprEval: evaluate(language, expression, eventData)
                ExprEval-->>Engine: boolean
            end
        end

        rect rgb(240, 255, 240)
            Note over Engine,Intel: Step 6 — Process Result
            alt One or more matches
                loop For each matched (protocolDefinitionId, actionId)
                    Engine->>ProtoInst: enrollPatient(patientId, protocolDef, occurredAt)
                    Note over ProtoInst: Idempotent — returns the existing ACTIVE<br/>instance if the patient is already enrolled
                    ProtoInst->>DB: Find or create ProtocolInstance
                    DB-->>ProtoInst: ProtocolInstance
                    ProtoInst-->>Engine: protocolInstance

                    Engine->>Engine: resolveOccurredAt(event)<br/>(clinical time from payload → envelope time → now)
                    Engine->>StepInst: stepInstanceForEvent(protocolInstance, actionId, now, occurredAt)
                    Note over StepInst: In a group: the group instance first (StepGroupService),<br/>then the step's open instance there. Outside any group:<br/>the open instance whose due date is nearest occurredAt
                    alt No open step instance
                        StepInst->>DB: INSERT INTO step_instance (step_status=NOT_STARTED, sla_status=NULL, due now)
                    end

                    Engine->>StepInst: completeStepInstance(stepInstance, eventLogId, source, occurredAt)
                    Note over StepInst: Records the completion only: sets completed_at (clinical time,<br/>clamped to now). Does NOT set sla_status —<br/>timeliness is the Step SLA Service's call
                    StepInst->>DB: UPDATE step_instance SET step_status=COMPLETED,<br/>completed_at, matched_event_id

                    Engine->>FollowUps: what follows the completion, in order (see §9):<br/>detectOrderViolations → instantiateDependents → backfillMissingMandatorySteps
                    Note over FollowUps: Run by MatcherEngine on the enrollment read under its lock<br/>(EnrollmentLoader.lockAndLoad)

                    Engine->>Intel: evaluateOnCompletion(stepInstance, eventPayload)

                end
                Engine->>EventLog: updateStatus(eventLog, MATCHED)
            else No Matches
                Note over Engine,EventLog: eventLog was already recorded with ZERO_MATCH<br/>in Step 2 — no further status update needed
            end
        end
    end

    Consumer->>Kafka: Acknowledge offset
```

## 2. Protocol Read Model & Cache Reconciliation

Matcher does not load protocols. `protocol_definition`, `trigger_index` and `action_definition` are
written by the CCE Protocol Service. Matcher only reads them.

Tier 1 reads `trigger_index` per event, so it needs no warm-up. Condition-only triggers have no
`data[]` to index. They live only in memory. So they are derived from the stored definitions, at startup
and then on a timer.

```mermaid
sequenceDiagram
    autonumber
    participant Mgmt as CCE Protocol<br/>Service
    participant DB as PostgreSQL
    participant Timer as Startup + refresh timer
    participant PDS as ProtocolDefinitionService
    participant Parser as PlanDefinitionParser
    participant TMS as TriggerMatchingService

    Mgmt->>DB: INSERT protocol_definition + trigger_index
    Note over Mgmt,DB: Owned entirely by the management service

    Timer->>PDS: refreshProtocolCaches()
    PDS->>DB: findFingerprintsByStatus(ACTIVE)
    DB-->>PDS: (id, updated_at) only — no JSONB
    PDS->>PDS: drop ids no longer ACTIVE
    loop per new or changed definition
        PDS->>DB: findById(id)
        DB-->>PDS: full definition
        PDS->>Parser: parse(definition) + extractConditionOnlyTriggers
        alt Parses
            Parser-->>PDS: condition-only triggers
            PDS->>TMS: registerConditionOnlyTriggers(id, triggers)
        else Unparseable
            Parser-->>PDS: throws
            PDS->>PDS: log ERROR and skip<br/>(one bad row must not starve the rest)
        end
    end
```

Matcher never writes these rows. It has no local mutation to invalidate on. So the same
reconciliation runs on a timer (`cce.protocol.refresh-interval-ms`, default 60s). It converges all three
cases within one interval:

| Change by the management service | Tier 1 (`trigger_index`) | Condition-only + parsed caches |
|---|---|---|
| Protocol published | Immediate (read per event) | Registered on next refresh |
| Protocol retired / deleted | Immediate (rows gone) | Dropped on next refresh |
| Definition modified in place | Immediate | Re-derived on next refresh, detected via `updated_at` |

A refresh that finds nothing changed reads only `(id, updated_at)`. A definition's JSONB is fetched and
re-parsed only when its stamp moves or its id is new. Each instance polls independently. The caches are
per-process, so no leasing is needed.

> **Note:** in-place modification is detected through `updated_at`. So a writer that edits `definition`
> without advancing that column will not be picked up. Publishing and retiring are detected regardless,
> since those change which ids are `ACTIVE`.
>
> **Possible refinement:** a `protocol.published` Kafka event would cut the window from one interval to
> near-zero. It would supplement this sweep rather than replace it. Without the sweep, an event that is
> missed while a consumer is down would leave the cache stale indefinitely. So the periodic
> reconciliation stays as the backstop.

## 3. Time-Driven SLA Transitions (owned elsewhere)

Matcher schedules these but does not apply them:

- Creating a step writes one `step_sla_state_transition` row per deadline.
- Completing one on time adds a `MET_CONDITION_REACHED` row whose `process_by` is that `completed_at`.

The CCE Step SLA Service does three things with each row:

1. It claims the row once its `next_attempt_at` has passed. This is one gate, and nothing is fetched early.
2. It applies the `sla_status` change.
3. It records the `OVERDUE` / `MISSED` deviation where there was a breach.

There is no Kafka hop. The two services meet on the table, with one writer per column. See
[Architecture Overview §1.1](architecture-overview.md#11-sla-transition-evaluation-contract).

```mermaid
sequenceDiagram
    participant Matcher as CCE Matcher Service
    participant DB as PostgreSQL (shared)
    participant Eval as CCE Step SLA Service

    Matcher->>DB: createStep + INSERT step_sla_state_transition (same tx)
    Note over Matcher,DB: One row per deadline present — a step with no<br/>tolerance-days gets no MISSED row, an optional step gets none at all
    Matcher->>DB: completeStepInstance + INSERT MET_CONDITION_REACHED (same tx)
    Note over Matcher,DB: Only when completed_at beat the step's due_date;<br/>process_by = completed_at, so the row is due at once

    loop Polling interval
        Eval->>DB: Claim rows WHERE is_processed = FALSE<br/>AND next_attempt_at <= now() FOR UPDATE SKIP LOCKED
        Eval->>DB: Read step_status / completed_at / due_date to reach the verdict
        alt Deadline row, step NOT_STARTED
            Eval->>DB: UPDATE sla_status + INSERT deviation
        else Deadline row, step COMPLETED at or past process_by
            Eval->>DB: UPDATE sla_status + INSERT deviation — recorded, but late
        else Deadline row, step COMPLETED before process_by
            Eval->>DB: Consume the row — nothing breached
        else MET_CONDITION_REACHED, completed_at &lt; due_date
            Eval->>DB: UPDATE sla_status = MET — no deviation
        end
        Eval->>DB: UPDATE …SET is_processed = true (same tx)
    end
```

## 4. Protocol Enrollment Flow

```mermaid
flowchart TD
    A["Inbound Event<br/>Matched to Protocol Definition Action"] --> B{"Patient has<br/>active protocol?"}

    B -->|"Yes"| C["Return existing<br/>ProtocolInstance"]
    B -->|"No"| D["Create new<br/>ProtocolInstance"]

    D --> E["Set status = ACTIVE"]
    E --> F["Set enrolledAt = clinical occurrence time<br/>(resolveOccurredAt: payload → envelope → now)"]
    F --> G["Link to ProtocolDefinitionEntity"]
    G --> H["Set protocolCanonical = url|version"]

    C --> I["Check for existing<br/>active step"]
    H --> I

    I -->|"Active step exists<br/>for this actionId"| J["Use existing<br/>StepInstance"]
    I -->|"No active step"| K["Create new<br/>StepInstance"]

    K --> L["Calculate repeatIndex"]
    L --> N["Create StepInstance — step_status = NOT_STARTED,<br/>sla_status = NULL (nothing judged yet)<br/>+ schedule its SLA transition rows (see §3)"]

    J --> P["completeStepInstance()"]
    N --> P

    P --> SS["step_status = COMPLETED<br/>(the event arrived — always set)"]
    SS --> W["Set completedAt, completedBySource,<br/>matchedEventId<br/>(completedAt = clinical occurrence time)"]
    W --> Q{"completedAt &lt; dueDate?"}

    Q -->|"yes — the work beat the deadline"| MET["Schedule MET_CONDITION_REACHED<br/>process_by = completedAt, so it is due at once"]
    Q -->|"no, or no dueDate, or optional"| NONE["Schedule nothing —<br/>the step's own deadline rows already carry it"]

    MET --> X["Record the transition in step_instance_history"]
    NONE --> X
    X --> Y["Step SLA Service applies the rows<br/>and writes sla_status"]
```

**`sla_status` is not written here.** This service records that the work happened and when. It also
schedules the verdict. The Step SLA Service reaches it.

- `step_status` answers *did the work happen?* It is always `COMPLETED` here.
- `sla_status` answers *was it on time?* It arrives a cycle later.

So a row can legitimately read `COMPLETED` + `MISSED`. This means the work was done, but only after the
step had been written off.

> There is no `EARLY` or `ON_TIME` status. The 1.x schema had a separate `completion_status` column with
> `EARLY`/`ON_TIME`/`LATE`. `V2` drops it, because the pair above already expresses it:
>
> - `COMPLETED`+`MET` is on time.
> - `COMPLETED`+`OVERDUE`/`MISSED` is late.
>
> See
> [`SlaStatus`](https://github.com/openphc/cce-common-util/blob/release-2.0.0/docs/data-dictionary.md#slastatus) for the full value reference.

## 5. Deviation Detection & Recording

Matcher records exactly one deviation type, `ORDER_VIOLATION`. It is detected on completion. The
time-driven `OVERDUE` and `MISSED` deviations are recorded by the CCE Step SLA Service (§3). That service
also owns intelligence evaluation for them.

The rule follows the order events reach CCE, not clinical times. A step completed while a mandatory
predecessor is still outstanding gets an `ORDER_VIOLATION` at once. Steps done in the right order but
delivered the other way round get a violation, and it stays. Steps done out of order but delivered in
the right order get none. See
[Architecture Overview §6.1](architecture-overview.md#61-step-instance) and the
[known issue](https://github.com/openphc/cce-step-sla-service/blob/release-2.1.0/docs/known-issues.md#3-order-violations-follow-the-order-events-reach-cce-matcher-service).

> **Intelligence action evaluation** is triggered after the deviation is recorded. See §6 for the full intelligence pipeline flow.

```mermaid
flowchart TD
    T2["After completeStepInstance(): a must-predecessor is still outstanding<br/>(OrderViolationDetector, run by MatcherEngine)"]
    T2 -->|"type=ORDER_VIOLATION<br/>+ incompletePrerequisites metadata"| RD

    RD["DeviationRecorder.recordDeviation()"]
    RD --> D1["Build Deviation: type, detectedAt = now(),<br/>metadata from the caller,<br/>linked to the StepInstance (the enrolment is reached through it)"]
    D1 --> D6["Persist to DB<br/>(deviation_step_type_key: one per step and type)"]
    D6 --> D8["Caller evaluates intelligence actions<br/>(IntelligenceActionEvaluator)"]
```

## 6. Intelligence Action Evaluation & Trigger Publishing

This flow is triggered after an `ORDER_VIOLATION` is detected or after a step is completed. (`OVERDUE`/`MISSED` deviations are raised by the CCE Step SLA Service, which owns intelligence evaluation for them.) The `IntelligenceActionEvaluator` evaluates PlanDefinition intelligence action conditions and publishes intelligence events.

```mermaid
sequenceDiagram
    autonumber
    participant Trigger as Deviation Detection /<br/>Step Completion
    participant Evaluator as IntelligenceActionEvaluator
    participant Parser as PlanDefinitionParser
    participant ExprEval as FhirExpressionEvaluator
    participant ActionDefSvc as ActionDefinitionService
    participant Producer as IntelligenceTriggerProducer
    participant Kafka as Apache Kafka
    participant DB as PostgreSQL

    Trigger->>Evaluator: evaluateOnDeviation(step, deviation)<br/>or evaluateOnCompletion(step, eventPayload)

    rect rgb(240, 248, 255)
        Note over Evaluator,Parser: Step 1 — Resolve plan definition & find intelligence actions
        Evaluator->>Parser: parsedProtocolCache.get(protocolDef)
        Note over Evaluator,Parser: Shared cache of flattened steps + dependency graph,<br/>keyed by protocolDefinitionId (see §2)
        Parser-->>Evaluator: ParsedProtocol
        Evaluator->>Evaluator: ParsedProtocol.step(step.actionId),<br/>read its intelligenceActions()
    end

    rect rgb(245, 255, 245)
        Note over Evaluator,ExprEval: Step 2 — Build context & evaluate conditions
        Evaluator->>Evaluator: Build runtime context<br/>(stepStatus, slaStatus, actionId, repeatIndex, dueDate)<br/>plus deviationType/daysOverdue on the deviation path

        loop For each intelligence action
            Evaluator->>ExprEval: evaluate(action.language,<br/>action.expression, context)
            ExprEval-->>Evaluator: boolean

            alt Condition is true
                rect rgb(255, 248, 240)
                    Note over Evaluator,Kafka: Step 3 — Resolve, record, publish
                    Evaluator->>ActionDefSvc: resolveByCanonical(action.definitionCanonical)
                    ActionDefSvc->>DB: SELECT FROM action_definition
                    DB-->>ActionDefSvc: ActionDefinition

                    alt ActionDefinition not found
                        ActionDefSvc-->>Evaluator: null
                        Evaluator->>Evaluator: Log warning, skip action
                    else ActionDefinition found
                        ActionDefSvc-->>Evaluator: ActionDefinition
                        Evaluator->>DB: INSERT IntelligenceEventLog<br/>(published=false,<br/>eventPayload, triggerReason,<br/>stepActionId, evaluationExpression,<br/>evaluationContext)
                        DB-->>Evaluator: IntelligenceEventLog

                        Evaluator->>Evaluator: Build IntelligenceTriggerEvent
                        Evaluator->>Producer: publishAndConfirm(event)
                        Producer->>Kafka: Send to cce.intelligence.triggers<br/>(key: intelligenceEventId)
                        Kafka-->>Producer: Ack (or timeout)

                        Evaluator->>DB: UPDATE IntelligenceEventLog<br/>(published=true, publishedAt=now())<br/>only if the broker acknowledged
                        Evaluator->>DB: UPDATE deviation<br/>(intelligenceEventId=UUID)
                    end
                end
            else Condition is false
                Note over Evaluator: Skip action
            end
        end
    end

    Evaluator-->>Trigger: List<IntelligenceEventLog>
```

### Intelligence Event Content Assembly

`IntelligenceTriggerEvent` is a flat domain message. Every field below is a real field on it. The
richer per-execution context (deviation id, evaluation expression, evaluated context) is written to
`intelligence_event_log`, not onto the event.

```mermaid
flowchart TD
    subgraph "Input Sources"
        STEP["StepInstance<br/>(stepStatus, slaStatus, actionId)"]
        PI["ProtocolInstance<br/>(patientId, protocolCanonical, protocolDefinitionId)"]
        RULE["IntelligenceActionInfo<br/>(severity, intelligenceDestination)"]
        ACTDEF["ActionDefinition<br/>(id, actionType)"]
        EVT["Inbound CloudEvent<br/>(data)"]
        LOG["IntelligenceEventLog<br/>(id, assigned on insert)"]
    end

    subgraph "IntelligenceTriggerEvent"
        E_ID["id: UUID (new)"]
        E_IEID["intelligenceEventId"]
        E_SUBJECT["subject: patientId"]
        E_ADID["actionDefinitionId"]
        E_PDID["protocolDefinitionId"]
        E_AT["actionType"]
        E_SEV["severity"]
        E_DEST["intelligenceDestination"]
        E_STS["stepStatus"]
        E_SS["slaStatus"]
        E_AID["actionId"]
        E_PC["protocolCanonical"]
        E_DAT["detectedAt"]
        E_PAY["eventPayload"]
    end

    STEP --> E_STS
    STEP --> E_SS
    STEP --> E_AID
    PI --> E_SUBJECT
    PI --> E_PC
    PI --> E_PDID
    RULE --> E_SEV
    RULE --> E_DEST
    ACTDEF --> E_ADID
    ACTDEF --> E_AT
    EVT --> E_PAY
    LOG --> E_IEID
```

> `intelligenceEventId` is the `intelligence_event_log` row id. It is filled in after the row is inserted.
> It is used for cross-service correlation. It is also the Kafka message key.

## 7. Kafka Consumer Error Handling

```mermaid
flowchart TD
    A["Kafka delivers message"] --> B["Consumer receives message"]
    B --> C{"Deserialization OK?"}
    C -->|"No"| D["ErrorHandlingDeserializer<br/>wraps error"]
    D --> D2["Route to DLQ"]

    C -->|"Yes"| F["Set MDC correlationId"]
    F --> G["Delegate to service"]
    G --> H{"Processing OK?"}
    H -->|"Yes"| I["Acknowledge offset"]
    H -->|"No"| J["Increment error counter"]
    J --> K{"Retries remaining?<br/>(default: 3)"}
    K -->|"Yes"| L["Wait backoff (1s)"]
    L --> G
    K -->|"No"| M["Publish to &lt;topic&gt;.dlq"]
    M --> N["Acknowledge original offset"]
    N --> O["Log DLQ routing"]
```

## 8. Flat Sub-Step Processing

All steps (including those originally nested in `action.action[]`) are treated as peers. Nested step-type actions are flattened at parse time with `relatedSteps` linking them to their parent. No separate sub-step routing is needed. The standard matching and completion flow handles them uniformly.

```mermaid
flowchart TD
    MATCH["Tier 1/2 match returns actionId"] --> NORMAL["Standard step processing<br/>(Section 1, Step 6)"]
    NORMAL --> COMPLETE["completeStepInstance(stepInstance)"]
    COMPLETE --> DEPS["ProgressiveInstantiationService.instantiateDependents()<br/>(find steps declaring this step id as their prerequisite)"]
    DEPS --> CREATED["Create dependent steps (NOT_STARTED, sla NULL)"]
    CREATED --> BACKFILL["MandatoryStepBackfillService.backfillMissingMandatorySteps()<br/>(see 'Unrecorded Mandatory Predecessor Backfill' below)"]
```

### Dependent Step Creation on Completion

A `relatedAction` is written on the later step, and names the step it follows, with `after-end`, the only supported relationship. So the steps that follow a completed step come from the graph built by `PlanDefinitionParser.buildDependencyGraph()`.

When any step completes, progressive instantiation (`ProgressiveInstantiationService.instantiateDependents()`) does two things:

1. It looks up the steps that depend on the completed step and creates them. Their due dates are taken from the offset on the edge between them.
2. It then opens the mandatory groups that follow the completed step. For now there are none: every group is optional, and an optional group isn't opened by a step it follows (plan point 11).

```mermaid
flowchart TD
    START["instantiateDependents(enrollment, completedStepInstance)"] --> FIND["graph.successorsOf(completed step):<br/>the steps whose relatedAction<br/>names the completed step"]
    FIND --> LOOP{"For each dependent step"}
    LOOP --> MUST{"dependent step's<br/>requiredBehavior == must?"}
    MUST -->|"No (could / unspecified)"| SKIP2["Skip pre-creation — a dangling row could later go<br/>MISSED even though its event never arrives;<br/>created on the fly if its own trigger fires"]
    MUST -->|"Yes"| FANIN{"Any OTHER prerequisite still outstanding<br/>(NOT_STARTED + sla NULL/OVERDUE)?"}
    FANIN -->|"Yes"| SKIP3["Defer — that prerequisite's own completion<br/>re-runs this, so the due date anchors to<br/>the LAST prerequisite to finish"]
    FANIN -->|"No"| GROUP{"In a group: a group instance it can join?<br/>(StepGroupService.groupInstanceForWork)"}
    GROUP -->|"No — a calendar-day group<br/>with no cycle yet"| SKIP4["Skip — only an event of its own<br/>opens a calendar-day cycle"]
    GROUP -->|"Yes, or outside any group"| DEDUP{"A step instance for this step already<br/>exists where it would go?"}
    DEDUP -->|"Yes"| SKIP["Skip — avoid duplicate<br/>(created reactively via its own trigger,<br/>by a redelivered predecessor, or by its group opening)"]
    DEDUP -->|"No"| CALC["Calculate due date from the dependent step's own<br/>offset + relationship<br/>(after-end → completedAt [clinical time];<br/>after-start, only in protocols stored earlier → dueDate)"]
    CALC --> RECURRING{"TimingInfo.count > 1?"}

    RECURRING -->|"Yes"| MULTI["Create N recurring instances with staggered due dates"]
    RECURRING -->|"No"| SINGLE["createStep(dependent, due, missed) — sla NULL<br/>+ schedules its transition rows"]

    MULTI --> NEXT["Continue to next"]
    SINGLE --> NEXT
    SKIP --> NEXT
    SKIP2 --> NEXT
    SKIP3 --> NEXT
    SKIP4 --> NEXT
    NEXT --> LOOP
    LOOP -->|"Done"| GROUPS["Open the mandatory groups that follow it<br/>(StepGroupService.openFollowingGroup)<br/>none for now: every group is optional"]
    GROUPS --> END["Return"]
```

### Unrecorded Mandatory Predecessor Backfill (MandatoryStepBackfillService)

Progressive instantiation only works *forward*. So a step created reactively from its own trigger leaves the mandatory steps that should have preceded it with no `step_instance` row. Those steps are invisible in two places:

- in the journey view ("not started")
- to the SLA evaluator, because they have no scheduled transition

After every completion, mandatory predecessors of the observed progress that have no row are materialized as `NOT_STARTED` with no SLA judgement. See `architecture-overview.md` §6.1 for the full rationale.

```mermaid
flowchart TD
    START["backfillMissingMandatorySteps(enrollment, completedStepInstance)"] --> OBSERVED["Collect observed step ids<br/>(all step_instance rows of this protocol instance)"]
    OBSERVED --> PRED["computeMustPredecessorSteps():<br/>transitive relatedAction ancestors of every observed step,<br/>restricted to requiredBehavior == must"]
    PRED --> MISSING{"Any with no<br/>step_instance row?"}
    MISSING -->|"No"| DONE["Return — nothing to backfill"]
    MISSING -->|"Yes"| LOOP{"For each missing<br/>mandatory step"}
    LOOP --> DATES["due = completedStep.completed_at (clinical time)<br/>missed = due + tolerance-days (no row if unset)<br/>written as step_sla_state_transition rows"]
    DATES --> CREATE["createStep(stepId, repeatIndex 0) — sla NULL"]
    CREATE --> LOOP
    LOOP -->|"Done"| DONE2["Their transition rows now exist, so Step SLA drives<br/>sla NULL → OVERDUE → MISSED (deviation), judging any<br/>late completion against the completed_at Matcher recorded"]
```

> Steps still **ahead** in the chain are deliberately excluded. Backfilling them would stamp them with this completion's time. That would flatten the schedule their own `relatedAction` offsets define. They are left to progressive instantiation.

> **Protocol completion:** there is currently no code path that transitions a `ProtocolInstance` out of `ACTIVE`. The automatic completion check and its supporting graph helpers were removed pending finalized completion criteria. See [Architecture Overview §6.2](architecture-overview.md#62-protocol-instance).
