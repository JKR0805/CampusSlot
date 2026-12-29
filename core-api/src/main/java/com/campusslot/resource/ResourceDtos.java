package com.campusslot.resource;

import java.time.Instant;
import java.util.List;

public final class ResourceDtos {
    private ResourceDtos() {}

    public record ResourceResponse(
            Long id,
            Long parentId,
            String parentCode,
            String code,
            String name,
            ResourceType resourceType,
            int capacity,
            List<String> amenities,
            boolean active,
            LockStatus lockStatus,
            Long inchargeUserId,
            String inchargeName,
            Integer seatCount
    ) {
        public static ResourceResponse from(Resource r) {
            return from(r, null, null);
        }

        public static ResourceResponse from(Resource r, String inchargeName, Integer seatCount) {
            String pCode = r.getParent() != null ? r.getParent().getCode() : null;
            return new ResourceResponse(
                    r.getId(),
                    r.getParentId(),
                    pCode,
                    r.getCode(),
                    r.getName(),
                    r.getResourceType(),
                    r.getCapacity(),
                    List.copyOf(r.getAmenities()),
                    r.isActive(),
                    r.getLockStatus(),
                    r.getInchargeUserId(),
                    inchargeName,
                    seatCount
            );
        }
    }

    public record PagedResponse<T>(
            List<T> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {}

    public record ScheduleBlock(
            Long bookingId,
            Long resourceId,
            String resourceCode,
            Instant startTime,
            Instant endTime,
            String status,
            String purpose,
            String bookedByName,
            String bookedByEmail
    ) {}

    public record OpenInterval(Instant startTime, Instant endTime) {}

    public record ResourceScheduleResponse(
            Long resourceId,
            String code,
            String name,
            ResourceType resourceType,
            String date,
            String timezone,
            Instant dayStart,
            Instant dayEnd,
            List<ScheduleBlock> blocks,
            List<OpenInterval> openIntervals
    ) {}

    /** One workstation inside a lab for the requested window. */
    public record SeatSlot(
            Long seatId,
            String code,
            String label,
            boolean available,
            String blockingStatus
    ) {}

    /** A lab shown once, with all of its seats grouped together. */
    public record LabWithSeats(
            Long labId,
            String code,
            String name,
            int capacity,
            List<String> amenities,
            LockStatus lockStatus,
            Long inchargeUserId,
            String inchargeName,
            boolean wholeLabBlocked,
            String wholeLabBlockReason,
            int totalSeats,
            int availableSeats,
            List<SeatSlot> seats
    ) {}

    public record LabsWithSeatsResponse(
            Instant windowStart,
            Instant windowEnd,
            List<LabWithSeats> labs
    ) {}

    public record EmptyRoom(
            Long id,
            String code,
            String name,
            int capacity,
            List<String> amenities,
            LockStatus lockStatus,
            Instant freeFrom,
            Instant freeUntil
    ) {}

    public record EmptyRoomsResponse(
            Instant windowStart,
            Instant windowEnd,
            String campusHours,
            List<EmptyRoom> rooms
    ) {}
}
