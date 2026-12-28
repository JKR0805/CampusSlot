package com.campusslot.security;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingStatus;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@Service
public class SecurityVerificationService {

    private final BookingRepository bookingRepository;
    private final ResourceRepository resourceRepository;
    private final QrPassService qrPassService;
    private final AuditService auditService;
    private final NamedParameterJdbcTemplate jdbc;
    private final int checkInGraceMinutes;
    private final Clock clock;

    public SecurityVerificationService(
            BookingRepository bookingRepository,
            ResourceRepository resourceRepository,
            QrPassService qrPassService,
            AuditService auditService,
            NamedParameterJdbcTemplate jdbc,
            CampusSlotProperties properties,
            Clock clock
    ) {
        this.bookingRepository = bookingRepository;
        this.resourceRepository = resourceRepository;
        this.qrPassService = qrPassService;
        this.auditService = auditService;
        this.jdbc = jdbc;
        this.checkInGraceMinutes = properties.security().checkInGraceMinutes();
        this.clock = clock;
    }

    public record OccupantBookingSummary(
            Long bookingId,
            Long resourceId,
            String resourceCode,
            String resourceName,
            ResourceType resourceType,
            String parentResourceCode,
            Long holderId,
            String holderName,
            String holderEmail,
            Role holderRole,
            String holderDepartment,
            String status,
            String purpose,
            Instant startTime,
            Instant endTime,
            Instant checkedInAt,
            Long checkedInBy
    ) {
        static OccupantBookingSummary from(Booking b) {
            var r = b.getResource();
            var u = b.getUser();
            return new OccupantBookingSummary(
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
                    u.getDepartment(),
                    b.getStatus().name(),
                    b.getPurpose(),
                    b.getStartTime(),
                    b.getEndTime(),
                    b.getCheckedInAt(),
                    b.getCheckedInBy()
            );
        }
    }

    public record RoomOccupancyResponse(
            Long resourceId,
            String code,
            String name,
            ResourceType resourceType,
            Instant queriedAt,
            boolean currentlyOccupied,
            List<OccupantBookingSummary> currentBookings,
            List<OccupantBookingSummary> upcomingBookings
    ) {}

    public record VerifyQrRequest(
            @Size(max = 256) String qrToken,
            Long bookingId,
            @Size(max = 32) String manualCode,
            Long expectedResourceId,
            boolean recordCheckIn
    ) {}

    public record VerifyQrResponse(
            boolean valid,
            String verdict,
            String reason,
            boolean checkInRecorded,
            OccupantBookingSummary booking
    ) {}

    @Transactional(readOnly = true)
    public List<OccupantBookingSummary> listActiveOccupancy(Instant at, ResourceType typeFilter) {
        Instant queryTime = at != null ? at : clock.instant();
        Instant now = clock.instant();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("queryTime", Timestamp.from(queryTime))
                .addValue("now", Timestamp.from(now));

        StringBuilder sql = new StringBuilder("""
                SELECT b.id AS booking_id,
                       b.resource_id,
                       r.code AS resource_code,
                       r.name AS resource_name,
                       r.resource_type,
                       p.code AS parent_code,
                       u.id AS holder_id,
                       u.full_name AS holder_name,
                       u.email AS holder_email,
                       u.role AS holder_role,
                       u.department AS holder_department,
                       b.status,
                       b.purpose,
                       b.start_time,
                       b.end_time,
                       b.checked_in_at,
                       b.checked_in_by
                FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                LEFT JOIN resources p ON p.id = r.parent_id
                JOIN users u ON u.id = b.user_id
                WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                  AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                  AND b.start_time <= :queryTime
                  AND b.end_time > :queryTime
                """);
        if (typeFilter != null) {
            sql.append(" AND r.resource_type = :typeFilter ");
            params.addValue("typeFilter", typeFilter.name());
        }
        sql.append(" ORDER BY r.code ASC, b.start_time ASC");
        return jdbc.query(sql.toString(), params, this::mapOccupantRow);
    }

