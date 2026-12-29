package com.campusslot.resource;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusCalendar;
import com.campusslot.common.ErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class ResourceSearchService {

    /** Statuses that occupy a slot. COMPLETED (checked out early) deliberately releases it. */
    static final String ACTIVE_STATUSES = "('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')";

    private static final String RESOURCE_COLUMNS = """
            r.id, r.parent_id, p.code AS parent_code, r.code, r.name,
            r.resource_type, r.capacity, r.amenities, r.active,
            r.lock_status, r.incharge_user_id, iu.full_name AS incharge_name,
            CASE WHEN r.resource_type = 'LAB'
                 THEN (SELECT COUNT(*) FROM resources s WHERE s.parent_id = r.id AND s.active = true)
                 ELSE NULL END AS seat_count
            """;

    private static final String RESOURCE_JOINS = """
            FROM resources r
            LEFT JOIN resources p ON p.id = r.parent_id
            LEFT JOIN users iu ON iu.id = r.incharge_user_id
            """;

    private final NamedParameterJdbcTemplate jdbc;
    private final ResourceRepository resourceRepository;
    private final ZoneId campusZoneId;
    private final CampusCalendar calendar;
    private final Clock clock;

    public ResourceSearchService(
            NamedParameterJdbcTemplate jdbc,
            ResourceRepository resourceRepository,
            ZoneId campusZoneId,
            CampusCalendar calendar,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.resourceRepository = resourceRepository;
        this.campusZoneId = campusZoneId;
        this.calendar = calendar;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ResourceDtos.PagedResponse<ResourceDtos.ResourceResponse> search(
            AuthenticatedUser caller,
            ResourceType type,
            Integer minCapacity,
            List<String> amenities,
            Instant start,
            Instant end,
            boolean availableOnly,
            boolean bookableOnly,
            boolean excludeSeats,
            int page,
            int size
    ) {
        if (availableOnly) {
            if (start == null || end == null) {
                throw new ApiErrorException(
                        HttpStatus.BAD_REQUEST,
                        ErrorCode.VALIDATION_ERROR,
                        "Both start and end are required when availableOnly=true"
                );
            }
            if (!start.isBefore(end)) {
                throw new ApiErrorException(
                        HttpStatus.BAD_REQUEST,
                        ErrorCode.VALIDATION_ERROR,
                        "start must be before end"
                );
            }
        }
        int safePage = Math.max(0, page);
        int safeSize = Math.min(Math.max(1, size), 100);

        List<String> normalizedAmenities = normalizeAmenities(amenities);

        Set<ResourceType> allowedTypes = bookableOnly ? RolePermissions.bookableTypesFor(caller.role()) : Set.of();

        StringBuilder where = new StringBuilder(" WHERE r.active = true ");
        MapSqlParameterSource params = new MapSqlParameterSource();

        if (bookableOnly) {
            if (allowedTypes.isEmpty()) {
                return new ResourceDtos.PagedResponse<>(List.of(), safePage, safeSize, 0, 0);
            }
            if (type != null && !allowedTypes.contains(type)) {
                return new ResourceDtos.PagedResponse<>(List.of(), safePage, safeSize, 0, 0);
            }
            where.append(" AND r.resource_type IN (:allowedTypes) ");
            params.addValue("allowedTypes", allowedTypes.stream().map(Enum::name).collect(Collectors.toList()));
        }
        if (excludeSeats) {
            where.append(" AND r.resource_type <> 'LAB_SEAT' ");
        }

        if (type != null) {
            where.append(" AND r.resource_type = :type ");
            params.addValue("type", type.name());
        }
        if (minCapacity != null) {
            where.append(" AND r.capacity >= :minCapacity ");
            params.addValue("minCapacity", minCapacity);
        }
        if (!normalizedAmenities.isEmpty()) {
            where.append(" AND r.amenities @> CAST(:amenities AS text[]) ");
            params.addValue("amenities", toPgTextArrayLiteral(normalizedAmenities));
        }
        if (availableOnly) {
            Instant now = clock.instant();
            params.addValue("start", Timestamp.from(start));
            params.addValue("end", Timestamp.from(end));
            params.addValue("now", Timestamp.from(now));
            where.append("""
                     AND NOT EXISTS (
                         SELECT 1 FROM bookings b
                         LEFT JOIN resources br ON br.id = b.resource_id
                         WHERE b.status IN """).append(ACTIVE_STATUSES).append("""

                           AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                           AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                           AND (
                               b.resource_id = r.id
                               OR (r.parent_id IS NOT NULL AND b.resource_id = r.parent_id)
                               OR (r.resource_type = 'LAB' AND br.parent_id = r.id)
                           )
                     )
                    """);
        }

        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM resources r " + where, params, Long.class);
        long totalElements = total == null ? 0L : total;
        int totalPages = totalElements == 0 ? 0 : (int) Math.ceil((double) totalElements / safeSize);

        params.addValue("limit", safeSize);
        params.addValue("offset", safePage * safeSize);

        String selectSql = "SELECT " + RESOURCE_COLUMNS + RESOURCE_JOINS
                + where + " ORDER BY r.code ASC LIMIT :limit OFFSET :offset";

        List<ResourceDtos.ResourceResponse> items = jdbc.query(selectSql, params, this::mapResourceRow);
        return new ResourceDtos.PagedResponse<>(items, safePage, safeSize, totalElements, totalPages);
    }

    /** Keyword fallback; students are shown whole labs (their seats are grouped inside), never loose seats. */
    @Transactional(readOnly = true)
    public List<ResourceDtos.ResourceResponse> keywordFallbackSearch(AuthenticatedUser caller, String query, int limit) {
        Set<ResourceType> allowedTypes = caller.role() == Role.STUDENT
                ? Set.of(ResourceType.LAB)
                : RolePermissions.bookableTypesFor(caller.role());
        if (allowedTypes.isEmpty()) {
            return List.of();
        }
        List<String> tokens = Arrays.stream(query.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+"))
                .filter(t -> t.length() >= 2)
                .distinct()
                .limit(8)
                .toList();

        MapSqlParameterSource params = new MapSqlParameterSource();
        params.addValue("allowedTypes", allowedTypes.stream().map(Enum::name).toList());
        params.addValue("limit", Math.min(Math.max(1, limit), 50));

        StringBuilder sql = new StringBuilder("SELECT " + RESOURCE_COLUMNS + RESOURCE_JOINS + """
                WHERE r.active = true
                  AND r.resource_type IN (:allowedTypes)
                """);

        if (!tokens.isEmpty()) {
            sql.append(" AND (");
            List<String> clauses = new ArrayList<>();
            for (int i = 0; i < tokens.size(); i++) {
                String pName = "tok" + i;
                params.addValue(pName, "%" + tokens.get(i) + "%");
                clauses.add(
                        "(lower(r.name) LIKE :" + pName
                        + " OR lower(r.code) LIKE :" + pName
                        + " OR lower(r.resource_type) LIKE :" + pName
                        + " OR lower(array_to_string(r.amenities, ' ')) LIKE :" + pName + ")"
                );
            }
            sql.append(String.join(" OR ", clauses)).append(")");
        }
        sql.append(" ORDER BY r.code ASC LIMIT :limit");
        return jdbc.query(sql.toString(), params, this::mapResourceRow);
    }

    /**
     * Every active lab exactly once with all of its seats grouped inside, availability computed for [start, end).
     * Uses three queries in total regardless of lab/seat count.
     */
    @Transactional(readOnly = true)
    public ResourceDtos.LabsWithSeatsResponse labsWithSeats(Instant start, Instant end, List<String> amenities) {
        if ((start == null) != (end == null)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Provide both start and end, or neither");
        }
        if (start == null) {
            CampusCalendar.Window w = calendar.defaultWindow();
            start = w.start();
            end = w.end();
        }
        if (!start.isBefore(end)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "start must be before end");
        }
        Instant now = clock.instant();
        List<String> normalizedAmenities = normalizeAmenities(amenities);

        MapSqlParameterSource labParams = new MapSqlParameterSource();
        StringBuilder labSql = new StringBuilder("SELECT " + RESOURCE_COLUMNS + RESOURCE_JOINS
                + " WHERE r.active = true AND r.resource_type = 'LAB' ");
        if (!normalizedAmenities.isEmpty()) {
            labSql.append(" AND r.amenities @> CAST(:amenities AS text[]) ");
            labParams.addValue("amenities", toPgTextArrayLiteral(normalizedAmenities));
        }
        labSql.append(" ORDER BY r.code ASC");
        List<ResourceDtos.ResourceResponse> labs = jdbc.query(labSql.toString(), labParams, this::mapResourceRow);
        if (labs.isEmpty()) {
            return new ResourceDtos.LabsWithSeatsResponse(start, end, List.of());
        }
        List<Long> labIds = labs.stream().map(ResourceDtos.ResourceResponse::id).toList();

        record SeatRow(Long id, Long labId, String code) {}
        List<SeatRow> seatRows = jdbc.query("""
                SELECT s.id, s.parent_id, s.code
                FROM resources s
                WHERE s.active = true AND s.parent_id IN (:labIds)
                ORDER BY s.code ASC
                """, new MapSqlParameterSource("labIds", labIds),
                (rs, i) -> new SeatRow(rs.getLong("id"), rs.getLong("parent_id"), rs.getString("code")));

        record BlockRow(Long resourceId, Long parentId, String status) {}
        List<BlockRow> blocks = jdbc.query("""
                SELECT b.resource_id, res.parent_id, b.status
                FROM bookings b
                JOIN resources res ON res.id = b.resource_id
                WHERE b.status IN """ + ACTIVE_STATUSES + """

                  AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                  AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                  AND (res.id IN (:labIds) OR res.parent_id IN (:labIds))
                """, new MapSqlParameterSource()
                .addValue("labIds", labIds)
                .addValue("start", Timestamp.from(start))
                .addValue("end", Timestamp.from(end))
                .addValue("now", Timestamp.from(now)),
                (rs, i) -> new BlockRow(rs.getLong("resource_id"), rs.getObject("parent_id", Long.class), rs.getString("status")));

        Map<Long, String> wholeLabBlock = new HashMap<>();
        Map<Long, String> seatBlock = new HashMap<>();
        for (BlockRow b : blocks) {
            if (b.parentId() == null) {
                wholeLabBlock.putIfAbsent(b.resourceId(), b.status());
            } else {
                seatBlock.putIfAbsent(b.resourceId(), b.status());
            }
        }
        Map<Long, List<SeatRow>> seatsByLab = new LinkedHashMap<>();
        for (SeatRow s : seatRows) {
            seatsByLab.computeIfAbsent(s.labId(), k -> new ArrayList<>()).add(s);
        }

        List<ResourceDtos.LabWithSeats> result = new ArrayList<>();
        for (ResourceDtos.ResourceResponse lab : labs) {
            String labBlock = wholeLabBlock.get(lab.id());
            boolean labBlocked = labBlock != null;
            List<ResourceDtos.SeatSlot> seats = new ArrayList<>();
            int available = 0;
            for (SeatRow s : seatsByLab.getOrDefault(lab.id(), List.of())) {
                String seatStatus = seatBlock.get(s.id());
                boolean free = !labBlocked && seatStatus == null;
                if (free) {
                    available++;
                }
                String blocking = labBlocked ? "LAB_" + labBlock : seatStatus;
                seats.add(new ResourceDtos.SeatSlot(s.id(), s.code(), seatLabel(s.code()), free, free ? null : blocking));
            }
            result.add(new ResourceDtos.LabWithSeats(
                    lab.id(), lab.code(), lab.name(), lab.capacity(), lab.amenities(), lab.lockStatus(),
                    lab.inchargeUserId(), lab.inchargeName(),
                    labBlocked, labBlock, seats.size(), available, seats
            ));
        }
        return new ResourceDtos.LabsWithSeatsResponse(start, end, result);
    }

    /** Labs (never loose seats) that still have at least one free seat in the window; used for student smart search. */
    @Transactional(readOnly = true)
    public List<ResourceDtos.ResourceResponse> labsWithFreeSeats(
            Integer minCapacity, List<String> amenities, Instant start, Instant end
    ) {
        return labsWithSeats(start, end, amenities).labs().stream()
                .filter(l -> l.availableSeats() > 0)
                .filter(l -> minCapacity == null || l.capacity() >= minCapacity)
                .map(l -> new ResourceDtos.ResourceResponse(
                        l.labId(), null, null, l.code(), l.name(), ResourceType.LAB, l.capacity(), l.amenities(), true,
                        l.lockStatus(), l.inchargeUserId(), l.inchargeName(), l.totalSeats()))
                .toList();
    }

    /** Read-only list of classrooms that are free for the whole window, with how long they stay free. */
    @Transactional(readOnly = true)
    public ResourceDtos.EmptyRoomsResponse emptyRooms(Instant start, Instant end) {
        if ((start == null) != (end == null)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Provide both start and end, or neither");
        }
        if (start == null) {
            CampusCalendar.Window w = calendar.defaultWindow();
            start = w.start();
            end = w.end();
        }
        if (!start.isBefore(end)) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "start must be before end");
        }
        calendar.assertWithinOperatingHours(start, end);

        Instant now = clock.instant();
        Instant dayClose = calendar.closeOn(start.atZone(campusZoneId).toLocalDate());
        final Instant windowStart = start;

        List<ResourceDtos.EmptyRoom> rooms = jdbc.query("""
                SELECT r.id, r.code, r.name, r.capacity, r.amenities, r.lock_status,
                       (SELECT MIN(b2.start_time) FROM bookings b2
                         WHERE b2.resource_id = r.id
                           AND b2.status IN """ + ACTIVE_STATUSES + """

                           AND (b2.status <> 'HELD' OR b2.hold_expires_at > :now)
                           AND b2.start_time >= :start
                           AND b2.start_time < :dayClose) AS next_start
                FROM resources r
                WHERE r.active = true AND r.resource_type = 'CLASSROOM'
                  AND NOT EXISTS (
                      SELECT 1 FROM bookings b
                      WHERE b.resource_id = r.id
                        AND b.status IN """ + ACTIVE_STATUSES + """

                        AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                        AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                  )
                ORDER BY r.code ASC
                """, new MapSqlParameterSource()
                .addValue("start", Timestamp.from(start))
                .addValue("end", Timestamp.from(end))
                .addValue("now", Timestamp.from(now))
                .addValue("dayClose", Timestamp.from(dayClose)),
                (rs, i) -> {
                    Array arr = rs.getArray("amenities");
                    List<String> amenities = arr == null ? List.of() : Arrays.asList((String[]) arr.getArray());
                    Timestamp next = rs.getTimestamp("next_start");
                    return new ResourceDtos.EmptyRoom(
                            rs.getLong("id"),
                            rs.getString("code"),
                            rs.getString("name"),
                            rs.getInt("capacity"),
                            amenities,
                            LockStatus.valueOf(rs.getString("lock_status")),
                            windowStart,
                            next != null ? next.toInstant() : dayClose
                    );
                });
        return new ResourceDtos.EmptyRoomsResponse(
                start, end, calendar.openLabel() + "-" + calendar.closeLabel(), rooms);
    }

    @Transactional(readOnly = true)
    public ResourceDtos.ResourceScheduleResponse getSchedule(AuthenticatedUser caller, Long resourceId, LocalDate date) {
        Resource resource = resourceRepository.findByIdWithParent(resourceId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));

        Instant dayStart = date.atStartOfDay(campusZoneId).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(campusZoneId).toInstant();
        Instant opens = calendar.openOn(date);
        Instant closes = calendar.closeOn(date);
        Instant now = clock.instant();

        Resource lab = resource.getResourceType() == ResourceType.LAB ? resource
                : (resource.getResourceType() == ResourceType.LAB_SEAT ? resource.getParent() : null);
        boolean callerInchargeOfLab = caller.role() == Role.LAB_INCHARGE && lab != null
                && caller.id().equals(lab.getInchargeUserId());

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("resourceId", resource.getId())
                .addValue("parentId", resource.getParentId(), java.sql.Types.BIGINT)
                .addValue("isLab", resource.getResourceType() == ResourceType.LAB)
                .addValue("dayStart", Timestamp.from(dayStart))
                .addValue("dayEnd", Timestamp.from(dayEnd))
                .addValue("now", Timestamp.from(now));

        String sql = """
                SELECT b.id AS booking_id,
                       b.resource_id,
                       r.code AS resource_code,
                       b.start_time,
                       b.end_time,
                       b.status,
                       b.purpose,
                       b.organizer_label,
                       b.user_id,
                       u.full_name,
                       u.email
                FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                JOIN users u ON u.id = b.user_id
                WHERE b.status IN """ + ACTIVE_STATUSES + """

                  AND (b.status <> 'HELD' OR b.hold_expires_at > :now)
                  AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:dayStart, :dayEnd, '[)')
                  AND (
                      b.resource_id = :resourceId
                      OR (:parentId IS NOT NULL AND b.resource_id = :parentId)
                      OR (:isLab = true AND r.parent_id = :resourceId)
                  )
                ORDER BY b.start_time ASC, r.code ASC
                """;

        List<ResourceDtos.ScheduleBlock> blocks = jdbc.query(sql, params, (rs, rowNum) -> {
            long ownerId = rs.getLong("user_id");
            String status = rs.getString("status");
            boolean institutional = "ACADEMIC_BLOCK".equals(status) || "MAINTENANCE_BLOCK".equals(status);
            boolean canSeeIdentity = caller.isAdmin()
                    || caller.role() == Role.SECURITY
                    || callerInchargeOfLab
                    || caller.id().equals(ownerId);

            String label = rs.getString("organizer_label");
            String holder = institutional ? label : (canSeeIdentity ? rs.getString("full_name") : null);
            return new ResourceDtos.ScheduleBlock(
                    rs.getLong("booking_id"),
                    rs.getLong("resource_id"),
                    rs.getString("resource_code"),
                    rs.getTimestamp("start_time").toInstant(),
                    rs.getTimestamp("end_time").toInstant(),
                    status,
                    institutional || canSeeIdentity ? rs.getString("purpose") : null,
                    holder,
                    !institutional && canSeeIdentity ? rs.getString("email") : null
            );
        });

        List<ResourceDtos.OpenInterval> openIntervals = computeOpenIntervals(opens, closes, blocks);

        return new ResourceDtos.ResourceScheduleResponse(
                resource.getId(),
                resource.getCode(),
                resource.getName(),
                resource.getResourceType(),
                date.toString(),
                campusZoneId.getId(),
                opens,
                closes,
                blocks,
                openIntervals
        );
    }

    private List<ResourceDtos.OpenInterval> computeOpenIntervals(
            Instant windowStart,
            Instant windowEnd,
            List<ResourceDtos.ScheduleBlock> blocks
    ) {
        if (blocks.isEmpty()) {
            return List.of(new ResourceDtos.OpenInterval(windowStart, windowEnd));
        }
        List<ResourceDtos.OpenInterval> busy = blocks.stream()
                .map(b -> new ResourceDtos.OpenInterval(
                        b.startTime().isBefore(windowStart) ? windowStart : b.startTime(),
                        b.endTime().isAfter(windowEnd) ? windowEnd : b.endTime()
                ))
                .filter(i -> i.startTime().isBefore(i.endTime()))
                .sorted(Comparator.comparing(ResourceDtos.OpenInterval::startTime))
                .toList();

        List<ResourceDtos.OpenInterval> open = new ArrayList<>();
        Instant cursor = windowStart;
        for (ResourceDtos.OpenInterval interval : busy) {
            if (interval.startTime().isAfter(cursor)) {
                open.add(new ResourceDtos.OpenInterval(cursor, interval.startTime()));
            }
            if (interval.endTime().isAfter(cursor)) {
                cursor = interval.endTime();
            }
        }
        if (cursor.isBefore(windowEnd)) {
            open.add(new ResourceDtos.OpenInterval(cursor, windowEnd));
        }
        return open;
    }

    private ResourceDtos.ResourceResponse mapResourceRow(ResultSet rs, int rowNum) throws SQLException {
        Long parentId = rs.getObject("parent_id", Long.class);
        Array amenitiesArr = rs.getArray("amenities");
        List<String> amenities = amenitiesArr == null
                ? List.of()
                : Arrays.asList((String[]) amenitiesArr.getArray());
        Long seatCount = rs.getObject("seat_count", Long.class);
        return new ResourceDtos.ResourceResponse(
                rs.getLong("id"),
                parentId,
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
    }

    private static String seatLabel(String code) {
        int idx = code.lastIndexOf('-');
        return idx >= 0 ? code.substring(idx + 1) : code;
    }

    private List<String> normalizeAmenities(List<String> amenities) {
        return amenities == null ? List.of() : amenities.stream()
                .filter(a -> a != null && !a.isBlank())
                .map(AmenityVocabulary::normalize)
                .distinct()
                .toList();
    }

    private String toPgTextArrayLiteral(List<String> values) {
        return "{" + values.stream()
                .map(v -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .collect(Collectors.joining(",")) + "}";
    }
}
