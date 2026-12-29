package com.campusslot.security;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.resource.ResourceType;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api/v1/security")
@PreAuthorize("hasAnyRole('SECURITY', 'ADMIN')")
public class SecurityController {

    private final SecurityVerificationService verificationService;

    public SecurityController(SecurityVerificationService verificationService) {
        this.verificationService = verificationService;
    }

    @GetMapping("/occupancy/active")
    public List<SecurityVerificationService.OccupantBookingSummary> activeOccupancy(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant at,
            @RequestParam(required = false) ResourceType type
    ) {
        return verificationService.listActiveOccupancy(at, type);
    }

    @GetMapping("/rooms/{resourceId}/occupancy")
    public SecurityVerificationService.RoomOccupancyResponse roomOccupancy(
            @PathVariable Long resourceId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant at
    ) {
        return verificationService.getRoomOccupancy(resourceId, at);
    }

    @GetMapping("/rooms/by-code/{code}/occupancy")
    public SecurityVerificationService.RoomOccupancyResponse roomOccupancyByCode(
            @PathVariable String code,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant at
    ) {
        return verificationService.getRoomOccupancyByCode(code, at);
    }

    @GetMapping("/rooms")
    public List<SecurityVerificationService.SecurityRoomSummary> listRooms(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant at
    ) {
        return verificationService.listRooms(at);
    }

    @PatchMapping("/rooms/{resourceId}/lock-status")
    @PreAuthorize("hasRole('SECURITY')")
    public SecurityVerificationService.RoomLockStatusResponse updateRoomLockStatus(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long resourceId,
            @Valid @RequestBody SecurityVerificationService.UpdateLockStatusRequest request
    ) {
        return verificationService.updateRoomLockStatus(actor, resourceId, request);
    }

    @PostMapping("/bookings/{bookingId}/check-out")
    @PreAuthorize("hasRole('SECURITY')")
    public SecurityVerificationService.CheckOutResponse checkOut(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long bookingId,
            @Valid @RequestBody(required = false) SecurityVerificationService.CheckOutRequest request
    ) {
        return verificationService.checkOut(actor, bookingId, request);
    }

    @PostMapping("/verify-qr")
    public SecurityVerificationService.VerifyQrResponse verifyQr(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody SecurityVerificationService.VerifyQrRequest request
    ) {
        return verificationService.verifyQr(actor, request);
    }
}