    @Transactional(readOnly = true)
    public RoomOccupancyResponse getRoomOccupancy(Long resourceId, Instant at) {
        Resource resource = resourceRepository.findByIdWithParent(resourceId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));
        return buildRoomOccupancy(resource, at);
    }

    @Transactional(readOnly = true)
    public RoomOccupancyResponse getRoomOccupancyByCode(String code, Instant at) {
        Resource resource = resourceRepository.findByCode(code.trim().toUpperCase(Locale.ROOT))
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));
        return buildRoomOccupancy(resource, at);
    }

    private RoomOccupancyResponse buildRoomOccupancy(Resource resource, Instant at) {
        Instant queryTime = at != null ? at : clock.instant();
        Instant upcomingEnd = queryTime.plus(12, ChronoUnit.HOURS);
        Instant now = clock.instant();

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("resourceId", resource.getId())
                .addValue("parentId", resource.getParentId(), java.sql.Types.BIGINT)
                .addValue("isLab", resource.getResourceType() == ResourceType.LAB)
                .addValue("queryTime", Timestamp.from(queryTime))
                .addValue("upcomingEnd", Timestamp.from(upcomingEnd))
                .addValue("now", Timestamp.from(now));

        String baseSelect = """
                SELECT b.id AS booking_id,
                       b.resource_id,
                       r.code AS resource_code,
                       r.name AS resource_name,
                       r.resource_type,
                       p.code AS parent_code,
                       u.id AS holder_id,
                       u.full_name AS holder_name,
                       u.email AS holder_email,
                       u.role AS holder_role,
                       u.department AS holder_department,
                       b.status,
                       b.purpose,
                       b.start_time,
                       b.end_time,
                       b.checked_in_at,
                       b.checked_in_by
                FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                LEFT JOIN resources p ON p.id = r.parent_id
                JOIN users u ON u.id = b.user_id
                WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                  AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                  AND (
                      b.resource_id = :resourceId
                      OR (:parentId IS NOT NULL AND b.resource_id = :parentId)
                      OR (:isLab = true AND r.parent_id = :resourceId)
                  )
                """;

        List<OccupantBookingSummary> current = jdbc.query(
                baseSelect + " AND b.start_time <= :queryTime AND b.end_time > :queryTime ORDER BY b.start_time ASC, r.code ASC",
                params, this::mapOccupantRow
        );
        List<OccupantBookingSummary> upcoming = jdbc.query(
                baseSelect + " AND b.start_time > :queryTime AND b.start_time <= :upcomingEnd ORDER BY b.start_time ASC, r.code ASC",
                params, this::mapOccupantRow
        );

        return new RoomOccupancyResponse(
                resource.getId(),
                resource.getCode(),
                resource.getName(),
                resource.getResourceType(),
                queryTime,
                !current.isEmpty(),
                current,
                upcoming
        );
    }

    @Transactional
    public VerifyQrResponse verifyQr(AuthenticatedUser actor, VerifyQrRequest request) {
        boolean hasQrToken = request.qrToken() != null && !request.qrToken().isBlank();
        boolean hasManual = request.bookingId() != null && request.manualCode() != null && !request.manualCode().isBlank();

        if (!hasQrToken && !hasManual) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Provide either qrToken or both bookingId and manualCode"
            );
        }

        Optional<QrPassService.ParsedQrToken> parsedOpt = Optional.empty();
        Long bookingId;
        if (hasQrToken) {
            parsedOpt = qrPassService.parseToken(request.qrToken());
            if (parsedOpt.isEmpty()) {
                return recordFailureAndReturn(actor, null, "INVALID_SIGNATURE", "Malformed QR token", null);
            }
            bookingId = parsedOpt.get().bookingId();
        } else {
            bookingId = request.bookingId();
        }

        Optional<Booking> bookingOpt = bookingRepository.findByIdWithResourceAndUserForUpdate(bookingId);
        if (bookingOpt.isEmpty()) {
            return recordFailureAndReturn(actor, null, "INVALID_SIGNATURE", "Reservation not found for QR pass", null);
        }
        Booking booking = bookingOpt.get();

        boolean sigOk = hasQrToken
                ? qrPassService.verifyFullToken(booking, parsedOpt.get())
                : qrPassService.verifyManualCode(booking, request.manualCode());
        if (!sigOk) {
            return recordFailureAndReturn(actor, booking.getId(), "INVALID_SIGNATURE", "Invalid or forged QR verification code", null);
        }

        OccupantBookingSummary summary = OccupantBookingSummary.from(booking);

        if (booking.getStatus() != BookingStatus.CONFIRMED) {
            String verdict = "BOOKING_" + booking.getStatus().name();
            return recordFailureAndReturn(
                    actor,
                    booking.getId(),
                    verdict,
                    "Reservation is not active (status: " + booking.getStatus() + ")",
                    summary
            );
        }

        if (request.expectedResourceId() != null) {
            boolean matchesResource = request.expectedResourceId().equals(booking.getResourceId())
                    || (booking.getResource().getParentId() != null
                        && request.expectedResourceId().equals(booking.getResource().getParentId()));
            if (!matchesResource) {
                return recordFailureAndReturn(
                        actor,
                        booking.getId(),
                        "WRONG_RESOURCE",
                        "Pass is for " + booking.getResource().getCode() + ", not the requested room",
                        summary
                );
            }
        }

        Instant now = clock.instant();
        Instant earliestAllowed = booking.getStartTime().minus(checkInGraceMinutes, ChronoUnit.MINUTES);
        if (now.isBefore(earliestAllowed)) {
            return recordFailureAndReturn(
                    actor,
                    booking.getId(),
                    "TOO_EARLY",
                    "Check-in opens " + checkInGraceMinutes + " minutes before start time",
                    summary
            );
        }
        if (!now.isBefore(booking.getEndTime())) {
            return recordFailureAndReturn(
                    actor,
                    booking.getId(),
                    "BOOKING_ENDED",
                    "Reservation time window has already ended",
                    summary
            );
        }

        boolean alreadyCheckedIn = booking.getCheckedInAt() != null;
        if (request.recordCheckIn() && !alreadyCheckedIn) {
            booking.markCheckedIn(actor.id(), now);
            auditService.record(
                    booking.getId(),
                    actor.id(),
                    actor.role().name(),
                    "BOOKING_CHECKED_IN",
                    booking.getStatus().name(),
                    booking.getStatus().name(),
                    "Verified via " + (hasQrToken ? "QR scan" : "manual code"),
                    Map.of("resourceCode", booking.getResource().getCode())
            );
            return new VerifyQrResponse(
                    true,
                    "VALID_CHECKED_IN",
                    "Pass verified and check-in recorded",
                    true,
                    OccupantBookingSummary.from(booking)
            );
        }

        auditService.record(
                booking.getId(),
                actor.id(),
                actor.role().name(),
                "QR_VERIFIED",
                booking.getStatus().name(),
                booking.getStatus().name(),
                alreadyCheckedIn ? "Re-verified already checked-in reservation" : "Verified without check-in",
                Map.of("resourceCode", booking.getResource().getCode(), "method", hasQrToken ? "qr" : "manual")
        );
        return new VerifyQrResponse(
                true,
                alreadyCheckedIn ? "ALREADY_CHECKED_IN" : "VALID",
                alreadyCheckedIn ? "Pass is valid (already checked in)" : "Pass is valid",
                false,
                summary
        );
    }

    private VerifyQrResponse recordFailureAndReturn(
            AuthenticatedUser actor,
            Long bookingId,
            String verdict,
            String reason,
            OccupantBookingSummary booking
    ) {
        auditService.record(
                bookingId,
                actor.id(),
                actor.role().name(),
                "QR_VERIFICATION_FAILED",
                null,
                null,
                reason,
                Map.of("verdict", verdict)
        );
        return new VerifyQrResponse(false, verdict, reason, false, booking);
    }

    private OccupantBookingSummary mapOccupantRow(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
        Timestamp checkedInTs = rs.getTimestamp("checked_in_at");
        return new OccupantBookingSummary(
                rs.getLong("booking_id"),
                rs.getLong("resource_id"),
                rs.getString("resource_code"),
                rs.getString("resource_name"),
                ResourceType.valueOf(rs.getString("resource_type")),
                rs.getString("parent_code"),
                rs.getLong("holder_id"),
                rs.getString("holder_name"),
                rs.getString("holder_email"),
                Role.valueOf(rs.getString("holder_role")),
                rs.getString("holder_department"),
                rs.getString("status"),
                rs.getString("purpose"),
                rs.getTimestamp("start_time").toInstant(),
                rs.getTimestamp("end_time").toInstant(),
                checkedInTs != null ? checkedInTs.toInstant() : null,
                rs.getObject("checked_in_by", Long.class)
        );
    }
}
