package com.campusslot.admin;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthDtos;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.RefreshTokenRepository;
import com.campusslot.auth.Role;
import com.campusslot.auth.User;
import com.campusslot.auth.UserRepository;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingDtos;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingService;
import com.campusslot.booking.BookingStatus;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import com.campusslot.demo.DemoGuardrails;
import com.campusslot.resource.AmenityVocabulary;
import com.campusslot.resource.LockStatus;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceDtos;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class AdminService {

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final ResourceRepository resourceRepository;
    private final BookingRepository bookingRepository;
    private final BookingService bookingService;
    private final PasswordEncoder passwordEncoder;
    private final CampusSlotProperties properties;
    private final AuditService auditService;
    private final DemoGuardrails demoGuardrails;
    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public AdminService(
            UserRepository userRepository,
            RefreshTokenRepository refreshTokenRepository,
            ResourceRepository resourceRepository,
            BookingRepository bookingRepository,
            BookingService bookingService,
            PasswordEncoder passwordEncoder,
            CampusSlotProperties properties,
            AuditService auditService,
            DemoGuardrails demoGuardrails,
            NamedParameterJdbcTemplate jdbc,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.resourceRepository = resourceRepository;
        this.bookingRepository = bookingRepository;
        this.bookingService = bookingService;
        this.passwordEncoder = passwordEncoder;
        this.properties = properties;
        this.auditService = auditService;
        this.demoGuardrails = demoGuardrails;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ResourceDtos.PagedResponse<AuthDtos.UserSummary> listUsers(Role role, String q, int page, int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        StringBuilder where = new StringBuilder(" WHERE 1=1 ");
        MapSqlParameterSource params = new MapSqlParameterSource();

        if (role != null) {
            where.append(" AND role = :role ");
            params.addValue("role", role.name());
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (lower(full_name) LIKE :q OR lower(email) LIKE :q OR lower(coalesce(department, '')) LIKE :q) ");
            params.addValue("q", "%" + q.trim().toLowerCase(Locale.ROOT) + "%");
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM users " + where, params, Long.class);
        long totalElements = total == null ? 0L : total;
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / safeSize);

        params.addValue("limit", safeSize);
        params.addValue("offset", safePage * safeSize);

        List<AuthDtos.UserSummary> items = jdbc.query("""
                SELECT id, email, full_name, role, department, active, created_at
                FROM users
                """ + where + " ORDER BY role ASC, full_name ASC, id ASC LIMIT :limit OFFSET :offset",
                params,
                (rs, i) -> new AuthDtos.UserSummary(
                        rs.getLong("id"),
                        rs.getString("email"),
                        rs.getString("full_name"),
                        Role.valueOf(rs.getString("role")),
                        rs.getString("department"),
                        rs.getBoolean("active"),
                        rs.getTimestamp("created_at").toInstant()
                ));

        return new ResourceDtos.PagedResponse<>(items, safePage, safeSize, totalElements, totalPages);
    }

    @Transactional
    public AuthDtos.UserSummary createUser(AuthenticatedUser actor, AdminDtos.CreateUserRequest request) {
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        validateEmailDomain(email);
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.CONFLICT, "An account with this email already exists");
        }
        String dept = request.department() == null || request.department().isBlank()
                ? null
                : request.department().trim();
        User saved = userRepository.save(new User(
                email,
                passwordEncoder.encode(request.password()),
                request.fullName().trim(),
                request.role(),
                dept,
                clock.instant()
        ));
        auditService.record(
                null,
                actor.id(),
                actor.role().name(),
                "USER_CREATED_BY_ADMIN",
                null,
                null,
                null,
                Map.of("targetUserId", saved.getId(), "email", saved.getEmail(), "role", saved.getRole().name())
        );
        return AuthDtos.UserSummary.from(saved);
    }

    @Transactional
    public AuthDtos.UserSummary updateUserRole(AuthenticatedUser actor, Long targetUserId, Role newRole) {
        User target = userRepository.findByIdForUpdate(targetUserId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "User not found"));

        Role oldRole = target.getRole();
        if (demoGuardrails.isProtectedDemoAccount(target.getEmail()) && oldRole != newRole) {
            throw new ApiErrorException(
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN,
                    "Seeded demo account roles cannot be modified in public demo mode"
            );
        }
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
        if (!active && demoGuardrails.isProtectedDemoAccount(target.getEmail())) {
            throw new ApiErrorException(
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN,
                    "Seeded demo accounts cannot be deactivated in public demo mode"
            );
        }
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

    @Transactional(readOnly = true)
    public List<ResourceDtos.ResourceResponse> listAllTopLevelResources() {
        return jdbc.query("""
                SELECT r.id, r.parent_id, p.code AS parent_code, r.code, r.name,
                       r.resource_type, r.capacity, r.amenities, r.active,
                       r.lock_status, r.incharge_user_id, iu.full_name AS incharge_name,
                       CASE WHEN r.resource_type = 'LAB'
                            THEN (SELECT COUNT(*) FROM resources s WHERE s.parent_id = r.id AND s.active = true)
                            ELSE NULL END AS seat_count
                FROM resources r
                LEFT JOIN resources p ON p.id = r.parent_id
                LEFT JOIN users iu ON iu.id = r.incharge_user_id
                WHERE r.resource_type <> 'LAB_SEAT'
                ORDER BY r.active DESC, r.code ASC
                """, new MapSqlParameterSource(), (rs, i) -> {
            Array arr = rs.getArray("amenities");
            List<String> amenities = arr == null ? List.of() : Arrays.asList((String[]) arr.getArray());
            Long seatCount = rs.getObject("seat_count", Long.class);
            return new ResourceDtos.ResourceResponse(
                    rs.getLong("id"),
                    rs.getObject("parent_id", Long.class),
                    rs.getString("parent_code"),
                    rs.getString("code"),
                    rs.getString("name"),
                    ResourceType.valueOf(rs.getString("resource_type")),
                    rs.getInt("capacity"),
                    amenities,
                    rs.getBoolean("active"),
                    LockStatus.valueOf(rs.getString("lock_status")),
                    rs.getObject("incharge_user_id", Long.class),
                    rs.getString("incharge_name"),
                    seatCount == null ? null : seatCount.intValue()
            );
        });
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

        User incharge = null;
        if (request.inchargeUserId() != null) {
            if (request.resourceType() != ResourceType.LAB) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "inchargeUserId can only be assigned to a LAB");
            }
            incharge = validateLabIncharge(request.inchargeUserId());
        }

        Resource entity = new Resource(
                parent,
                code,
                request.name().trim(),
                request.resourceType(),
                request.capacity(),
                amenities
        );
        if (incharge != null) {
            entity.setInchargeUserId(incharge.getId());
        }
        Resource saved = resourceRepository.save(entity);

        Integer createdSeats = null;
        if (request.resourceType() == ResourceType.LAB && request.initialSeatCount() != null && request.initialSeatCount() > 0) {
            int count = request.initialSeatCount();
            List<Resource> seats = new ArrayList<>(count);
            for (int i = 1; i <= count; i++) {
                String seatCode = code + "-S" + String.format("%02d", i);
                seats.add(new Resource(
                        saved,
                        seatCode,
                        saved.getName() + " Seat " + i,
                        ResourceType.LAB_SEAT,
                        1,
                        amenities
                ));
            }
            resourceRepository.saveAll(seats);
            createdSeats = count;
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("resourceId", saved.getId());
        details.put("code", saved.getCode());
        details.put("resourceType", saved.getResourceType().name());
        if (incharge != null) {
            details.put("inchargeUserId", incharge.getId());
        }
        if (createdSeats != null) {
            details.put("initialSeatCount", createdSeats);
        }
        auditService.record(
                null,
                actor.id(),
                actor.role().name(),
                "RESOURCE_CREATED",
                null,
                null,
                null,
                details
        );
        return ResourceDtos.ResourceResponse.from(
                saved,
                incharge != null ? incharge.getFullName() : null,
                createdSeats != null ? createdSeats : (saved.getResourceType() == ResourceType.LAB ? 0 : null)
        );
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

        if (Boolean.TRUE.equals(request.clearIncharge())) {
            resource.setInchargeUserId(null);
        } else if (request.inchargeUserId() != null) {
            if (resource.getResourceType() != ResourceType.LAB) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "inchargeUserId can only be assigned to a LAB");
            }
            User incharge = validateLabIncharge(request.inchargeUserId());
            resource.setInchargeUserId(incharge.getId());
        }

        String action = "RESOURCE_UPDATED";
        if (Boolean.FALSE.equals(request.active()) && resource.isActive()) {
            if (demoGuardrails.isProtectedDemoResource(resource.getCode())) {
                throw new ApiErrorException(
                        HttpStatus.FORBIDDEN,
                        ErrorCode.FORBIDDEN,
                        "Core seeded demo rooms cannot be deactivated in public demo mode"
                );
            }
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
                    WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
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

        String inchargeName = resource.getInchargeUserId() == null ? null
                : userRepository.findById(resource.getInchargeUserId()).map(User::getFullName).orElse(null);
        Integer seatCount = resource.getResourceType() == ResourceType.LAB
                ? resourceRepository.findChildIdsByParentId(resource.getId()).size()
                : null;
        return ResourceDtos.ResourceResponse.from(resource, inchargeName, seatCount);
    }

    @Transactional
    public BookingDtos.BookingResponse createMaintenanceBlock(
            AuthenticatedUser actor,
            AdminDtos.CreateMaintenanceBlockRequest request
    ) {
        Instant now = clock.instant();
        if (!request.startTime().isBefore(request.endTime())) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "startTime must be before endTime");
        }
        if (!request.endTime().isAfter(now)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "endTime must be in the future");
        }

        List<Resource> locked = resourceRepository.findAllByIdInOrderByIdAscForUpdate(List.of(request.resourceId()));
        if (locked.isEmpty()) {
            throw new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found");
        }
        Resource room = locked.get(0);
        if (room.getResourceType() == ResourceType.LAB_SEAT) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Maintenance blocks apply to rooms (CLASSROOM, LAB, SEMINAR_HALL), not individual seats"
            );
        }
        if (!room.isActive()) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.RESOURCE_INACTIVE, "Resource is not active");
        }

        List<Long> scopeIds = new ArrayList<>();
        scopeIds.add(room.getId());
        if (room.getResourceType() == ResourceType.LAB) {
            scopeIds.addAll(resourceRepository.findChildIdsByParentId(room.getId()));
        }
        bookingService.expireStaleHoldsInScope(scopeIds, request.startTime(), request.endTime(), now);

        Long conflicts = jdbc.queryForObject("""
                SELECT COUNT(*) FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
                  AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                  AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                  AND (b.resource_id = :roomId OR (:isLab = true AND r.parent_id = :roomId))
                """, new MapSqlParameterSource()
                .addValue("roomId", room.getId())
                .addValue("isLab", room.getResourceType() == ResourceType.LAB)
                .addValue("start", Timestamp.from(request.startTime()))
                .addValue("end", Timestamp.from(request.endTime()))
                .addValue("now", Timestamp.from(now)), Long.class);

        if (conflicts != null && conflicts > 0) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.BOOKING_CONFLICT,
                    "Cannot place maintenance block while overlapping active bookings exist on " + room.getCode()
            );
        }

        User adminRef = userRepository.getReferenceById(actor.id());
        Booking block = new Booking(
                room,
                adminRef,
                request.startTime(),
                request.endTime(),
                BookingStatus.MAINTENANCE_BLOCK,
                null,
                request.reason().trim(),
                null,
                now
        );
        block.setOrganizerLabel("Maintenance");
        block = bookingRepository.saveAndFlush(block);

        auditService.record(
                block.getId(),
                actor.id(),
                actor.role().name(),
                "MAINTENANCE_BLOCK_CREATED",
                null,
                BookingStatus.MAINTENANCE_BLOCK.name(),
                request.reason().trim(),
                Map.of("resourceId", room.getId(), "resourceCode", room.getCode())
        );
        return BookingDtos.BookingResponse.from(block);
    }

    private User validateLabIncharge(Long userId) {
        User u = userRepository.findById(userId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Lab In-Charge user not found"));
        if (!u.isActive() || u.getRole() != Role.LAB_INCHARGE) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Assigned user must be an active LAB_INCHARGE"
            );
        }
        return u;
    }

    private void validateEmailDomain(String email) {
        int at = email.lastIndexOf('@');
        if (at < 1 || at == email.length() - 1) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Invalid email address");
        }
        String domain = email.substring(at + 1);
        List<String> allowed = properties.allowedEmailDomains();
        if (allowed != null && !allowed.isEmpty() && allowed.stream().noneMatch(d -> d.equalsIgnoreCase(domain))) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Email domain @" + domain + " is not permitted (allowed: " + String.join(", ", allowed) + ")"
            );
        }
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
