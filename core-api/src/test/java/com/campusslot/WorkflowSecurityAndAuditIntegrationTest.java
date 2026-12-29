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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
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
    void operatingHoursNineToSixAreEnforcedStrictly() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        Long roomId = createResource(adminToken, Map.of(
                "code", "HRS-" + tag,
                "name", "Hours Room " + tag,
                "resourceType", "CLASSROOM",
                "capacity", 40,
                "amenities", List.of("projector")
        ));

        // 08:00 - 10:00 -> rejected (before 09:00)
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "hrs-early-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", roomId,
                                "startTime", campusTime(2, 8, 0).toString(),
                                "endTime", campusTime(2, 10, 0).toString(),
                                "purpose", "Too early"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("OUTSIDE_OPERATING_HOURS"));

        // 17:00 - 19:00 -> rejected (after 18:00)
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "hrs-late-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", roomId,
                                "startTime", campusTime(2, 17, 0).toString(),
                                "endTime", campusTime(2, 19, 0).toString(),
                                "purpose", "Too late"
                        ))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("OUTSIDE_OPERATING_HOURS"));

        // Full day 09:00 - 18:00 -> allowed!
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "hrs-fullday-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", roomId,
                                "startTime", campusTime(5, 9, 0).toString(),
                                "endTime", campusTime(5, 18, 0).toString(),
                                "purpose", "Full-day workshop"
                        ))))
                .andExpect(status().isCreated());
    }

    @Test
    void clubRepAndFacultyBothRequireAdminApprovalAndFacultyCannotApprove() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String clubToken = loginAndGetAccessToken("roboticsclub@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");

        String tag = shortId();
        Long hallId = createResource(adminToken, Map.of(
                "code", "HALL-" + tag,
                "name", "Seminar Hall " + tag,
                "resourceType", "SEMINAR_HALL",
                "capacity", 100,
                "amenities", List.of("projector")
        ));

        Instant start = campusTime(6, 10, 0);
        Instant end = campusTime(6, 12, 0);

        // Club rep must provide purpose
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

        // Club rep hold + confirm -> PENDING_APPROVAL (no QR pass yet)
        Long clubBookingId = holdAndConfirm(clubToken, hallId, start, end, "Robotics Meetup", "club-ok-" + tag);
        mockMvc.perform(get("/api/v1/bookings/" + clubBookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + clubToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QR_PASS_UNAVAILABLE"));

        // Faculty ALSO goes to PENDING_APPROVAL and CANNOT approve/reject
        Long facultyBookingId = holdAndConfirm(
                facultyToken, hallId, campusTime(6, 13, 0), campusTime(6, 15, 0), "Guest Lecture", "fac-ok-" + tag);
        mockMvc.perform(get("/api/v1/bookings/" + facultyBookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QR_PASS_UNAVAILABLE"));

        // Faculty gets 403 on approvals queue and approve endpoint
        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/approvals/" + clubBookingId + "/approve")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isForbidden());

        // Admin sees both in pending queue and approves club booking -> CONFIRMED with QR pass
        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.bookingId == " + clubBookingId + ")]").exists())
                .andExpect(jsonPath("$[?(@.bookingId == " + facultyBookingId + ")]").exists());

        mockMvc.perform(post("/api/v1/approvals/" + clubBookingId + "/approve")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.qrPassAvailable").value(true));

        // Admin rejects faculty booking with mandatory reason
        mockMvc.perform(post("/api/v1/approvals/" + facultyBookingId + "/reject")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", ""))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/approvals/" + facultyBookingId + "/reject")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "Exam week blackout"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));
    }

    @Test
    void studentSeatNeedsLabInchargeApprovalAndSecurityCheckInCheckOutDoorLockLifecycle() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String cseIcToken = loginAndGetAccessToken("cselabincharge@vnrvjiet.in", "Campus@123");
        String eceIcToken = loginAndGetAccessToken("ecelabincharge@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");
        String securityToken = loginAndGetAccessToken("security@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String studentToken = registerAndLoginStudent("qrstudent." + tag + "@vnrvjiet.in", "QR Student");
        String otherStudentToken = registerAndLoginStudent("other." + tag + "@vnrvjiet.in", "Other Student");

        Long cseIcId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email = 'cselabincharge@vnrvjiet.in'", Long.class);

        Long labId = createResource(adminToken, Map.of(
                "code", "SECLAB-" + tag,
                "name", "Security Test Lab " + tag,
                "resourceType", "LAB",
                "capacity", 20,
                "amenities", List.of("computers"),
                "inchargeUserId", cseIcId
        ));
        Long seatId = createResource(adminToken, Map.of(
                "parentId", labId,
                "code", "SL-" + tag + "-S01",
                "name", "Seat 01",
                "resourceType", "LAB_SEAT",
                "capacity", 1,
                "amenities", List.of("computers")
        ));
        Long otherClassroomId = createResource(adminToken, Map.of(
                "code", "CLS-" + tag,
                "name", "Other Classroom " + tag,
                "resourceType", "CLASSROOM",
                "capacity", 30,
                "amenities", List.of("whiteboard")
        ));

        // Security role cannot book rooms or seats
        Instant soonStart = testClock.instant().plus(5, ChronoUnit.MINUTES);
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

        // Student reserves a seat -> PENDING_APPROVAL (no QR pass until Lab In-Charge approves!)
        Long seatBookingId = holdAndConfirm(studentToken, seatId, soonStart, soonEnd, "Lab practice", "qr-hold-" + tag);
        mockMvc.perform(get("/api/v1/bookings/" + seatBookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("QR_PASS_UNAVAILABLE"));

        // Wrong lab's in-charge (ECE) cannot see or approve CSE lab's seat request -> 403 FORBIDDEN_APPROVER
        mockMvc.perform(post("/api/v1/approvals/" + seatBookingId + "/approve")
                        .header("Authorization", "Bearer " + eceIcToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_APPROVER"));

        // Assigned CSE Lab In-Charge sees it in queue and approves -> CONFIRMED with QR pass
        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.bookingId == " + seatBookingId + ")]").exists());

        mockMvc.perform(post("/api/v1/approvals/" + seatBookingId + "/approve")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.qrPassAvailable").value(true));

        // Regression check: GET /api/v1/bookings/me with omitted optional params
        mockMvc.perform(get("/api/v1/bookings/me")
                        .header("Authorization", "Bearer " + studentToken)
                        .param("size", "50"))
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

        // Security checks room occupancy and initial LOCKED door status
        mockMvc.perform(get("/api/v1/security/rooms/" + labId + "/occupancy")
                        .header("Authorization", "Bearer " + securityToken)
                        .param("at", soonStart.plus(10, ChronoUnit.MINUTES).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentlyOccupied").value(true))
                .andExpect(jsonPath("$.lockStatus").value("LOCKED"))
                .andExpect(jsonPath("$.currentBookings[0].holderName").value("QR Student"))
                .andExpect(jsonPath("$.currentBookings[0].resourceCode").value("SL-" + tag + "-S01"));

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
                                "expectedResourceId", otherClassroomId,
                                "recordCheckIn", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("WRONG_RESOURCE"));

        // Valid QR scan at parent LAB entrance checks student in AND auto-unlocks physical lab door!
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

        mockMvc.perform(get("/api/v1/security/rooms/" + labId + "/occupancy")
                        .header("Authorization", "Bearer " + securityToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lockStatus").value("UNLOCKED"));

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
                .andExpect(jsonPath("$.verdict").value("ALREADY_CHECKED_IN"));

        // ADMIN cannot check out or lock doors (403); SECURITY can check out and lock door
        mockMvc.perform(post("/api/v1/security/bookings/" + seatBookingId + "/check-out")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("lockRoom", false))))
                .andExpect(status().isForbidden());

        // Security checks out the booking and locks the door -> COMPLETED + door LOCKED
        mockMvc.perform(post("/api/v1/security/bookings/" + seatBookingId + "/check-out")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "lockRoom", true,
                                "note", "Student finished early"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.status").value("COMPLETED"))
                .andExpect(jsonPath("$.booking.checkedOutAt").isNotEmpty())
                .andExpect(jsonPath("$.doorLockStatus").value("LOCKED"))
                .andExpect(jsonPath("$.doorLocked").value(true));

        // Re-scanning checked-out QR pass reports BOOKING_COMPLETED
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "qrToken", qrToken,
                                "recordCheckIn", false
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("BOOKING_COMPLETED"));

        // Manual lock status toggle works for SECURITY on physical rooms, rejects ADMIN (403), and rejects LAB_SEAT
        mockMvc.perform(patch("/api/v1/security/rooms/" + labId + "/lock-status")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("lockStatus", "LOCKED"))))
                .andExpect(status().isForbidden());

        mockMvc.perform(patch("/api/v1/security/rooms/" + labId + "/lock-status")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "lockStatus", "UNLOCKED",
                                "note", "Morning cleaning"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lockStatus").value("UNLOCKED"));

        mockMvc.perform(patch("/api/v1/security/rooms/" + seatId + "/lock-status")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("lockStatus", "LOCKED"))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/security/rooms")
                        .header("Authorization", "Bearer " + securityToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'SECLAB-" + tag + "')].lockStatus").value(org.hamcrest.Matchers.contains("UNLOCKED")));

        // Because check-out released the slot, another student can immediately book the exact same window!
        Long secondSeatBookingId = holdAndConfirm(
                otherStudentToken, seatId, soonStart, soonEnd, "Practice 2", "qr-rebook-" + tag);

        // FACULTY cannot preempt (403); assigned LAB_INCHARGE can preempt!
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + facultyToken)
                        .header("Idempotency-Key", "preempt-fac-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", labId,
                                "startTime", soonStart.toString(),
                                "endTime", soonEnd.toString(),
                                "purpose", "Faculty attempt",
                                "preemptionReason", "Need lab",
                                "expectedPreemptedBookingIds", List.of(secondSeatBookingId)
                        ))))
                .andExpect(status().isForbidden());

        // Assigned LAB_INCHARGE preempt-and-book fails when expectedPreemptedBookingIds is stale
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + cseIcToken)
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
                .andExpect(jsonPath("$.currentPreemptableBookingIds[0]").value(secondSeatBookingId));

        // Assigned LAB_INCHARGE preempt-and-book succeeds with matching expectedPreemptedBookingIds
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + cseIcToken)
                        .header("Idempotency-Key", "preempt-ok-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", labId,
                                "startTime", soonStart.toString(),
                                "endTime", soonEnd.toString(),
                                "purpose", "Emergency Quiz",
                                "preemptionReason", "Need whole lab for quiz",
                                "expectedPreemptedBookingIds", List.of(secondSeatBookingId)
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.preemptedBookingIds[0]").value(secondSeatBookingId))
                .andExpect(jsonPath("$.booking.status").value("CONFIRMED"));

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

    @Test
    void labInchargeApprovesWholeLabBookingsAndAdminCanOverrideDecisions() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String cseIcToken = loginAndGetAccessToken("cselabincharge@vnrvjiet.in", "Campus@123");
        String eceIcToken = loginAndGetAccessToken("ecelabincharge@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");
        String clubToken = loginAndGetAccessToken("roboticsclub@vnrvjiet.in", "Campus@123");
        String tag = shortId();

        Long cseIcId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email = 'cselabincharge@vnrvjiet.in'", Long.class);
        Long labId = createResource(adminToken, Map.of(
                "code", "OVRLAB-" + tag,
                "name", "Override Test Lab " + tag,
                "resourceType", "LAB",
                "capacity", 30,
                "amenities", List.of("computers"),
                "inchargeUserId", cseIcId
        ));

        // 1. Faculty books the whole LAB -> CSE Lab In-Charge sees it in pending queue; ECE In-Charge gets 403
        Long facBookingId = holdAndConfirm(
                facultyToken, labId, campusTime(7, 10, 0), campusTime(7, 12, 0), "OS Lab Exam", "ovr-fac-" + tag);

        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.bookingId == " + facBookingId + ")]").exists());

        mockMvc.perform(post("/api/v1/approvals/" + facBookingId + "/approve")
                        .header("Authorization", "Bearer " + eceIcToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_APPROVER"));

        // CSE Lab In-Charge approves whole-lab booking -> CONFIRMED
        mockMvc.perform(post("/api/v1/approvals/" + facBookingId + "/approve")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.qrPassAvailable").value(true));

        // Lab In-Charge CANNOT override an already-confirmed booking
        mockMvc.perform(post("/api/v1/approvals/" + facBookingId + "/reject")
                        .header("Authorization", "Bearer " + cseIcToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "Changed mind"))))
                .andExpect(status().isConflict());

        // ADMIN CAN override the Lab In-Charge's approval -> REJECTED
        mockMvc.perform(post("/api/v1/approvals/" + facBookingId + "/reject")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "Directorate priority event"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        // 2. Club Rep books whole LAB -> CSE Lab In-Charge rejects -> ADMIN overrides to CONFIRMED!
        Long clubBookingId = holdAndConfirm(
                clubToken, labId, campusTime(7, 14, 0), campusTime(7, 16, 0), "Robotics Sprint", "ovr-club-" + tag);

        mockMvc.perform(post("/api/v1/approvals/" + clubBookingId + "/reject")
                        .header("Authorization", "Bearer " + cseIcToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "Lab maintenance"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        // ADMIN overrides rejection -> CONFIRMED with QR pass!
        mockMvc.perform(post("/api/v1/approvals/" + clubBookingId + "/approve")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.qrPassAvailable").value(true));

        // 3. Lab In-Charge cannot self-approve their own booking on their lab
        Long selfBookingId = holdAndConfirm(
                cseIcToken, labId, campusTime(3, 10, 0), campusTime(3, 12, 0), "Department workshop", "ovr-self-" + tag);
        mockMvc.perform(post("/api/v1/approvals/" + selfBookingId + "/approve")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_APPROVER"));

        // 4. GET /api/v1/approvals/recent is ADMIN-only and lists decided bookings for override
        mockMvc.perform(get("/api/v1/approvals/recent")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/approvals/recent")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.bookingId == " + clubBookingId + ")]").exists())
                .andExpect(jsonPath("$[?(@.bookingId == " + facBookingId + ")]").exists());

        // 5. GET /api/v1/bookings/managed shows CSE Lab In-Charge their lab's current bookings, ADMIN sees all, FACULTY gets 403
        mockMvc.perform(get("/api/v1/bookings/managed")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/bookings/managed")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == " + clubBookingId + ")].holderEmail").value(org.hamcrest.Matchers.contains("roboticsclub@vnrvjiet.in")));
        mockMvc.perform(get("/api/v1/bookings/managed")
                        .header("Authorization", "Bearer " + eceIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == " + clubBookingId + ")]").doesNotExist());
        mockMvc.perform(get("/api/v1/bookings/managed")
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[?(@.id == " + clubBookingId + ")]").exists());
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
