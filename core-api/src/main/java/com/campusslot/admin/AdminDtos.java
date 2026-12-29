package com.campusslot.admin;

import com.campusslot.auth.Role;
import com.campusslot.resource.ResourceType;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

public final class AdminDtos {
    private AdminDtos() {}

    public record CreateUserRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 72) String password,
            @NotBlank @Size(max = 120) String fullName,
            @NotNull Role role,
            @Size(max = 64) String department
    ) {}

    public record UpdateUserRoleRequest(@NotNull Role role) {}

    public record UpdateUserActiveRequest(@NotNull Boolean active) {}

    public record CreateResourceRequest(
            Long parentId,
            @NotBlank @Size(max = 32) String code,
            @NotBlank @Size(max = 120) String name,
            @NotNull ResourceType resourceType,
            @Min(1) int capacity,
            List<String> amenities,
            Long inchargeUserId,
            @Min(0) @Max(100) Integer initialSeatCount
    ) {}

    public record UpdateResourceRequest(
            @Size(max = 120) String name,
            @Min(1) Integer capacity,
            List<String> amenities,
            Boolean active,
            Long inchargeUserId,
            Boolean clearIncharge
    ) {}

    public record CreateMaintenanceBlockRequest(
            @NotNull Long resourceId,
            @NotNull Instant startTime,
            @NotNull Instant endTime,
            @NotBlank @Size(max = 500) String reason
    ) {}
}
