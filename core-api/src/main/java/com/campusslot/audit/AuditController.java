package com.campusslot.audit;

import org.springframework.data.domain.PageRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/audit-events")
@PreAuthorize("hasRole('ADMIN')")
public class AuditController {

    private final AuditEventRepository repository;

    public AuditController(AuditEventRepository repository) {
        this.repository = repository;
    }

    public record AuditEventResponse(
            Long id,
            Long bookingId,
            Long actorId,
            String actorRole,
            String action,
            String fromStatus,
            String toStatus,
            String reason,
            Map<String, Object> metadata,
            Instant createdAt
    ) {
        public static AuditEventResponse from(AuditEvent e) {
            return new AuditEventResponse(
                    e.getId(),
                    e.getBookingId(),
                    e.getActorId(),
                    e.getActorRole(),
                    e.getAction(),
                    e.getFromStatus(),
                    e.getToStatus(),
                    e.getReason(),
                    e.getMetadata(),
                    e.getCreatedAt()
            );
        }
    }

    public record KeysetAuditResponse(List<AuditEventResponse> items, Long nextBeforeId) {}

    @GetMapping
    @Transactional(readOnly = true)
    public KeysetAuditResponse list(
            @RequestParam(required = false) Long beforeId,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) Long bookingId,
            @RequestParam(required = false) Long actorId,
            @RequestParam(required = false) String action
    ) {
        int safeLimit = Math.min(Math.max(1, limit), 100);
        // Fetch limit + 1 to know accurately whether another page exists
        List<AuditEvent> rows = repository.findKeysetPage(
                beforeId,
                bookingId,
                actorId,
                (action == null || action.isBlank()) ? null : action.trim(),
                PageRequest.of(0, safeLimit + 1)
        );
        boolean hasMore = rows.size() > safeLimit;
        List<AuditEvent> pageRows = hasMore ? rows.subList(0, safeLimit) : rows;
        Long nextBeforeId = hasMore ? pageRows.get(pageRows.size() - 1).getId() : null;
        return new KeysetAuditResponse(pageRows.stream().map(AuditEventResponse::from).toList(), nextBeforeId);
    }
}
