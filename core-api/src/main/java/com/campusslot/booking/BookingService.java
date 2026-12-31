package com.campusslot.booking;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.auth.User;
import com.campusslot.auth.UserRepository;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusCalendar;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceDtos;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import com.campusslot.resource.RolePermissions;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class BookingService {

    private static final Logger log = LoggerFactory.getLogger(BookingService.class);

    private final BookingRepository bookingRepository;
    private final ResourceRepository resourceRepository;
    private final UserRepository userRepository;
    private final IdempotencyService idempotencyService;
    private final AuditService auditService;
    private final NamedParameterJdbcTemplate jdbc;
    private final EntityManager entityManager;
    private final CampusSlotProperties properties;
    private final CampusCalendar calendar;
    private final Clock clock;

    public BookingService(
            BookingRepository bookingRepository,
            ResourceRepository resourceRepository,
            UserRepository userRepository,
            IdempotencyService idempotencyService,
            AuditService auditService,
            NamedParameterJdbcTemplate jdbc,
            EntityManager entityManager,
            CampusSlotProperties properties,
            CampusCalendar calendar,
            Clock clock
    ) {
        this.bookingRepository = bookingRepository;
        this.resourceRepository = resourceRepository;
        this.userRepository = userRepository;
        this.idempotencyService = idempotencyService;
        this.auditService = auditService;
        this.jdbc = jdbc;
        this.entityManager = entityManager;
        this.properties = properties;
        this.calendar = calendar;
        this.clock = clock;
    }

    /**
     * Outcome wrapper lets confirm/approve commit an EXPIRED transition while returning 409.
     */
    public record BookingActionOutcome(HttpStatus status, BookingDtos.BookingResponse booking, ErrorCode errorCode, String errorMessage) {
        public static BookingActionOutcome ok(BookingDtos.BookingResponse booking) {
            return new BookingActionOutcome(HttpStatus.OK, booking, null, null);
        }
        public static BookingActionOutcome expired(ErrorCode code, String message) {
            return new BookingActionOutcome(HttpStatus.CONFLICT, null, code, message);
        }
    }

    @Transactional
    public ResponseEntity<BookingDtos.BookingResponse> createHold(
            AuthenticatedUser caller,
            String idempotencyKey,
            BookingDtos.CreateHoldRequest request
    ) {
        idempotencyService.validateKeyHeader(idempotencyKey);
        String requestHash = idempotencyService.computeRequestHash("POST", "/api/v1/bookings/holds", request);

        IdempotencyService.ClaimResult claim = idempotencyService.claim(caller.id(), idempotencyKey, requestHash);
        if (claim instanceof IdempotencyService.ClaimResult.Replay replay) {
            BookingDtos.BookingResponse body = idempotencyService.deserialize(replay.responseJson(), BookingDtos.BookingResponse.class);
            return ResponseEntity.status(replay.status()).body(body);
        }
        long idempotencyRowId = ((IdempotencyService.ClaimResult.Acquired) claim).rowId();

        Instant now = clock.instant();
        validateTimeWindow(caller.role(), request.startTime(), request.endTime(), now);

        if ((caller.role() == Role.CLUB_REP
                || caller.role() == Role.FACULTY
                || caller.role() == Role.LAB_INCHARGE)
                && (request.purpose() == null || request.purpose().isBlank())) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    caller.role() + " must provide a non-empty purpose"
            );
        }

        // Global Lock Order Step 1: Lock user row for quota / hold-limit / double-booking enforcement
        User user = userRepository.findByIdForUpdate(caller.id())
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "User not found"));
        enforceUserQuotas(user, now);
        if (user.getRole() != Role.ADMIN) {
            enforceNoUserDoubleBooking(user.getId(), request.startTime(), request.endTime(), now);
        }

        // Fetch resource metadata to resolve parent lock target
        Resource target = resourceRepository.findByIdWithParent(request.resourceId())
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));
        if (!RolePermissions.canBook(caller.role(), target.getResourceType())) {
            throw new ApiErrorException(
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN,
                    "Role " + caller.role() + " cannot book " + target.getResourceType()
            );
        }

        // Global Lock Order Step 2: Lock hierarchy root (parent LAB for LAB_SEAT, otherwise resource itself)
        Long lockTargetId = target.getLockTargetId();
        long lockStartNs = System.nanoTime();
        resourceRepository.findAllByIdInOrderByIdAscForUpdate(List.of(lockTargetId));
        long lockWaitMs = (System.nanoTime() - lockStartNs) / 1_000_000L;
        if (lockWaitMs >= 50L) {
            log.info("parent_lock_wait resourceId={} lockTargetId={} waitMs={}", target.getId(), lockTargetId, lockWaitMs);
        }

        // Re-fetch active state after acquiring lock
        Resource lockedTarget = resourceRepository.findByIdWithParent(target.getId())
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));
        if (!lockedTarget.isActive()) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.RESOURCE_INACTIVE, "Resource is not active");
        }

        // Step A: Expire stale overlapping holds within the lock target hierarchy
        List<Long> scopeIds = resolveHierarchyIds(lockTargetId, lockedTarget);
        expireStaleHoldsInScope(scopeIds, request.startTime(), request.endTime(), now);

        // Step B / C / D: Check active overlapping bookings across hierarchy
        List<OverlapRow> overlaps = findActiveOverlaps(lockedTarget, request.startTime(), request.endTime(), false);
        if (!overlaps.isEmpty()) {
            log.info("booking_conflict resourceCode={} callerRole={} overlapCount={}",
                    lockedTarget.getCode(), caller.role(), overlaps.size());
            throw buildConflictException(caller.role(), lockedTarget, overlaps);
        }

        Instant holdExpiresAt = now.plus(properties.holds().ttlMinutes(), ChronoUnit.MINUTES);
        Booking booking = new Booking(
                lockedTarget,
                user,
                request.startTime(),
                request.endTime(),
                BookingStatus.HELD,
                holdExpiresAt,
                request.purpose() == null ? null : request.purpose().trim(),
                null,
                now
        );
        booking = bookingRepository.saveAndFlush(booking);

        auditService.record(
                booking.getId(),
                caller.id(),
                caller.role().name(),
                "HOLD_CREATED",
                null,
                BookingStatus.HELD.name(),
                null,
                Map.of("resourceCode", lockedTarget.getCode())
        );

        BookingDtos.BookingResponse response = BookingDtos.BookingResponse.from(booking);
        idempotencyService.storeResponse(idempotencyRowId, HttpStatus.CREATED.value(), response);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @Transactional
    public BookingActionOutcome confirmHold(AuthenticatedUser caller, Long bookingId) {
        Booking booking = bookingRepository.findByIdWithResourceForUpdate(bookingId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Booking not found"));

        if (!caller.id().equals(booking.getUserId())) {
            throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Only the hold owner can confirm this booking");
        }
        if (booking.getStatus() == BookingStatus.EXPIRED) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.HOLD_EXPIRED, "Hold has expired");
        }
        if (booking.getStatus() != BookingStatus.HELD) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Cannot confirm booking in status " + booking.getStatus()
            );
        }

        Instant now = clock.instant();
        if (booking.getHoldExpiresAt() == null || !booking.getHoldExpiresAt().isAfter(now)) {
            booking.transitionTo(BookingStatus.EXPIRED, null, now);
            auditService.recordSystemBookingEvent(
                    booking.getId(),
                    "HOLD_EXPIRED",
                    BookingStatus.HELD.name(),
                    BookingStatus.EXPIRED.name(),
                    "Hold expired before confirmation",
                    Map.of("resourceCode", booking.getResource().getCode())
            );
            // Return without throwing so EXPIRED transition & audit commit cleanly
            return BookingActionOutcome.expired(ErrorCode.HOLD_EXPIRED, "Hold expired before confirmation");
        }

        BookingStatus nextStatus = caller.role() == Role.ADMIN
                ? BookingStatus.CONFIRMED
                : BookingStatus.PENDING_APPROVAL;
        String action = nextStatus == BookingStatus.PENDING_APPROVAL
                ? "APPROVAL_REQUESTED"
                : "BOOKING_CONFIRMED";

        booking.transitionTo(nextStatus, null, now);
        if (nextStatus == BookingStatus.CONFIRMED) {
            booking.assignQrNonceIfAbsent();
        }
        auditService.record(
                booking.getId(),
                caller.id(),
                caller.role().name(),
                action,
                BookingStatus.HELD.name(),
                nextStatus.name(),
                null,
                Map.of("resourceCode", booking.getResource().getCode())
        );

        return BookingActionOutcome.ok(BookingDtos.BookingResponse.from(booking));
    }

    @Transactional
    public BookingDtos.BookingResponse cancelBooking(AuthenticatedUser caller, Long bookingId, String reason) {
        Booking booking = bookingRepository.findByIdWithResourceForUpdate(bookingId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Booking not found"));

        BookingStatus fromStatus = booking.getStatus();
        boolean isOwner = caller.id().equals(booking.getUserId());
        boolean isAdmin = caller.isAdmin();

        if (!isOwner && !isAdmin) {
            throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Not allowed to cancel this booking");
        }

        if (fromStatus == BookingStatus.ACADEMIC_BLOCK || fromStatus == BookingStatus.MAINTENANCE_BLOCK) {
            if (!isAdmin) {
                throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Only ADMIN can cancel academic or maintenance blocks");
            }
        } else if (fromStatus != BookingStatus.HELD
                && fromStatus != BookingStatus.PENDING_APPROVAL
                && fromStatus != BookingStatus.CONFIRMED) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.INVALID_STATE_TRANSITION,
                    "Cannot cancel booking in terminal status " + fromStatus
            );
        }

        Instant now = clock.instant();
        if (isAdmin) {
            if (!now.isBefore(booking.getEndTime())) {
                throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.INVALID_STATE_TRANSITION, "Cannot cancel a booking that has already ended");
            }
        } else {
            if (!now.isBefore(booking.getStartTime())) {
                throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.INVALID_STATE_TRANSITION, "Cannot cancel a booking after it has started");
            }
        }

        booking.transitionTo(BookingStatus.CANCELLED, null, now);
        String action = switch (fromStatus) {
            case ACADEMIC_BLOCK -> "ACADEMIC_BLOCK_CANCELLED";
            case MAINTENANCE_BLOCK -> "MAINTENANCE_BLOCK_CANCELLED";
            default -> "BOOKING_CANCELLED";
        };
        auditService.record(
                booking.getId(),
                caller.id(),
                caller.role().name(),
                action,
                fromStatus.name(),
                BookingStatus.CANCELLED.name(),
                reason == null || reason.isBlank() ? null : reason.trim(),
                Map.of("resourceCode", booking.getResource().getCode())
        );

        return BookingDtos.BookingResponse.from(booking);
    }

    @Transactional
    public ResponseEntity<BookingDtos.PreemptAndBookResponse> preemptAndBook(
            AuthenticatedUser caller,
            String idempotencyKey,
            BookingDtos.PreemptAndBookRequest request
    ) {
        if (!RolePermissions.canPreempt(caller.role())) {
            throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Only LAB_INCHARGE or ADMIN can preempt bookings");
        }
        idempotencyService.validateKeyHeader(idempotencyKey);
        String requestHash = idempotencyService.computeRequestHash("POST", "/api/v1/bookings/preempt-and-book", request);

        IdempotencyService.ClaimResult claim = idempotencyService.claim(caller.id(), idempotencyKey, requestHash);
        if (claim instanceof IdempotencyService.ClaimResult.Replay replay) {
            BookingDtos.PreemptAndBookResponse body = idempotencyService.deserialize(
                    replay.responseJson(), BookingDtos.PreemptAndBookResponse.class);
            return ResponseEntity.status(replay.status()).body(body);
        }
        long idempotencyRowId = ((IdempotencyService.ClaimResult.Acquired) claim).rowId();

        Instant now = clock.instant();
        validateTimeWindow(caller.role(), request.startTime(), request.endTime(), now);

        // Lock target LAB row
        List<Resource> lockedList = resourceRepository.findAllByIdInOrderByIdAscForUpdate(List.of(request.resourceId()));
        if (lockedList.isEmpty()) {
            throw new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found");
        }
        Resource lab = lockedList.get(0);
        if (lab.getResourceType() != ResourceType.LAB) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "preempt-and-book targets a LAB resource");
        }
        if (!lab.isActive()) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.RESOURCE_INACTIVE, "Lab is not active");
        }
        if (caller.role() == Role.LAB_INCHARGE && !caller.id().equals(lab.getInchargeUserId())) {
            throw new ApiErrorException(
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN_APPROVER,
                    "Only the assigned Lab In-Charge for " + lab.getCode() + " or an ADMIN can preempt seats in this lab"
            );
        }

        // Step A: Expire stale holds on lab + child seats
        List<Long> scopeIds = resolveHierarchyIds(lab.getId(), lab);
        expireStaleHoldsInScope(scopeIds, request.startTime(), request.endTime(), now);

        // Find and lock all active overlapping bookings on lab + child seats
        List<OverlapRow> overlaps = findActiveOverlaps(lab, request.startTime(), request.endTime(), true);

        // Verify every overlap is strictly preemptable (child seat + STUDENT + HELD/CONFIRMED)
        List<OverlapRow> nonPreemptable = overlaps.stream()
                .filter(o -> !isPreemptable(lab.getId(), o))
                .toList();
        if (!nonPreemptable.isEmpty()) {
            List<BookingDtos.ConflictInfo> conflicts = overlaps.stream()
                    .map(o -> toConflictInfo(o, isPreemptable(lab.getId(), o)))
                    .toList();
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.BOOKING_CONFLICT,
                    "Non-preemptable overlapping bookings exist on this lab",
                    Map.of("conflicts", conflicts, "canPreempt", false)
            );
        }

        Set<Long> actualIds = overlaps.stream().map(OverlapRow::bookingId).collect(Collectors.toSet());
        Set<Long> expectedIds = new HashSet<>(request.expectedPreemptedBookingIds());
        if (!actualIds.equals(expectedIds)) {
            List<Long> sortedActual = actualIds.stream().sorted().toList();
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.PREEMPTION_SET_CHANGED,
                    "The set of preemptable student seat bookings has changed; review updated conflicts and retry",
                    Map.of("currentPreemptableBookingIds", sortedActual)
            );
        }

        String trimmedReason = request.preemptionReason().trim();
        List<Long> preemptedSorted = actualIds.stream().sorted().toList();
        if (!preemptedSorted.isEmpty()) {
            jdbc.update("""
                    UPDATE bookings
                    SET status = 'PREEMPTED',
                        hold_expires_at = NULL,
                        version = version + 1,
                        updated_at = :now
                    WHERE id IN (:ids)
                    """, new MapSqlParameterSource()
                    .addValue("ids", preemptedSorted)
                    .addValue("now", Timestamp.from(now)));

            for (OverlapRow row : overlaps) {
                auditService.record(
                        row.bookingId(),
                        caller.id(),
                        caller.role().name(),
                        "BOOKING_PREEMPTED",
                        row.status(),
                        BookingStatus.PREEMPTED.name(),
                        trimmedReason,
                        Map.of("labCode", lab.getCode(), "seatCode", row.resourceCode())
                );
            }
        }

        User faculty = userRepository.getReferenceById(caller.id());
        Booking facultyBooking = new Booking(
                lab,
                faculty,
                request.startTime(),
                request.endTime(),
                BookingStatus.CONFIRMED,
                null,
                request.purpose() == null ? null : request.purpose().trim(),
                null,
                now
        );
        facultyBooking.assignQrNonceIfAbsent();
        facultyBooking = bookingRepository.saveAndFlush(facultyBooking);

        auditService.record(
                facultyBooking.getId(),
                caller.id(),
                caller.role().name(),
                "BOOKING_CONFIRMED",
                null,
                BookingStatus.CONFIRMED.name(),
                trimmedReason,
                Map.of("resourceCode", lab.getCode(), "preemptedBookingIds", preemptedSorted)
        );

        BookingDtos.PreemptAndBookResponse response = new BookingDtos.PreemptAndBookResponse(
                BookingDtos.BookingResponse.from(facultyBooking),
                preemptedSorted
        );
        idempotencyService.storeResponse(idempotencyRowId, HttpStatus.CREATED.value(), response);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }

    @Transactional(readOnly = true)
    public ResourceDtos.PagedResponse<BookingDtos.BookingResponse> getMyBookings(
            AuthenticatedUser caller,
            BookingStatus status,
            Instant from,
            Instant to,
            int page,
            int size
    ) {
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);

        StringBuilder where = new StringBuilder(" WHERE b.user.id = :userId");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("userId", caller.id());
        if (status != null) {
            where.append(" AND b.status = :status");
            params.put("status", status);
        }
        if (from != null) {
            where.append(" AND b.endTime > :from");
            params.put("from", from);
        }
        if (to != null) {
            where.append(" AND b.startTime < :to");
            params.put("to", to);
        }

        TypedQuery<Long> countQuery = entityManager.createQuery(
                "SELECT COUNT(b) FROM Booking b" + where, Long.class);
        params.forEach(countQuery::setParameter);
        long total = countQuery.getSingleResult();

        TypedQuery<Booking> dataQuery = entityManager.createQuery(
                "SELECT b FROM Booking b JOIN FETCH b.resource r LEFT JOIN FETCH r.parent"
                        + where + " ORDER BY b.startTime DESC, b.id DESC",
                Booking.class
        );
        params.forEach(dataQuery::setParameter);
        dataQuery.setFirstResult(safePage * safeSize);
        dataQuery.setMaxResults(safeSize);

        List<BookingDtos.BookingResponse> items = dataQuery.getResultList().stream()
                .map(BookingDtos.BookingResponse::from)
                .toList();
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
        return new ResourceDtos.PagedResponse<>(items, safePage, safeSize, total, totalPages);
    }

    @Transactional(readOnly = true)
    public ResourceDtos.PagedResponse<BookingDtos.ManagedBookingResponse> getManagedBookings(
            AuthenticatedUser caller,
            BookingStatus status,
            boolean includePast,
            int page,
            int size
    ) {
        if (caller.role() != Role.LAB_INCHARGE && caller.role() != Role.ADMIN) {
            throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Only LAB_INCHARGE or ADMIN can view managed bookings");
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);
        Instant now = clock.instant();

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        Map<String, Object> params = new LinkedHashMap<>();

        if (caller.role() == Role.LAB_INCHARGE) {
            where.append("""
                     AND (
                        (r.resourceType = com.campusslot.resource.ResourceType.LAB AND r.inchargeUserId = :inchargeId)
                        OR (r.resourceType = com.campusslot.resource.ResourceType.LAB_SEAT AND p.inchargeUserId = :inchargeId)
                     )""");
            params.put("inchargeId", caller.id());
        }
        if (status != null) {
            where.append(" AND b.status = :status");
            params.put("status", status);
        } else if (!includePast) {
            where.append("""
                     AND b.status IN (
                        com.campusslot.booking.BookingStatus.HELD,
                        com.campusslot.booking.BookingStatus.PENDING_APPROVAL,
                        com.campusslot.booking.BookingStatus.CONFIRMED,
                        com.campusslot.booking.BookingStatus.ACADEMIC_BLOCK,
                        com.campusslot.booking.BookingStatus.MAINTENANCE_BLOCK
                     )""");
        }
        if (!includePast) {
            where.append(" AND b.endTime > :now AND (b.status <> com.campusslot.booking.BookingStatus.HELD OR b.holdExpiresAt > :now)");
            params.put("now", now);
        }

        TypedQuery<Long> countQuery = entityManager.createQuery(
                "SELECT COUNT(b) FROM Booking b JOIN b.resource r LEFT JOIN r.parent p" + where, Long.class);
        params.forEach(countQuery::setParameter);
        long total = countQuery.getSingleResult();

        TypedQuery<Booking> dataQuery = entityManager.createQuery(
                "SELECT b FROM Booking b JOIN FETCH b.resource r LEFT JOIN FETCH r.parent p JOIN FETCH b.user u"
                        + where + " ORDER BY b.startTime ASC, b.id ASC",
                Booking.class
        );
        params.forEach(dataQuery::setParameter);
        dataQuery.setFirstResult(safePage * safeSize);
        dataQuery.setMaxResults(safeSize);

        List<BookingDtos.ManagedBookingResponse> items = dataQuery.getResultList().stream()
                .map(BookingDtos.ManagedBookingResponse::from)
                .toList();
        int totalPages = total == 0 ? 0 : (int) Math.ceil((double) total / safeSize);
        return new ResourceDtos.PagedResponse<>(items, safePage, safeSize, total, totalPages);
    }

    public List<Long> expireStaleHoldsInScope(List<Long> scopeIds, Instant start, Instant end, Instant now) {
        if (scopeIds.isEmpty()) {
            return List.of();
        }
        List<Long> expiredIds = jdbc.queryForList("""
                UPDATE bookings
                SET status = 'EXPIRED',
                    hold_expires_at = NULL,
                    version = version + 1,
                    updated_at = :now
                WHERE status = 'HELD'
                  AND hold_expires_at <= :now
                  AND resource_id IN (:scopeIds)
                  AND tstzrange(start_time, end_time, '[)') && tstzrange(:start, :end, '[)')
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("scopeIds", scopeIds)
                .addValue("start", Timestamp.from(start))
                .addValue("end", Timestamp.from(end))
                .addValue("now", Timestamp.from(now)), Long.class);

        for (Long expiredId : expiredIds) {
            auditService.recordSystemBookingEvent(
                    expiredId,
                    "HOLD_EXPIRED",
                    BookingStatus.HELD.name(),
                    BookingStatus.EXPIRED.name(),
                    "On-demand expiry prior to overlapping reservation",
                    Map.of()
            );
        }
        return expiredIds;
    }

    private void validateTimeWindow(Role role, Instant start, Instant end, Instant now) {
        if (!start.isBefore(end)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "startTime must be before endTime");
        }
        if (!start.isAfter(now)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "startTime must be in the future");
        }
        calendar.assertWithinOperatingHours(start, end);
        Duration duration = Duration.between(start, end);
        int maxDurationHours = role == Role.STUDENT
                ? properties.studentQuota().maxDurationHours()
                : properties.generalRules().maxDurationHours();
        if (duration.compareTo(Duration.ofHours(maxDurationHours)) > 0) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Booking duration exceeds maximum of " + maxDurationHours + " hours for role " + role
            );
        }
        int maxAdvanceDays = role == Role.STUDENT
                ? properties.studentQuota().maxAdvanceDays()
                : properties.generalRules().maxAdvanceDays();
        if (start.isAfter(now.plus(maxAdvanceDays, ChronoUnit.DAYS))) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Booking startTime exceeds maximum advance window of " + maxAdvanceDays + " days for role " + role
            );
        }
    }

    private void enforceUserQuotas(User user, Instant now) {
        if (user.getRole() == Role.STUDENT) {
            Long activeCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM bookings
                    WHERE user_id = :userId
                      AND end_time > :now
                      AND (
                          status IN ('CONFIRMED', 'PENDING_APPROVAL')
                          OR (status = 'HELD' AND hold_expires_at > :now)
                      )
                    """, new MapSqlParameterSource()
                    .addValue("userId", user.getId())
                    .addValue("now", Timestamp.from(now)), Long.class);
            int max = properties.studentQuota().maxActiveBookings();
            if (activeCount != null && activeCount >= max) {
                throw new ApiErrorException(
                        HttpStatus.CONFLICT,
                        ErrorCode.QUOTA_EXCEEDED,
                        "Student active booking quota exceeded (max " + max + ")"
                );
            }
        } else {
            Long holdCount = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM bookings
                    WHERE user_id = :userId
                      AND status = 'HELD'
                      AND hold_expires_at > :now
                    """, new MapSqlParameterSource()
                    .addValue("userId", user.getId())
                    .addValue("now", Timestamp.from(now)), Long.class);
            int maxHolds = user.getRole() == Role.CLUB_REP
                    ? properties.holds().maxConcurrentHoldsClubRep()
                    : properties.holds().maxConcurrentHoldsNonStudent();
            if (holdCount != null && holdCount >= maxHolds) {
                throw new ApiErrorException(
                        HttpStatus.CONFLICT,
                        ErrorCode.HOLD_LIMIT_EXCEEDED,
                        "Maximum concurrent active holds reached (" + maxHolds + ")"
                );
            }
        }
    }

    private void enforceNoUserDoubleBooking(Long userId, Instant start, Instant end, Instant now) {
        List<Map<String, Object>> overlaps = jdbc.query("""
                SELECT b.id, r.code, b.start_time, b.end_time, b.status
                FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                WHERE b.user_id = :userId
                  AND b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED')
                  AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                  AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                ORDER BY b.start_time ASC
                LIMIT 1
                """, new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("start", Timestamp.from(start))
                .addValue("end", Timestamp.from(end))
                .addValue("now", Timestamp.from(now)),
                (rs, i) -> Map.of(
                        "bookingId", rs.getLong("id"),
                        "resourceCode", rs.getString("code"),
                        "startTime", rs.getTimestamp("start_time").toInstant().toString(),
                        "endTime", rs.getTimestamp("end_time").toInstant().toString(),
                        "status", rs.getString("status")
                ));
        if (!overlaps.isEmpty()) {
            Map<String, Object> existing = overlaps.get(0);
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.BOOKING_CONFLICT,
                    "Double booking is not allowed: you already have an active booking on "
                            + existing.get("resourceCode") + " during this time window",
                    Map.of("doubleBooking", true, "existingBooking", existing)
            );
        }
    }

    private List<Long> resolveHierarchyIds(Long lockTargetId, Resource target) {
        if (target.getResourceType() == ResourceType.LAB || target.getResourceType() == ResourceType.LAB_SEAT) {
            List<Long> childIds = resourceRepository.findChildIdsByParentId(lockTargetId);
            java.util.ArrayList<Long> all = new java.util.ArrayList<>(childIds.size() + 1);
            all.add(lockTargetId);
            all.addAll(childIds);
            return all;
        }
        return List.of(lockTargetId);
    }

    private record OverlapRow(
            Long bookingId,
            Long resourceId,
            Long resourceParentId,
            String resourceCode,
            Instant startTime,
            Instant endTime,
            String status,
            String ownerRole
    ) {}

    private List<OverlapRow> findActiveOverlaps(Resource target, Instant start, Instant end, boolean forUpdate) {
        String resourceClause = switch (target.getResourceType()) {
            case LAB_SEAT -> " (b.resource_id = :resourceId OR b.resource_id = :parentId) ";
            case LAB -> " (b.resource_id = :resourceId OR r.parent_id = :resourceId) ";
            default -> " b.resource_id = :resourceId ";
        };
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("resourceId", target.getId())
                .addValue("parentId", target.getParentId())
                .addValue("start", Timestamp.from(start))
                .addValue("end", Timestamp.from(end));

        String sql = """
                SELECT b.id AS booking_id,
                       b.resource_id,
                       r.parent_id AS resource_parent_id,
                       r.code AS resource_code,
                       b.start_time,
                       b.end_time,
                       b.status,
                       u.role AS owner_role
                FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                JOIN users u ON u.id = b.user_id
                WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
                  AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                  AND """ + resourceClause + " ORDER BY b.id ASC" + (forUpdate ? " FOR UPDATE OF b" : "");

        return jdbc.query(sql, params, (rs, rowNum) -> new OverlapRow(
                rs.getLong("booking_id"),
                rs.getLong("resource_id"),
                rs.getObject("resource_parent_id", Long.class),
                rs.getString("resource_code"),
                rs.getTimestamp("start_time").toInstant(),
                rs.getTimestamp("end_time").toInstant(),
                rs.getString("status"),
                rs.getString("owner_role")
        ));
    }

    private boolean isPreemptable(Long labId, OverlapRow row) {
        return labId.equals(row.resourceParentId())
                && "STUDENT".equals(row.ownerRole())
                && ("HELD".equals(row.status())
                    || "PENDING_APPROVAL".equals(row.status())
                    || "CONFIRMED".equals(row.status()));
    }

    private BookingDtos.ConflictInfo toConflictInfo(OverlapRow row, boolean preemptable) {
        return new BookingDtos.ConflictInfo(
                row.bookingId(),
                row.resourceId(),
                row.resourceCode(),
                row.startTime(),
                row.endTime(),
                row.status(),
                preemptable
        );
    }

    private ApiErrorException buildConflictException(Role callerRole, Resource target, List<OverlapRow> overlaps) {
        boolean canPreempt = target.getResourceType() == ResourceType.LAB
                && RolePermissions.canPreempt(callerRole)
                && overlaps.stream().allMatch(o -> isPreemptable(target.getId(), o));

        List<BookingDtos.ConflictInfo> conflicts = overlaps.stream()
                .map(o -> toConflictInfo(o, target.getResourceType() == ResourceType.LAB && isPreemptable(target.getId(), o)))
                .toList();

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("conflicts", conflicts);
        details.put("canPreempt", canPreempt);
        if (canPreempt) {
            details.put("preemptableBookingIds", overlaps.stream().map(OverlapRow::bookingId).sorted().toList());
        }
        return new ApiErrorException(
                HttpStatus.CONFLICT,
                ErrorCode.BOOKING_CONFLICT,
                canPreempt
                        ? "Overlapping student seat bookings exist; use preempt-and-book to override"
                        : "Overlapping active booking exists for this resource",
                new HashMap<>(details)
        );
    }
}
