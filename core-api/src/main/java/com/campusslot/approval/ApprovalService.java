package com.campusslot.approval;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingDtos;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingService;
import com.campusslot.booking.BookingStatus;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.ErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

@Service
public class ApprovalService {

    private final BookingRepository bookingRepository;
    private final AuditService auditService;
    private final Clock clock;

    public ApprovalService(BookingRepository bookingRepository, AuditService auditService, Clock clock) {
        this.bookingRepository = bookingRepository;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<BookingDtos.PendingApprovalResponse> listPending() {
        return bookingRepository.findPendingApprovals(clock.instant()).stream()
                .map(BookingDtos.PendingApprovalResponse::from)
                .toList();
    }

    @Transactional
    public BookingService.BookingActionOutcome approve(AuthenticatedUser actor, Long bookingId) {
        Booking booking = bookingRepository.findByIdWithResourceForUpdate(bookingId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Booking not found"));

        if (booking.getStatus() != BookingStatus.PENDING_APPROVAL) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Booking is not pending approval (status=" + booking.getStatus() + ")"
            );
        }

        Instant now = clock.instant();
        if (!now.isBefore(booking.getStartTime())) {
            booking.transitionTo(BookingStatus.EXPIRED, null, now);
            auditService.recordSystemBookingEvent(
                    booking.getId(),
                    "APPROVAL_EXPIRED",
                    BookingStatus.PENDING_APPROVAL.name(),
                    BookingStatus.EXPIRED.name(),
                    "Approval request expired before decision",
                    Map.of("resourceCode", booking.getResource().getCode())
            );
            return BookingService.BookingActionOutcome.expired(
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Approval request expired because startTime has already passed"
            );
        }

        booking.transitionTo(BookingStatus.CONFIRMED, null, now);
        booking.assignQrNonceIfAbsent();
        auditService.record(
                booking.getId(),
                actor.id(),
                actor.role().name(),
                "CLUB_APPROVED",
                BookingStatus.PENDING_APPROVAL.name(),
                BookingStatus.CONFIRMED.name(),
                null,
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

        if (booking.getStatus() != BookingStatus.PENDING_APPROVAL) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Booking is not pending approval (status=" + booking.getStatus() + ")"
            );
        }

        Instant now = clock.instant();
        String trimmedReason = reason.trim();
        booking.transitionTo(BookingStatus.REJECTED, null, now);
        auditService.record(
                booking.getId(),
                actor.id(),
                actor.role().name(),
                "CLUB_REJECTED",
                BookingStatus.PENDING_APPROVAL.name(),
                BookingStatus.REJECTED.name(),
                trimmedReason,
                Map.of("resourceCode", booking.getResource().getCode(), "approverId", actor.id())
        );

        return BookingDtos.BookingResponse.from(booking);
    }
}
