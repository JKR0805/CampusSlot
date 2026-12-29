package com.campusslot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TimetableImportIntegrationTest extends AbstractIntegrationTest {

    @Test
    void validTimetableImportExpandsWeeklySlotsSkipsExclusionsAndCanBeCancelledByBatch() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String securityToken = loginAndGetAccessToken("security@vnrvjiet.in", "Campus@123");
        String tag = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String roomCode = "TT-ROOM-" + tag;

        MvcResult roomRes = mockMvc.perform(post("/api/v1/admin/resources")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", roomCode,
                                "name", "Timetable Room " + tag,
                                "resourceType", "CLASSROOM",
                                "capacity", 50,
                                "amenities", List.of("projector")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        Long roomId = objectMapper.readTree(roomRes.getResponse().getContentAsString()).get("id").asLong();

        // Pick a Monday 3 weeks ahead, spanning 3 Mondays (21 days), excluding the 2nd Monday
        LocalDate firstMonday = LocalDate.ofInstant(testClock.instant(), CAMPUS_ZONE).plusWeeks(3).with(DayOfWeek.MONDAY);
        LocalDate excludedMonday = firstMonday.plusWeeks(1);
        LocalDate endSunday = firstMonday.plusDays(20);

        String xml = """
                <timetable semesterStart="%s" semesterEnd="%s" timezone="Asia/Kolkata">
                  <slot room="%s" day="MON" start="09:00" end="11:00" course="CS301-%s" faculty="Dr. Rao" />
                  <exclusion date="%s" reason="Holiday" />
                </timetable>
                """.formatted(firstMonday, endSunday, roomCode, tag, excludedMonday);

        MvcResult importRes = mockMvc.perform(post("/api/v1/admin/timetables/import")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xml))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.slotCount").value(1))
                .andExpect(jsonPath("$.generatedBlocksCount").value(2))
                .andReturn();

        String batchId = objectMapper.readTree(importRes.getResponse().getContentAsString()).get("importBatchId").asText();

        // Security desk sees academic block with faculty/course organizer label (not "Campus Admin")
        ZonedDateTime checkAt = firstMonday.atTime(9, 30).atZone(ZoneId.of("Asia/Kolkata"));
        mockMvc.perform(get("/api/v1/security/rooms/" + roomId + "/occupancy")
                        .header("Authorization", "Bearer " + securityToken)
                        .param("at", checkAt.toInstant().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentlyOccupied").value(true))
                .andExpect(jsonPath("$.currentBookings[0].status").value("ACADEMIC_BLOCK"))
                .andExpect(jsonPath("$.currentBookings[0].holderName").value("Dr. Rao (CS301-" + tag + ")"))
                .andExpect(jsonPath("$.currentBookings[0].purpose").value("CS301-" + tag));

        // Excluded Monday is NOT occupied
        ZonedDateTime excludedCheck = excludedMonday.atTime(9, 30).atZone(ZoneId.of("Asia/Kolkata"));
        mockMvc.perform(get("/api/v1/security/rooms/" + roomId + "/occupancy")
                        .header("Authorization", "Bearer " + securityToken)
                        .param("at", excludedCheck.toInstant().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentlyOccupied").value(false));

        // Re-importing the exact same XML rolls back completely with 409 conflict list
        mockMvc.perform(post("/api/v1/admin/timetables/import")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xml))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_CONFLICT"))
                .andExpect(jsonPath("$.conflicts.length()").value(2));

        // Cancel entire batch (status -> CANCELLED, never deleted)
        mockMvc.perform(delete("/api/v1/admin/timetables/" + batchId)
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cancelledCount").value(2));

        Integer remainingRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE import_batch_id = ?::uuid AND status = 'CANCELLED'",
                Integer.class, batchId);
        assertThat(remainingRows).isEqualTo(2);
    }

    @Test
    void xxePayloadAndInvalidXsdAreRejected() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");

        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE timetable [
                  <!ENTITY xxe SYSTEM "file:///etc/passwd">
                ]>
                <timetable semesterStart="2027-02-01" semesterEnd="2027-02-07" timezone="Asia/Kolkata">
                  <slot room="CLASS-101" day="MON" start="09:00" end="10:00" course="&xxe;" />
                </timetable>
                """;

        mockMvc.perform(post("/api/v1/admin/timetables/import")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xxeXml))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TIMETABLE_XML"));

        String badDayXml = """
                <timetable semesterStart="2027-02-01" semesterEnd="2027-02-07" timezone="Asia/Kolkata">
                  <slot room="CLASS-101" day="FUNDAY" start="09:00" end="10:00" course="CS999" />
                </timetable>
                """;

        mockMvc.perform(post("/api/v1/admin/timetables/import")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(badDayXml))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TIMETABLE_XML"));
    }

    @Test
    void conflictingSlotRollsBackEntireImportAtomically() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");
        String tag = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String roomCode = "TT-RB-" + tag;

        MvcResult roomRes = mockMvc.perform(post("/api/v1/admin/resources")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", roomCode,
                                "name", "Rollback Room " + tag,
                                "resourceType", "CLASSROOM",
                                "capacity", 40,
                                "amenities", List.of("whiteboard")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        Long roomId = objectMapper.readTree(roomRes.getResponse().getContentAsString()).get("id").asLong();

        // Book the 2nd Monday slot as faculty
        LocalDate firstMonday = LocalDate.ofInstant(testClock.instant(), CAMPUS_ZONE).plusWeeks(4).with(DayOfWeek.MONDAY);
        LocalDate secondMonday = firstMonday.plusWeeks(1);
        ZonedDateTime bStart = secondMonday.atTime(9, 0).atZone(ZoneId.of("Asia/Kolkata"));
        ZonedDateTime bEnd = secondMonday.atTime(10, 0).atZone(ZoneId.of("Asia/Kolkata"));

        MvcResult holdRes = mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "tt-conflict-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", roomId,
                                "startTime", bStart.toInstant().toString(),
                                "endTime", bEnd.toInstant().toString(),
                                "purpose", "Faculty lecture"
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        Long bId = objectMapper.readTree(holdRes.getResponse().getContentAsString()).get("id").asLong();
        mockMvc.perform(post("/api/v1/bookings/" + bId + "/confirm")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isOk());

        String xml = """
                <timetable semesterStart="%s" semesterEnd="%s" timezone="Asia/Kolkata">
                  <slot room="%s" day="MON" start="09:00" end="11:00" course="CS401" />
                </timetable>
                """.formatted(firstMonday, firstMonday.plusDays(13), roomCode);

        mockMvc.perform(post("/api/v1/admin/timetables/import")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xml))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_CONFLICT"));

        // Verify ZERO academic blocks were committed (full rollback)
        Integer academicCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE resource_id = ? AND status = 'ACADEMIC_BLOCK'",
                Integer.class, roomId);
        assertThat(academicCount).isZero();
    }
}
