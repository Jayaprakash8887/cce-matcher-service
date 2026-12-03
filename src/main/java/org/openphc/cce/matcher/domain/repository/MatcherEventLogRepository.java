package org.openphc.cce.matcher.domain.repository;

import org.openphc.cce.matcher.domain.entity.MatcherEventLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

@Repository
public interface MatcherEventLogRepository extends JpaRepository<MatcherEventLog, UUID> {

    boolean existsByCloudeventsIdAndSource(String cloudeventsId, String source);

    /** Of the given event log rows, those whose occurrence time is a genuine clinical time. */
    @Query("SELECT e.id FROM MatcherEventLog e WHERE e.id IN :ids AND e.occurredAtClinical = true")
    Set<UUID> findClinicallyTimedIds(@Param("ids") Collection<UUID> ids);
}
