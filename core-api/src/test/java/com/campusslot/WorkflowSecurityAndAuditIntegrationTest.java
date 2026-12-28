package com.campusslot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkflowSecurityAndAuditIntegrationTest extends AbstractIntegrationTest {

    @Test
    void auditEventsAreImmutableForCampusApp() {
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE audit_events SET reason = 'tampered'"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM audit_events"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));

        assertThatThrownBy(() -> jdbcTemplate.execute("TRUNCATE TABLE audit_events"))
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> assertThat(extractSqlState(ex)).isEqualTo("42501"));
    }

    @Test
    void clubLeadApprovalAndRejectionFlow() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String clubToken = loginAndGetAccessToken("clublead@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");

        String tag = shortId();
        Long hallId = createResource(adminToken, Map.of(
                "code", "HALL-" + tag,
                "name", "Seminar Hall " + tag,
                "resourceType", "SEMINAR_HALL",
                "capacity", 100,
                "amenities", List.of("projector")
        ));

        Instant start = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MINUTES);
        Instant end = start.plus(2, ChronoUnit.HOURS);

        // Club lead must provide purpose
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + clubToken)
                        .header("Idempotency-Key", "club-nopurpose-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", hallId,
                                "startTime", start.toString(),
                                "endTime", end.toString()
                        ))))
                .andExpect(status().isBadRequest());

        // Hold + confirm -> PENDING_APPROVAL (no QR pass yet)
        Long bookingId = holdAndConfirm(clubToken, hallId, start, end, "Robotics Meetup", "club-ok-" + tag);
        mockMvc.perform(get("/api/v1/bookings/" + bookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + clubToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QR_PASS_UNAVAILABLE"));

        // Club lead cannot self-approve
        mockMvc.perform(post("/api/v1/approvals/" + bookingId + "/approve")
                        .header("Authorization", "Bearer " + clubToken))
                .andExpect(status().isForbidden());

        // Faculty sees it in pending queue and approves -> CONFIRMED (QR pass now available!)
        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.bookingId == " + bookingId + ")]").exists());

        mockMvc.perform(post("/api/v1/approvals/" + bookingId + "/approve")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.qrPassAvailable").value(true));

        // Second request rejected with mandatory reason
        Long bookingId2 = holdAndConfirm(clubToken, hallId, start.plus(4, ChronoUnit.HOURS), end.plus(4, ChronoUnit.HOURS), "Hack Night", "club-rej-" + tag);
        mockMvc.perform(post("/api/v1/approvals/" + bookingId2 + "/reject")
                        .header("Authorization", "Bearer " + facultyToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", ""))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/approvals/" + bookingId2 + "/reject")
                        .header("Authorization", "Bearer " + facultyToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "Exam week blackout"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
    }

    @Test
    void securityRoleOccupancyAndQrVerificationLifecycleIncludingPreemption() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");
        String securityToken = loginAndGetAccessToken("security@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String studentToken = registerAndLoginStudent("qrstudent." + tag + "@vnrvjiet.in", "QR Student");
        String otherStudentToken = registerAndLoginStudent("other." + tag + "@vnrvjiet.in", "Other Student");

        Long labId = createResource(adminToken, Map.of(
                "code", "SECLAB-" + tag,
                "name", "Security Test Lab " + tag,
                "resourceType", "LAB",
                "capacity", 20,
                "amenities", List.of("computers")
        ));
        Long seatId = createResource(adminToken, Map.of(
                "parentId", labId,
                "code", "SL-" + tag + "-S01",
                "name", "Seat 01",
                "resourceType", "LAB_SEAT",
                "capacity", 1,
                "amenities", List.of("computers")
        ));
        Long studyRoomId = createResource(adminToken, Map.of(
                "code", "SR-" + tag,
                "name", "Other Room " + tag,
                "resourceType", "STUDY_ROOM",
                "capacity", 4,
                "amenities", List.of("whiteboard")
        ));

        // Security role cannot book rooms or seats
        Instant soonStart = Instant.now().plus(5, ChronoUnit.MINUTES);
        Instant soonEnd = soonStart.plus(1, ChronoUnit.HOURS);
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + securityToken)
                        .header("Idempotency-Key", "sec-denied-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", seatId,
                                "startTime", soonStart.toString(),
                                "endTime", soonEnd.toString()
                        ))))
                .andExpect(status().isForbidden());

        // Student reserves a seat starting in 5 min (inside 15-min check-in grace window!)
        Long seatBookingId = holdAndConfirm(studentToken, seatId, soonStart, soonEnd, "Lab practice", "qr-hold-" + tag);

        // Regression check: GET /api/v1/bookings/me with omitted optional params (status/from/to null)
        mockMvc.perform(get("/api/v1/bookings/me")
                        .header("Authorization", "Bearer " + studentToken)
                        .param("size", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == " + seatBookingId + ")]").exists());

        // Also works with explicit status/from/to filters
        mockMvc.perform(get("/api/v1/bookings/me")
                        .header("Authorization", "Bearer " + studentToken)
                        .param("status", "CONFIRMED")
                        .param("from", soonStart.minus(1, ChronoUnit.HOURS).toString())
                        .param("to", soonEnd.plus(1, ChronoUnit.HOURS).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == " + seatBookingId + ")]").exists());

        // Other student cannot read QR pass
        mockMvc.perform(get("/api/v1/bookings/" + seatBookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + otherStudentToken))
                .andExpect(status().isForbidden());

        // Owner fetches QR pass
        MvcResult qrRes = mockMvc.perform(get("/api/v1/bookings/" + seatBookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qrToken").isNotEmpty())
                .andExpect(jsonPath("$.manualCode").isNotEmpty())
                .andExpect(jsonPath("$.qrSvg").isNotEmpty())
                .andReturn();
        JsonNode qrJson = objectMapper.readTree(qrRes.getResponse().getContentAsString());
        String qrToken = qrJson.get("qrToken").asText();
        String manualCode = qrJson.get("manualCode").asText();
        assertThat(qrJson.get("qrSvg").asText()).startsWith("<svg ");

        // Security checks who has the lab at soonStart + 10 min
        mockMvc.perform(get("/api/v1/security/rooms/" + labId + "/occupancy")
                        .header("Authorization", "Bearer " + securityToken)
                        .param("at", soonStart.plus(10, ChronoUnit.MINUTES).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentlyOccupied").value(true))
                .andExpect(jsonPath("$.currentBookings[0].holderName").value("QR Student"))
                .andExpect(jsonPath("$.currentBookings[0].resourceCode").value("SL-" + tag + "-S01"));

        // Non-security student cannot access /api/v1/security/**
        mockMvc.perform(get("/api/v1/security/occupancy/active")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isForbidden());

        // Tampered QR token fails verification
        String tamperedToken = qrToken.substring(0, qrToken.length() - 2) + (qrToken.endsWith("00") ? "ff" : "00");
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "qrToken", tamperedToken,
                                "recordCheckIn", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("INVALID_SIGNATURE"));

        // Wrong resource check fails
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "qrToken", qrToken,
                                "expectedResourceId", studyRoomId,
                                "recordCheckIn", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("WRONG_RESOURCE"));

        // Valid QR scan at parent LAB entrance checks student in!
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "qrToken", qrToken,
                                "expectedResourceId", labId,
                                "recordCheckIn", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.verdict").value("VALID_CHECKED_IN"))
                .andExpect(jsonPath("$.checkInRecorded").value(true))
                .andExpect(jsonPath("$.booking.checkedInAt").isNotEmpty());

        // Re-verify via manual code reports ALREADY_CHECKED_IN
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "bookingId", seatBookingId,
                                "manualCode", manualCode,
                                "recordCheckIn", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.verdict").value("ALREADY_CHECKED_IN"))
                .andExpect(jsonPath("$.checkInRecorded").value(false));

        // Faculty preempt-and-book fails when expectedPreemptedBookingIds is stale
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "preempt-stale-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", labId,
                                "startTime", soonStart.toString(),
                                "endTime", soonEnd.toString(),
                                "purpose", "Emergency Quiz",
                                "preemptionReason", "Need whole lab",
                                "expectedPreemptedBookingIds", List.of()
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PREEMPTION_SET_CHANGED"))
                .andExpect(jsonPath("$.currentPreemptableBookingIds[0]").value(seatBookingId));

        // Faculty preempt-and-book succeeds with matching expectedPreemptedBookingIds
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "preempt-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", labId,
                                "startTime", soonStart.toString(),
                                "endTime", soonEnd.toString(),
                                "purpose", "Emergency Quiz",
                                "preemptionReason", "Need whole lab for quiz",
                                "expectedPreemptedBookingIds", List.of(seatBookingId)
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.preemptedBookingIds[0]").value(seatBookingId))
                .andExpect(jsonPath("$.booking.status").value("CONFIRMED"));

        // Re-scanning the preempted student's QR pass now explicitly says BOOKING_PREEMPTED!
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "qrToken", qrToken,
                                "recordCheckIn", false
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("BOOKING_PREEMPTED"));

        // Keyset pagination works on admin audit log
        MvcResult page1 = mockMvc.perform(get("/api/v1/admin/audit-events")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(3))
                .andExpect(jsonPath("$.nextBeforeId").isNotEmpty())
                .andReturn();
        Long nextBeforeId = objectMapper.readTree(page1.getResponse().getContentAsString()).get("nextBeforeId").asLong();
        mockMvc.perform(get("/api/v1/admin/audit-events")
                        .header("Authorization", "Bearer " + adminToken)
                        .param("beforeId", String.valueOf(nextBeforeId))
                        .param("limit", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(org.hamcrest.Matchers.lessThan(nextBeforeId.intValue())));
    }

    private Long createResource(String adminToken, Map<String, Object> body) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/admin/resources")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private Long holdAndConfirm(String token, Long resourceId, Instant start, Instant end, String purpose, String key) throws Exception {
        MvcResult holdRes = mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", resourceId,
                                "startTime", start.toString(),
                                "endTime", end.toString(),
                                "purpose", purpose
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        Long id = objectMapper.readTree(holdRes.getResponse().getContentAsString()).get("id").asLong();
        mockMvc.perform(post("/api/v1/bookings/" + id + "/confirm")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        return id;
    }

    private String shortId() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }

    private String extractSqlState(Throwable ex) {
        Throwable curr = ex;
        while (curr != null) {
            if (curr instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
            curr = curr.getCause();
        }
        return null;
    }
}
