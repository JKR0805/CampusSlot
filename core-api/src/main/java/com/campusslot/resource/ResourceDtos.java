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
            boolean active
    ) {
        public static ResourceResponse from(Resource r) {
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
                    r.isActive()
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
}
