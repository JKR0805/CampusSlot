package com.campusslot.booking;

import com.campusslot.auth.Role;
import com.campusslot.resource.ResourceType;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public final class BookingDtos {
    private BookingDtos() {}

    public record CreateHoldRequest(
            @NotNull Long resourceId,
            @NotNull Instant startTime,
            @NotNull Instant endTime,
            @Size(max = 500) String purpose
    ) {}

    public record CancelBookingRequest(@Size(max = 500) String reason) {}

    public record PreemptAndBookRequest(
            @NotNull Long resourceId,
            @NotNull Instant startTime,
            @NotNull Instant endTime,
            @Size(max = 500) String purpose,
            @NotBlank @Size(max = 500) String preemptionReason,
            @NotNull Set<Long> expectedPreemptedBookingIds
    ) {}

    public record RejectRequest(@NotBlank @Size(max = 500) String reason) {}

    public record BookingResponse(
            Long id,
            Long resourceId,
            String resourceCode,
            String resourceName,
            ResourceType resourceType,
            Long parentResourceId,
            String parentResourceCode,
            Long userId,
            Instant startTime,
            Instant endTime,
            BookingStatus status,
            Instant holdExpiresAt,
            String purpose,
            boolean qrPassAvailable,
            Instant checkedInAt,
            Instant checkedOutAt,
            String organizerLabel,
            long version,
            Instant createdAt,
            Instant updatedAt
    ) {
        public static BookingResponse from(Booking b) {
            var r = b.getResource();
            var parent = r.getParent();
            return new BookingResponse(
                    b.getId(),
                    r.getId(),
                    r.getCode(),
                    r.getName(),
                    r.getResourceType(),
                    r.getParentId(),
                    parent != null ? parent.getCode() : null,
                    b.getUserId(),
                    b.getStartTime(),
                    b.getEndTime(),
                    b.getStatus(),
                    b.getHoldExpiresAt(),
                    b.getPurpose(),
                    b.getStatus() == BookingStatus.CONFIRMED && b.getQrNonce() != null,
                    b.getCheckedInAt(),
                    b.getCheckedOutAt(),
                    b.getOrganizerLabel(),
                    b.getVersion(),
                    b.getCreatedAt(),
                    b.getUpdatedAt()
            );
        }
    }

    public record PendingApprovalResponse(
            Long bookingId,
            Long resourceId,
            String resourceCode,
            String resourceName,
            ResourceType resourceType,
            String parentResourceCode,
            Long requesterId,
            String requesterName,
            String requesterEmail,
            Role requesterRole,
            String approverTarget,
            BookingStatus status,
            Instant startTime,
            Instant endTime,
            String purpose,
            Instant createdAt
    ) {
        public static PendingApprovalResponse from(Booking b) {
            var r = b.getResource();
            var u = b.getUser();
            boolean isLabManaged = r.getResourceType() == ResourceType.LAB_SEAT
                    || (r.getResourceType() == ResourceType.LAB && r.getInchargeUserId() != null);
            String target = isLabManaged ? "LAB_INCHARGE" : "ADMIN";
            return new PendingApprovalResponse(
                    b.getId(),
                    r.getId(),
                    r.getCode(),
                    r.getName(),
                    r.getResourceType(),
                    r.getParent() != null ? r.getParent().getCode() : null,
                    u.getId(),
                    u.getFullName(),
                    u.getEmail(),
                    u.getRole(),
                    target,
                    b.getStatus(),
                    b.getStartTime(),
                    b.getEndTime(),
                    b.getPurpose(),
                    b.getCreatedAt()
            );
        }
    }

    public record ConflictInfo(
            Long bookingId,
            Long resourceId,
            String resourceCode,
            Instant startTime,
            Instant endTime,
            String status,
            boolean preemptable
    ) {}

    public record PreemptAndBookResponse(
            BookingResponse booking,
            List<Long> preemptedBookingIds
    ) {}

    public record ManagedBookingResponse(
            Long id,
            Long resourceId,
            String resourceCode,
            String resourceName,
            ResourceType resourceType,
            Long parentResourceId,
            String parentResourceCode,
            Long userId,
            String holderName,
            String holderEmail,
            Role holderRole,
            Instant startTime,
            Instant endTime,
            BookingStatus status,
            Instant holdExpiresAt,
            String purpose,
            Instant checkedInAt,
            Instant checkedOutAt,
            Instant createdAt
    ) {
        public static ManagedBookingResponse from(Booking b) {
            var r = b.getResource();
            var p = r.getParent();
            var u = b.getUser();
            String holder = (b.getOrganizerLabel() != null && !b.getOrganizerLabel().isBlank())
                    ? b.getOrganizerLabel()
                    : u.getFullName();
            return new ManagedBookingResponse(
                    b.getId(),
                    r.getId(),
                    r.getCode(),
                    r.getName(),
                    r.getResourceType(),
                    r.getParentId(),
                    p != null ? p.getCode() : null,
                    u.getId(),
                    holder,
                    u.getEmail(),
                    u.getRole(),
                    b.getStartTime(),
                    b.getEndTime(),
                    b.getStatus(),
                    b.getHoldExpiresAt(),
                    b.getPurpose(),
                    b.getCheckedInAt(),
                    b.getCheckedOutAt(),
                    b.getCreatedAt()
            );
        }
    }
}
