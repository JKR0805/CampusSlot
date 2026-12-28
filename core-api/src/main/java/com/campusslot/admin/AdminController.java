package com.campusslot.admin;

import com.campusslot.auth.AuthDtos;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.resource.ResourceDtos;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin")
@PreAuthorize("hasRole('ADMIN')")
public class AdminController {

    private final AdminService adminService;

    public AdminController(AdminService adminService) {
        this.adminService = adminService;
    }

    @PatchMapping("/users/{id}/role")
    public AuthDtos.UserSummary updateUserRole(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long id,
            @Valid @RequestBody AdminDtos.UpdateUserRoleRequest request
    ) {
        return adminService.updateUserRole(actor, id, request.role());
    }

    @PatchMapping("/users/{id}/active")
    public AuthDtos.UserSummary updateUserActive(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long id,
            @Valid @RequestBody AdminDtos.UpdateUserActiveRequest request
    ) {
        return adminService.updateUserActive(actor, id, request.active());
    }

    @PostMapping("/resources")
    public ResponseEntity<ResourceDtos.ResourceResponse> createResource(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @Valid @RequestBody AdminDtos.CreateResourceRequest request
    ) {
        return ResponseEntity.status(HttpStatus.CREATED).body(adminService.createResource(actor, request));
    }

    @PatchMapping("/resources/{id}")
    public ResourceDtos.ResourceResponse updateResource(
            @AuthenticationPrincipal AuthenticatedUser actor,
            @PathVariable Long id,
            @Valid @RequestBody AdminDtos.UpdateResourceRequest request
    ) {
        return adminService.updateResource(actor, id, request);
    }
}
