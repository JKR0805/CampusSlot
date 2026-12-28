package com.campusslot.admin;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthDtos;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.RefreshTokenRepository;
import com.campusslot.auth.Role;
import com.campusslot.auth.User;
import com.campusslot.auth.UserRepository;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.ErrorCode;
import com.campusslot.resource.AmenityVocabulary;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceDtos;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class AdminService {

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final ResourceRepository resourceRepository;
    private final AuditService auditService;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public AdminService(
            UserRepository userRepository,
            RefreshTokenRepository refreshTokenRepository,
            ResourceRepository resourceRepository,
            AuditService auditService,
            NamedParameterJdbcTemplate jdbc,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.resourceRepository = resourceRepository;
        this.auditService = auditService;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional
    public AuthDtos.UserSummary updateUserRole(AuthenticatedUser actor, Long targetUserId, Role newRole) {
        User target = userRepository.findByIdForUpdate(targetUserId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "User not found"));

        Role oldRole = target.getRole();
        if (oldRole == Role.ADMIN && newRole != Role.ADMIN && target.isActive()) {
            long activeAdmins = userRepository.countByRoleAndActiveTrue(Role.ADMIN);
            if (activeAdmins <= 1) {
                throw new ApiErrorException(
                        HttpStatus.CONFLICT,
                        ErrorCode.LAST_ADMIN_DEMOTION,
                        "Cannot demote the last active administrator"
                );
            }
        }
        target.setRole(newRole);
        auditService.record(
                null,
                actor.id(),
                actor.role().name(),
                "USER_ROLE_UPDATED",
                null,
                null,
                null,
                Map.of("targetUserId", targetUserId, "oldRole", oldRole.name(), "newRole", newRole.name())
        );
        return AuthDtos.UserSummary.from(target);
    }

    @Transactional
    public AuthDtos.UserSummary updateUserActive(AuthenticatedUser actor, Long targetUserId, boolean active) {
        User target = userRepository.findByIdForUpdate(targetUserId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "User not found"));

        boolean oldActive = target.isActive();
        if (oldActive && !active && target.getRole() == Role.ADMIN) {
            long activeAdmins = userRepository.countByRoleAndActiveTrue(Role.ADMIN);
            if (activeAdmins <= 1) {
                throw new ApiErrorException(
                        HttpStatus.CONFLICT,
                        ErrorCode.LAST_ADMIN_DEMOTION,
                        "Cannot deactivate the last active administrator"
                );
            }
        }
        target.setActive(active);
        if (!active) {
            refreshTokenRepository.revokeAllActiveForUser(targetUserId, clock.instant());
        }
        auditService.record(
                null,
                actor.id(),
                actor.role().name(),
                "USER_ACTIVE_UPDATED",
                null,
                null,
                null,
                Map.of("targetUserId", targetUserId, "oldActive", oldActive, "newActive", active)
        );
        return AuthDtos.UserSummary.from(target);
    }

    @Transactional
    public ResourceDtos.ResourceResponse createResource(AuthenticatedUser actor, AdminDtos.CreateResourceRequest request) {
        String code = request.code().trim().toUpperCase(Locale.ROOT);
        if (resourceRepository.existsByCode(code)) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.CONFLICT, "Resource code already exists: " + code);
        }

        List<String> amenities = normalizeAndValidateAmenities(request.amenities());
        Resource parent = null;
        if (request.resourceType() == ResourceType.LAB_SEAT) {
            if (request.parentId() == null) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "LAB_SEAT requires parentId");
            }
            if (request.capacity() != 1) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "LAB_SEAT capacity must be 1");
            }
            parent = resourceRepository.findById(request.parentId())
                    .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Parent LAB not found"));
            if (parent.getResourceType() != ResourceType.LAB) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "LAB_SEAT parent must be a LAB");
            }
        } else if (request.parentId() != null) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Only LAB_SEAT may specify parentId");
        }

        Resource saved = resourceRepository.save(new Resource(
                parent,
                code,
                request.name().trim(),
                request.resourceType(),
                request.capacity(),
                amenities
        ));
        auditService.record(
                null,
                actor.id(),
                actor.role().name(),
                "RESOURCE_CREATED",
                null,
                null,
                null,
                Map.of("resourceId", saved.getId(), "code", saved.getCode(), "resourceType", saved.getResourceType().name())
        );
        return ResourceDtos.ResourceResponse.from(saved);
    }

    @Transactional
    public ResourceDtos.ResourceResponse updateResource(AuthenticatedUser actor, Long resourceId, AdminDtos.UpdateResourceRequest request) {
        Resource resource = resourceRepository.findByIdWithParent(resourceId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));

        if (request.name() != null && !request.name().isBlank()) {
            resource.setName(request.name().trim());
        }
        if (request.capacity() != null) {
            if (resource.getResourceType() == ResourceType.LAB_SEAT && request.capacity() != 1) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "LAB_SEAT capacity must be 1");
            }
            resource.setCapacity(request.capacity());
        }
        if (request.amenities() != null) {
            resource.setAmenities(normalizeAndValidateAmenities(request.amenities()));
        }

        String action = "RESOURCE_UPDATED";
        if (Boolean.FALSE.equals(request.active()) && resource.isActive()) {
            Instant now = clock.instant();
            // Lock resource hierarchy root to coordinate with booking writes
            Long lockTargetId = resource.getLockTargetId();
            resourceRepository.findAllByIdInOrderByIdAscForUpdate(List.of(lockTargetId));

            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("resourceId", resource.getId())
                    .addValue("isLab", resource.getResourceType() == ResourceType.LAB)
                    .addValue("now", Timestamp.from(now));

            Long activeCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM bookings b
                    JOIN resources r ON r.id = b.resource_id
                    WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                      AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                      AND b.end_time > :now
                      AND (b.resource_id = :resourceId OR (:isLab = true AND r.parent_id = :resourceId))
                    """, params, Long.class);

            if (activeCount != null && activeCount > 0) {
                throw new ApiErrorException(
                        HttpStatus.CONFLICT,
                        ErrorCode.RESOURCE_HAS_ACTIVE_BOOKINGS,
                        "Cannot deactivate resource while future active bookings exist"
                );
            }
            resource.setActive(false);
            if (resource.getResourceType() == ResourceType.LAB) {
                resourceRepository.deactivateChildren(resource.getId());
            }
            action = "RESOURCE_DEACTIVATED";
        } else if (Boolean.TRUE.equals(request.active()) && !resource.isActive()) {
            resource.setActive(true);
        }

        auditService.record(
                null,
                actor.id(),
                actor.role().name(),
                action,
                null,
                null,
                null,
                Map.of("resourceId", resource.getId(), "code", resource.getCode(), "active", resource.isActive())
        );
        return ResourceDtos.ResourceResponse.from(resource);
    }

    private List<String> normalizeAndValidateAmenities(List<String> amenities) {
        if (amenities == null) {
            return List.of();
        }
        if (!AmenityVocabulary.allValid(amenities)) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Amenities must be in canonical vocabulary: " + AmenityVocabulary.ALLOWED
            );
        }
        return amenities.stream().map(AmenityVocabulary::normalize).distinct().toList();
    }
}
