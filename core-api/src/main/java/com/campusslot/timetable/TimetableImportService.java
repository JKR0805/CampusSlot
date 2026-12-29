package com.campusslot.timetable;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.User;
import com.campusslot.auth.UserRepository;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingService;
import com.campusslot.booking.BookingStatus;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import com.campusslot.resource.Resource;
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
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class TimetableImportService {

    private final TimetableXmlParser xmlParser;
    private final ResourceRepository resourceRepository;
    private final BookingRepository bookingRepository;
    private final BookingService bookingService;
    private final UserRepository userRepository;
    private final AuditService auditService;
    private final NamedParameterJdbcTemplate jdbc;
    private final CampusSlotProperties properties;
    private final Clock clock;

    public TimetableImportService(
            TimetableXmlParser xmlParser,
            ResourceRepository resourceRepository,
            BookingRepository bookingRepository,
            BookingService bookingService,
            UserRepository userRepository,
            AuditService auditService,
            NamedParameterJdbcTemplate jdbc,
            CampusSlotProperties properties,
            Clock clock
    ) {
        this.xmlParser = xmlParser;
        this.resourceRepository = resourceRepository;
        this.bookingRepository = bookingRepository;
        this.bookingService = bookingService;
        this.userRepository = userRepository;
        this.auditService = auditService;
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    public record TimetableImportResponse(
            UUID importBatchId,
            String semesterStart,
            String semesterEnd,
            String timezone,
            int slotCount,
            int generatedBlocksCount
    ) {}

    public record TimetableCancelResponse(UUID importBatchId, int cancelledCount) {}

    private record ExpandedBlock(Resource room, Instant startTime, Instant endTime, String course, String organizerLabel) {}

    @Transactional
    public TimetableImportResponse importTimetable(AuthenticatedUser admin, byte[] xmlBytes) {
        TimetableXmlParser.ParsedTimetable parsed = xmlParser.parse(xmlBytes);

        if (parsed.semesterEnd().isBefore(parsed.semesterStart())) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TIMETABLE_XML, "semesterEnd must be on or after semesterStart");
        }
        long spanDays = ChronoUnit.DAYS.between(parsed.semesterStart(), parsed.semesterEnd()) + 1;
        if (spanDays > properties.timetable().maxSemesterDays()) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.INVALID_TIMETABLE_XML,
                    "Semester range exceeds maximum of " + properties.timetable().maxSemesterDays() + " days"
            );
        }

        // Resolve all referenced rooms
        Set<String> roomCodes = parsed.slots().stream()
                .map(s -> s.roomCode().toUpperCase(Locale.ROOT))
                .collect(Collectors.toSet());
        Map<String, Resource> roomByCode = resourceRepository.findAllByCodeIn(roomCodes).stream()
                .collect(Collectors.toMap(r -> r.getCode().toUpperCase(Locale.ROOT), r -> r));

        for (String code : roomCodes) {
            Resource r = roomByCode.get(code);
            if (r == null) {
                throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Unknown room code in timetable: " + code);
            }
            if (!r.isActive()) {
                throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.RESOURCE_INACTIVE, "Room is not active: " + code);
            }
            if (r.getResourceType() == ResourceType.LAB_SEAT) {
                throw new ApiErrorException(
                        HttpStatus.BAD_REQUEST,
                        ErrorCode.VALIDATION_ERROR,
                        "Timetable slots cannot target individual LAB_SEAT resources: " + code
                );
            }
        }

        // Global Lock Order: lock all referenced rooms sorted by ID ascending
        List<Long> sortedRoomIds = roomByCode.values().stream()
                .map(Resource::getId)
                .distinct()
                .sorted()
                .toList();
        resourceRepository.findAllByIdInOrderByIdAscForUpdate(sortedRoomIds);

        // Expand weekly slots into concrete Instant intervals
        List<ExpandedBlock> expanded = expandSlots(parsed, roomByCode);
        if (expanded.isEmpty()) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.INVALID_TIMETABLE_XML, "Timetable produced zero dated blocks");
        }

        // Detect intra-XML self-overlaps per room
        List<Map<String, Object>> conflicts = new ArrayList<>();
        Map<Long, List<ExpandedBlock>> byRoom = expanded.stream().collect(Collectors.groupingBy(b -> b.room().getId()));
        for (List<ExpandedBlock> roomBlocks : byRoom.values()) {
            roomBlocks.sort(Comparator.comparing(ExpandedBlock::startTime));
            for (int i = 1; i < roomBlocks.size(); i++) {
                ExpandedBlock prev = roomBlocks.get(i - 1);
                ExpandedBlock curr = roomBlocks.get(i);
                if (curr.startTime().isBefore(prev.endTime())) {
                    conflicts.add(Map.of(
                            "source", "TIMETABLE_SELF_OVERLAP",
                            "roomCode", curr.room().getCode(),
                            "course", curr.course(),
                            "startTime", curr.startTime().toString(),
                            "endTime", curr.endTime().toString()
                    ));
                }
            }
        }

        Instant now = clock.instant();
        // Step A: expire stale holds across locked rooms and any child seats of labs
        Instant minStart = expanded.stream().map(ExpandedBlock::startTime).min(Instant::compareTo).orElseThrow();
        Instant maxEnd = expanded.stream().map(ExpandedBlock::endTime).max(Instant::compareTo).orElseThrow();
        List<Long> scopeIds = new ArrayList<>(sortedRoomIds);
        for (Resource r : roomByCode.values()) {
            if (r.getResourceType() == ResourceType.LAB) {
                scopeIds.addAll(resourceRepository.findChildIdsByParentId(r.getId()));
            }
        }
        bookingService.expireStaleHoldsInScope(scopeIds, minStart, maxEnd, now);

        // Check existing DB overlaps for every expanded block (including child seats of LABs)
        for (ExpandedBlock block : expanded) {
            List<Map<String, Object>> dbHits = jdbc.query("""
                    SELECT b.id, r.code, b.start_time, b.end_time, b.status
                    FROM bookings b
                    JOIN resources r ON r.id = b.resource_id
                    WHERE b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
                      AND tstzrange(b.start_time, b.end_time, '[)') && tstzrange(:start, :end, '[)')
                      AND (b.resource_id = :roomId OR (:isLab = true AND r.parent_id = :roomId))
                    """, new MapSqlParameterSource()
                    .addValue("roomId", block.room().getId())
                    .addValue("isLab", block.room().getResourceType() == ResourceType.LAB)
                    .addValue("start", Timestamp.from(block.startTime()))
                    .addValue("end", Timestamp.from(block.endTime())),
                    (rs, rowNum) -> Map.of(
                            "source", "EXISTING_BOOKING",
                            "roomCode", block.room().getCode(),
                            "conflictingResourceCode", rs.getString("code"),
                            "conflictingBookingId", rs.getLong("id"),
                            "status", rs.getString("status"),
                            "startTime", rs.getTimestamp("start_time").toInstant().toString(),
                            "endTime", rs.getTimestamp("end_time").toInstant().toString()
                    ));
            conflicts.addAll(dbHits);
        }

        if (!conflicts.isEmpty()) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.BOOKING_CONFLICT,
                    "Timetable import conflicts with " + conflicts.size() + " overlapping slot(s); entire import rolled back",
                    Map.of("conflicts", conflicts)
            );
        }

        UUID importBatchId = UUID.randomUUID();
        User adminRef = userRepository.getReferenceById(admin.id());
        List<Booking> toInsert = new ArrayList<>(expanded.size());
        for (ExpandedBlock b : expanded) {
            Booking blk = new Booking(
                    b.room(),
                    adminRef,
                    b.startTime(),
                    b.endTime(),
                    BookingStatus.ACADEMIC_BLOCK,
                    null,
                    b.course(),
                    importBatchId,
                    now
            );
            blk.setOrganizerLabel(b.organizerLabel());
            toInsert.add(blk);
        }
        bookingRepository.saveAll(toInsert);
        bookingRepository.flush();

        auditService.record(
                null,
                admin.id(),
                admin.role().name(),
                "TIMETABLE_IMPORTED",
                null,
                BookingStatus.ACADEMIC_BLOCK.name(),
                null,
                new HashMap<>(Map.of(
                        "importBatchId", importBatchId.toString(),
                        "slotCount", parsed.slots().size(),
                        "generatedBlocksCount", toInsert.size(),
                        "semesterStart", parsed.semesterStart().toString(),
                        "semesterEnd", parsed.semesterEnd().toString(),
                        "timezone", parsed.timezone().getId()
                ))
        );

        return new TimetableImportResponse(
                importBatchId,
                parsed.semesterStart().toString(),
                parsed.semesterEnd().toString(),
                parsed.timezone().getId(),
                parsed.slots().size(),
                toInsert.size()
        );
    }

    @Transactional
    public TimetableCancelResponse cancelBatch(AuthenticatedUser admin, UUID importBatchId) {
        Integer totalForBatch = jdbc.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE import_batch_id = :batchId",
                new MapSqlParameterSource("batchId", importBatchId),
                Integer.class
        );
        if (totalForBatch == null || totalForBatch == 0) {
            throw new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Timetable import batch not found");
        }

        Instant now = clock.instant();
        int cancelled = jdbc.update("""
                UPDATE bookings
                SET status = 'CANCELLED',
                    version = version + 1,
                    updated_at = :now
                WHERE import_batch_id = :batchId
                  AND status = 'ACADEMIC_BLOCK'
                  AND end_time > :now
                """, new MapSqlParameterSource()
                .addValue("batchId", importBatchId)
                .addValue("now", Timestamp.from(now)));

        auditService.record(
                null,
                admin.id(),
                admin.role().name(),
                "ACADEMIC_BLOCK_CANCELLED",
                BookingStatus.ACADEMIC_BLOCK.name(),
                BookingStatus.CANCELLED.name(),
                "Batch timetable cancellation",
                Map.of("importBatchId", importBatchId.toString(), "cancelledCount", cancelled)
        );
        return new TimetableCancelResponse(importBatchId, cancelled);
    }

    private List<ExpandedBlock> expandSlots(TimetableXmlParser.ParsedTimetable parsed, Map<String, Resource> roomByCode) {
        List<ExpandedBlock> blocks = new ArrayList<>();
        for (LocalDate d = parsed.semesterStart(); !d.isAfter(parsed.semesterEnd()); d = d.plusDays(1)) {
            if (parsed.exclusions().contains(d)) {
                continue;
            }
            for (TimetableXmlParser.SlotDef slot : parsed.slots()) {
                if (d.getDayOfWeek() == slot.day()) {
                    Instant start = d.atTime(slot.start()).atZone(parsed.timezone()).toInstant();
                    Instant end = d.atTime(slot.end()).atZone(parsed.timezone()).toInstant();
                    if (!start.isBefore(end)) {
                        throw new ApiErrorException(
                                HttpStatus.BAD_REQUEST,
                                ErrorCode.INVALID_TIMETABLE_XML,
                                "DST transition produced invalid interval for " + slot.roomCode() + " on " + d
                        );
                    }
                    String label = slot.faculty() != null
                            ? slot.faculty() + " (" + slot.course() + ")"
                            : "Class: " + slot.course();
                    blocks.add(new ExpandedBlock(roomByCode.get(slot.roomCode().toUpperCase(Locale.ROOT)), start, end, slot.course(), label));
                }
            }
        }
        return blocks;
    }
}
