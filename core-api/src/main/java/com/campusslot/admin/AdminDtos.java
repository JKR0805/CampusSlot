package com.campusslot.admin;

import com.campusslot.auth.Role;
import com.campusslot.resource.ResourceType;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

public final class AdminDtos {
    private AdminDtos() {}

    public record UpdateUserRoleRequest(@NotNull Role role) {}

    public record UpdateUserActiveRequest(@NotNull Boolean active) {}

    public record CreateResourceRequest(
            Long parentId,
            @NotBlank @Size(max = 32) String code,
            @NotBlank @Size(max = 120) String name,
            @NotNull ResourceType resourceType,
            @Min(1) int capacity,
            List<String> amenities
    ) {}

    public record UpdateResourceRequest(
            @Size(max = 120) String name,
            @Min(1) Integer capacity,
            List<String> amenities,
            Boolean active
    ) {}
}
