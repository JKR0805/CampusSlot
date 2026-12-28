package com.campusslot.resource;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.common.ApiErrorException;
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
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class ResourceSearchService {

    private final NamedParameterJdbcTemplate jdbc;
    private final ResourceRepository resourceRepository;
    private final ZoneId campusZoneId;
    private final Clock clock;

    public ResourceSearchService(
            NamedParameterJdbcTemplate jdbc,
            ResourceRepository resourceRepository,
            ZoneId campusZoneId,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.resourceRepository = resourceRepository;
        this.campusZoneId = campusZoneId;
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

        List<String> normalizedAmenities = (amenities == null) ? List.of() : amenities.stream()
                .filter(a -> a != null && !a.isBlank())
                .map(AmenityVocabulary::normalize)
                .distinct()
                .toList();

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
                         WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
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

        String selectSql = """
                SELECT r.id, r.parent_id, p.code AS parent_code, r.code, r.name,
                       r.resource_type, r.capacity, r.amenities, r.active
                FROM resources r
                LEFT JOIN resources p ON p.id = r.parent_id
                """ + where + " ORDER BY r.code ASC LIMIT :limit OFFSET :offset";

        List<ResourceDtos.ResourceResponse> items = jdbc.query(selectSql, params, this::mapResourceRow);
        return new ResourceDtos.PagedResponse<>(items, safePage, safeSize, totalElements, totalPages);
    }

    @Transactional(readOnly = true)
    public List<ResourceDtos.ResourceResponse> keywordFallbackSearch(AuthenticatedUser caller, String query, int limit) {
        Set<ResourceType> allowedTypes = RolePermissions.bookableTypesFor(caller.role());
        List<String> tokens = Arrays.stream(query.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+"))
                .filter(t -> t.length() >= 2)
                .distinct()
                .limit(8)
                .toList();

        MapSqlParameterSource params = new MapSqlParameterSource();
        params.addValue("allowedTypes", allowedTypes.stream().map(Enum::name).toList());
        params.addValue("limit", Math.min(Math.max(1, limit), 50));

        StringBuilder sql = new StringBuilder("""
                SELECT r.id, r.parent_id, p.code AS parent_code, r.code, r.name,
                       r.resource_type, r.capacity, r.amenities, r.active
                FROM resources r
                LEFT JOIN resources p ON p.id = r.parent_id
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

    @Transactional(readOnly = true)
    public ResourceDtos.ResourceScheduleResponse getSchedule(AuthenticatedUser caller, Long resourceId, LocalDate date) {
        Resource resource = resourceRepository.findByIdWithParent(resourceId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Resource not found"));

        Instant dayStart = date.atStartOfDay(campusZoneId).toInstant();
        Instant dayEnd = date.plusDays(1).atStartOfDay(campusZoneId).toInstant();
        Instant now = clock.instant();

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
                       b.user_id,
                       u.full_name,
                       u.email,
                       u.role AS owner_role
                FROM bookings b
                JOIN resources r ON r.id = b.resource_id
                JOIN users u ON u.id = b.user_id
                WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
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
            String ownerRole = rs.getString("owner_role");
            String status = rs.getString("status");
            boolean canSeeIdentity = caller.isAdmin()
                    || caller.role() == Role.SECURITY
                    || caller.id().equals(ownerId)
                    || (caller.role() == Role.FACULTY && ("CLUB_LEAD".equals(ownerRole) || "PENDING_APPROVAL".equals(status)));

            return new ResourceDtos.ScheduleBlock(
                    rs.getLong("booking_id"),
                    rs.getLong("resource_id"),
                    rs.getString("resource_code"),
                    rs.getTimestamp("start_time").toInstant(),
                    rs.getTimestamp("end_time").toInstant(),
                    status,
                    canSeeIdentity || "ACADEMIC_BLOCK".equals(status) ? rs.getString("purpose") : null,
                    canSeeIdentity ? rs.getString("full_name") : null,
                    canSeeIdentity ? rs.getString("email") : null
            );
        });

        List<ResourceDtos.OpenInterval> openIntervals = computeOpenIntervals(dayStart, dayEnd, blocks);

        return new ResourceDtos.ResourceScheduleResponse(
                resource.getId(),
                resource.getCode(),
                resource.getName(),
                resource.getResourceType(),
                date.toString(),
                campusZoneId.getId(),
                dayStart,
                dayEnd,
                blocks,
                openIntervals
        );
    }

    private List<ResourceDtos.OpenInterval> computeOpenIntervals(
            Instant dayStart,
            Instant dayEnd,
            List<ResourceDtos.ScheduleBlock> blocks
    ) {
        if (blocks.isEmpty()) {
            return List.of(new ResourceDtos.OpenInterval(dayStart, dayEnd));
        }
        List<ResourceDtos.OpenInterval> busy = blocks.stream()
                .map(b -> new ResourceDtos.OpenInterval(
                        b.startTime().isBefore(dayStart) ? dayStart : b.startTime(),
                        b.endTime().isAfter(dayEnd) ? dayEnd : b.endTime()
                ))
                .sorted(Comparator.comparing(ResourceDtos.OpenInterval::startTime))
                .toList();

        List<ResourceDtos.OpenInterval> open = new ArrayList<>();
        Instant cursor = dayStart;
        for (ResourceDtos.OpenInterval interval : busy) {
            if (interval.startTime().isAfter(cursor)) {
                open.add(new ResourceDtos.OpenInterval(cursor, interval.startTime()));
            }
            if (interval.endTime().isAfter(cursor)) {
                cursor = interval.endTime();
            }
        }
        if (cursor.isBefore(dayEnd)) {
            open.add(new ResourceDtos.OpenInterval(cursor, dayEnd));
        }
        return open;
    }

    private ResourceDtos.ResourceResponse mapResourceRow(ResultSet rs, int rowNum) throws SQLException {
        Long parentId = rs.getObject("parent_id", Long.class);
        Array amenitiesArr = rs.getArray("amenities");
        List<String> amenities = amenitiesArr == null
                ? List.of()
                : Arrays.asList((String[]) amenitiesArr.getArray());
        return new ResourceDtos.ResourceResponse(
                rs.getLong("id"),
                parentId,
                rs.getString("parent_code"),
                rs.getString("code"),
                rs.getString("name"),
                ResourceType.valueOf(rs.getString("resource_type")),
                rs.getInt("capacity"),
                amenities,
                rs.getBoolean("active")
        );
    }

    private String toPgTextArrayLiteral(List<String> values) {
        return "{" + values.stream()
                .map(v -> "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .collect(Collectors.joining(",")) + "}";
    }
}
