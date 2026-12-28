package com.campusslot.audit;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface AuditEventRepository extends JpaRepository<AuditEvent, Long> {

    @Query("""
            SELECT a FROM AuditEvent a
            WHERE (:beforeId IS NULL OR a.id < :beforeId)
              AND (:bookingId IS NULL OR a.bookingId = :bookingId)
              AND (:actorId IS NULL OR a.actorId = :actorId)
              AND (:action IS NULL OR a.action = :action)
            ORDER BY a.id DESC
            """)
    List<AuditEvent> findKeysetPage(
            @Param("beforeId") Long beforeId,
            @Param("bookingId") Long bookingId,
            @Param("actorId") Long actorId,
            @Param("action") String action,
            Pageable pageable
    );
}
