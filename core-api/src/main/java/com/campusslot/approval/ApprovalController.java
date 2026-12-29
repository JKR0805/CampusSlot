package com.campusslot.approval;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.booking.BookingDtos;
import com.campusslot.booking.BookingService;
import com.campusslot.common.GlobalExceptionHandler;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/approvals")
@PreAuthorize("hasAnyRole('LAB_INCHARGE', 'ADMIN')")
public class ApprovalController {

    private final ApprovalService approvalService;

    public ApprovalController(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }

    @GetMapping("/pending")
    public List<BookingDtos.PendingApprovalResponse> listPending(
            @AuthenticationPrincipal AuthenticatedUser actor
    ) {
        return approvalService.listPending(actor);
    }

    @GetMapping("/recent")
    @PreAuthorize("hasRole('ADMIN')")
    public List<BookingDtos.PendingApprovalResponse> listRecentDecisions() {
        return approvalService.listRecentDecisions();
    }

    @PostMapping("/{bookingId}/approve")
    public ResponseEntity<?> approve(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long bookingId
    ) {
        BookingService.BookingActionOutcome outcome = approvalService.approve(actor, bookingId);
        if (outcome.errorCode() != null) {
            ProblemDetail pd = GlobalExceptionHandler.buildProblem(
                    outcome.status(), outcome.errorCode(), outcome.errorMessage(), null);
            return ResponseEntity.status(outcome.status())
                    .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                    .body(pd);
        }
        return ResponseEntity.ok(outcome.booking());
    }

    @PostMapping("/{bookingId}/reject")
    public BookingDtos.BookingResponse reject(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long bookingId,
            @Valid @RequestBody BookingDtos.RejectRequest request
    ) {
        return approvalService.reject(actor, bookingId, request.reason());
    }
}
