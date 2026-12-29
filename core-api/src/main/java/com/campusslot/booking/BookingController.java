package com.campusslot.booking;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.common.GlobalExceptionHandler;
import com.campusslot.resource.ResourceDtos;
import com.campusslot.security.QrPassService;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/bookings")
public class BookingController {

    private final BookingService bookingService;
    private final QrPassService qrPassService;

    public BookingController(BookingService bookingService, QrPassService qrPassService) {
        this.bookingService = bookingService;
        this.qrPassService = qrPassService;
    }

    @PostMapping("/holds")
    public ResponseEntity<BookingDtos.BookingResponse> createHold(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody BookingDtos.CreateHoldRequest request
    ) {
        return bookingService.createHold(caller, idempotencyKey, request);
    }

    @PostMapping("/{id}/confirm")
    public ResponseEntity<?> confirmHold(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @PathVariable Long id
    ) {
        BookingService.BookingActionOutcome outcome = bookingService.confirmHold(caller, id);
        if (outcome.errorCode() != null) {
            ProblemDetail pd = GlobalExceptionHandler.buildProblem(
                    outcome.status(), outcome.errorCode(), outcome.errorMessage(), null);
            return ResponseEntity.status(outcome.status())
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(pd);
        }
        return ResponseEntity.ok(outcome.booking());
    }

    @PostMapping("/{id}/cancel")
    public BookingDtos.BookingResponse cancelBooking(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @PathVariable Long id,
            @Valid @RequestBody(required = false) BookingDtos.CancelBookingRequest request
    ) {
        String reason = request == null ? null : request.reason();
        return bookingService.cancelBooking(caller, id, reason);
    }

    @PostMapping("/preempt-and-book")
    @PreAuthorize("hasAnyRole('LAB_INCHARGE', 'ADMIN')")
    public ResponseEntity<BookingDtos.PreemptAndBookResponse> preemptAndBook(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody BookingDtos.PreemptAndBookRequest request
    ) {
        return bookingService.preemptAndBook(caller, idempotencyKey, request);
    }

    @GetMapping("/{id}/qr-pass")
    public QrPassService.QrPassResponse getQrPass(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @PathVariable Long id
    ) {
        return qrPassService.getQrPass(caller, id);
    }

    @GetMapping("/me")
    public ResourceDtos.PagedResponse<BookingDtos.BookingResponse> myBookings(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestParam(required = false) BookingStatus status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return bookingService.getMyBookings(caller, status, from, to, page, size);
    }

    @GetMapping("/managed")
    @PreAuthorize("hasAnyRole('LAB_INCHARGE', 'ADMIN')")
    public ResourceDtos.PagedResponse<BookingDtos.ManagedBookingResponse> managedBookings(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestParam(required = false) BookingStatus status,
            @RequestParam(defaultValue = "false") boolean includePast,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size
    ) {
        return bookingService.getManagedBookings(caller, status, includePast, page, size);
    }
}
