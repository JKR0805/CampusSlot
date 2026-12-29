package com.campusslot.approval;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingDtos;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingService;
import com.campusslot.booking.BookingStatus;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.ErrorCode;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
public class ApprovalService {

    private final BookingRepository bookingRepository;
    private final ResourceRepository resourceRepository;
    private final BookingService bookingService;
    private final AuditService auditService;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public ApprovalService(
            BookingRepository bookingRepository,
            ResourceRepository resourceRepository,
            BookingService bookingService,
            AuditService auditService,
            NamedParameterJdbcTemplate jdbc,
            Clock clock
    ) {
        this.bookingRepository = bookingRepository;
        this.resourceRepository = resourceRepository;
        this.bookingService = bookingService;
        this.auditService = auditService;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<BookingDtos.PendingApprovalResponse> listPending(AuthenticatedUser actor) {
        List<Booking> pending = actor.role() == Role.LAB_INCHARGE
                ? bookingRepository.findPendingApprovalsForIncharge(actor.id(), clock.instant())
                : bookingRepository.findPendingApprovals(clock.instant());
        return pending.stream()
                .map(BookingDtos.PendingApprovalResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<BookingDtos.PendingApprovalResponse> listRecentDecisions() {
        return bookingRepository.findRecentDecisionsForAdmin(clock.instant()).stream()
                .limit(50)
                .map(BookingDtos.PendingApprovalResponse::from)
                .toList();
    }

    @Transactional
    public BookingService.BookingActionOutcome approve(AuthenticatedUser actor, Long bookingId) {
        Booking booking = bookingRepository.findByIdWithResourceForUpdate(bookingId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Booking not found"));

        assertAuthorizedApprover(actor, booking);

        BookingStatus fromStatus = booking.getStatus();
        boolean isAdminOverride = actor.isAdmin() && fromStatus == BookingStatus.REJECTED;

        if (fromStatus != BookingStatus.PENDING_APPROVAL && !isAdminOverride) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Booking is not pending approval (status=" + fromStatus + ")"
            );
        }

        Instant now = clock.instant();
        if (!now.isBefore(booking.getStartTime())) {
            if (fromStatus == BookingStatus.PENDING_APPROVAL) {
                booking.transitionTo(BookingStatus.EXPIRED, null, now);
                auditService.recordSystemBookingEvent(
                        booking.getId(),
                        "APPROVAL_EXPIRED",
                        BookingStatus.PENDING_APPROVAL.name(),
                        BookingStatus.EXPIRED.name(),
                        "Approval request expired before decision",
                        Map.of("resourceCode", booking.getResource().getCode())
                );
            }
            return BookingService.BookingActionOutcome.expired(
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Cannot approve booking because startTime has already passed"
            );
        }

        // Admin overriding a REJECTED booking must re-check hierarchy availability under lock
        if (isAdminOverride) {
            Resource res = booking.getResource();
            Long lockTargetId = res.getLockTargetId();
            resourceRepository.findAllByIdInOrderByIdAscForUpdate(List.of(lockTargetId));

            List<Long> scopeIds = new ArrayList<>();
            scopeIds.add(lockTargetId);
            if (res.getResourceType() == ResourceType.LAB || res.getResourceType() == ResourceType.LAB_SEAT) {
                scopeIds.addAll(resourceRepository.findChildIdsByParentId(lockTargetId));
            }
            bookingService.expireStaleHoldsInScope(scopeIds, booking.getStartTime(), booking.getEndTime(), now);

            String resourceClause = switch (res.getResourceType()) {
                case LAB_SEAT -> " (b.resource_id = :resourceId OR b.resource_id = :parentId) ";
                case LAB -> " (b.resource_id = :resourceId OR r.parent_id = :resourceId) ";
                default -> " b.resource_id = :resourceId ";
            };
            Long conflicts = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM bookings b
                    JOIN resources r ON r.id = b.resource_id
                    WHERE b.id <> :bookingId
                      AND b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
                      AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                      AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                      AND """ + resourceClause,
                    new MapSqlParameterSource()
                            .addValue("bookingId", booking.getId())
                            .addValue("resourceId", res.getId())
                            .addValue("parentId", res.getParentId(), java.sql.Types.BIGINT)
                            .addValue("start", Timestamp.from(booking.getStartTime()))
                            .addValue("end", Timestamp.from(booking.getEndTime()))
                            .addValue("now", Timestamp.from(now)),
                    Long.class);
            if (conflicts != null && conflicts > 0) {
                throw new ApiErrorException(
                        HttpStatus.CONFLICT,
                        ErrorCode.BOOKING_CONFLICT,
                        "Cannot override rejection: another active booking now occupies this slot"
                );
            }
        }

        booking.transitionTo(BookingStatus.CONFIRMED, null, now);
        booking.assignQrNonceIfAbsent();
        auditService.record(
                booking.getId(),
                actor.id(),
                actor.role().name(),
                isAdminOverride ? "ADMIN_OVERRIDE_APPROVED" : "BOOKING_APPROVED",
                fromStatus.name(),
                BookingStatus.CONFIRMED.name(),
                isAdminOverride ? "Admin override of rejected booking" : null,
                Map.of("resourceCode", booking.getResource().getCode(), "approverId", actor.id())
        );

        return BookingService.BookingActionOutcome.ok(BookingDtos.BookingResponse.from(booking));
    }

    @Transactional
    public BookingDtos.BookingResponse reject(AuthenticatedUser actor, Long bookingId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Rejection reason is required");
        }
        Booking booking = bookingRepository.findByIdWithResourceForUpdate(bookingId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Booking not found"));

        assertAuthorizedApprover(actor, booking);

        BookingStatus fromStatus = booking.getStatus();
        boolean isAdminOverride = actor.isAdmin() && fromStatus == BookingStatus.CONFIRMED;

        if (fromStatus != BookingStatus.PENDING_APPROVAL && !isAdminOverride) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Booking is not pending approval (status=" + fromStatus + ")"
            );
        }

        Instant now = clock.instant();
        if (isAdminOverride && !now.isBefore(booking.getEndTime())) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Cannot override a booking that has already ended"
            );
        }

        String trimmedReason = reason.trim();
        booking.transitionTo(BookingStatus.REJECTED, null, now);
        auditService.record(
                booking.getId(),
                actor.id(),
                actor.role().name(),
                isAdminOverride ? "ADMIN_OVERRIDE_REJECTED" : "BOOKING_REJECTED",
                fromStatus.name(),
                BookingStatus.REJECTED.name(),
                trimmedReason,
                Map.of("resourceCode", booking.getResource().getCode(), "approverId", actor.id())
        );

        return BookingDtos.BookingResponse.from(booking);
    }

    private void assertAuthorizedApprover(AuthenticatedUser actor, Booking booking) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.role() == Role.LAB_INCHARGE) {
            if (actor.id().equals(booking.getUserId())) {
                throw new ApiErrorException(
                        HttpStatus.FORBIDDEN,
                        ErrorCode.FORBIDDEN_APPROVER,
                        "Lab In-Charge cannot approve or reject their own booking"
                );
            }
            Resource res = booking.getResource();
            Resource parent = res.getParent();
            boolean ownsLab = res.getResourceType() == ResourceType.LAB
                    && actor.id().equals(res.getInchargeUserId());
            boolean ownsSeatLab = res.getResourceType() == ResourceType.LAB_SEAT
                    && parent != null
                    && actor.id().equals(parent.getInchargeUserId());
            if (ownsLab || ownsSeatLab) {
                return;
            }
            throw new ApiErrorException(
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN_APPROVER,
                    "Lab In-Charge can only approve or reject bookings for their assigned lab"
            );
        }
        throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN_APPROVER, "Not authorized to approve this booking");
    }
}
