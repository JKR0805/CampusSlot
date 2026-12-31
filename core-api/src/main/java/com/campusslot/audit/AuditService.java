package com.campusslot.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Map;

@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final AuditEventRepository repository;
    private final Clock clock;

    public AuditService(AuditEventRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    /**
     * MUST run inside the caller's transaction so audit records commit/rollback atomically
     * with the mutation they describe. Never use REQUIRES_NEW here.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public AuditEvent record(
            Long bookingId,
            Long actorId,
            String actorRole,
            String action,
            String fromStatus,
            String toStatus,
            String reason,
            Map<String, Object> metadata
    ) {
        AuditEvent event = new AuditEvent(
                bookingId,
                actorId,
                actorRole,
                action,
                fromStatus,
                toStatus,
                reason,
                metadata,
                clock.instant()
        );
        AuditEvent saved = repository.save(event);
        log.info("audit_event_recorded action={} actorRole={} bookingId={} fromStatus={} toStatus={}",
                action, actorRole, bookingId, fromStatus, toStatus);
        return saved;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public AuditEvent recordSystemBookingEvent(
            Long bookingId,
            String action,
            String fromStatus,
            String toStatus,
            String reason,
            Map<String, Object> metadata
    ) {
        return record(bookingId, null, "SYSTEM", action, fromStatus, toStatus, reason, metadata);
    }
}
