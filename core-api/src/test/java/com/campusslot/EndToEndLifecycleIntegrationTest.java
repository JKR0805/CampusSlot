package com.campusslot;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Full end-to-end operational lifecycle and negative-path verification (FR-2.1, FR-2.2, FR-2.3, FR-4.1, FR-4.2).
 */
class EndToEndLifecycleIntegrationTest extends AbstractIntegrationTest {

    @Test
    void fullMultiRoleHappyPathLifecycleWithIdempotencyAndOrderedAuditTrail() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String cseIcToken = loginAndGetAccessToken("cselabincharge@vnrvjiet.in", "Campus@123");
        String securityToken = loginAndGetAccessToken("security@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String studentToken = registerAndLoginStudent("e2e.happy." + tag + "@vnrvjiet.in", "E2E Happy Student");

        Long cseIcId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email = 'cselabincharge@vnrvjiet.in'", Long.class);
        Long labId = createResource(adminToken, Map.of(
                "code", "E2ELAB-" + tag,
                "name", "E2E Lifecycle Lab " + tag,
                "resourceType", "LAB",
                "capacity", 20,
                "amenities", List.of("computers"),
                "inchargeUserId", cseIcId
        ));
        Long seatId = createResource(adminToken, Map.of(
                "parentId", labId,
                "code", "E2E-" + tag + "-S01",
                "name", "Seat 01",
                "resourceType", "LAB_SEAT",
                "capacity", 1,
                "amenities", List.of("computers")
        ));

        Instant start = testClock.instant().plus(5, ChronoUnit.MINUTES);
        Instant end = start.plus(1, ChronoUnit.HOURS);
        String idempKey = "e2e-happy-key-" + tag;
        String payload = objectMapper.writeValueAsString(Map.of(
                "resourceId", seatId,
                "startTime", start.toString(),
                "endTime", end.toString(),
                "purpose", "Systems Lab Practice"
        ));

        // 1. STUDENT creates hold with Idempotency-Key; retrying returns exact same booking without duplicate
        MvcResult firstHold = mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + studentToken)
                        .header("Idempotency-Key", idempKey)
                        .header("X-Request-Id", "e2e-req-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Request-Id", "e2e-req-" + tag))
                .andReturn();
        Long bookingId = objectMapper.readTree(firstHold.getResponse().getContentAsString()).get("id").asLong();

        MvcResult retryHold = mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + studentToken)
                        .header("Idempotency-Key", idempKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isCreated())
                .andReturn();
        assertThat(objectMapper.readTree(retryHold.getResponse().getContentAsString()).get("id").asLong())
                .isEqualTo(bookingId);
        Integer rowsForSeat = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE resource_id = ?", Integer.class, seatId);
        assertThat(rowsForSeat).isEqualTo(1);

        // 2. STUDENT confirms hold -> PENDING_APPROVAL
        mockMvc.perform(post("/api/v1/bookings/" + bookingId + "/confirm")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_APPROVAL"));

        // 3. LAB_INCHARGE approves -> CONFIRMED + HMAC QR pass issued
        mockMvc.perform(post("/api/v1/approvals/" + bookingId + "/approve")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"))
                .andExpect(jsonPath("$.qrPassAvailable").value(true));

        MvcResult qrRes = mockMvc.perform(get("/api/v1/bookings/" + bookingId + "/qr-pass")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.qrToken").isNotEmpty())
                .andReturn();
        String qrToken = objectMapper.readTree(qrRes.getResponse().getContentAsString()).get("qrToken").asText();

        // 4. SECURITY scans QR -> check-in recorded & physical lab door auto-unlocked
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
                .andExpect(jsonPath("$.checkInRecorded").value(true));

        // 5. SECURITY records checkout & locks door -> COMPLETED + door LOCKED
        mockMvc.perform(post("/api/v1/security/bookings/" + bookingId + "/check-out")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "lockRoom", true,
                                "note", "Session completed cleanly"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.booking.status").value("COMPLETED"))
                .andExpect(jsonPath("$.doorLockStatus").value("LOCKED"));

        // 6. Immutable audit_events contains ordered entries for every single transition
        List<Map<String, Object>> events = jdbcTemplate.queryForList("""
                SELECT action, actor_role, actor_id, booking_id, created_at
                FROM audit_events
                WHERE booking_id = ?
                ORDER BY id ASC
                """, bookingId);
        List<String> actions = events.stream().map(e -> (String) e.get("action")).toList();
        assertThat(actions).containsExactly(
                "HOLD_CREATED",
                "APPROVAL_REQUESTED",
                "BOOKING_APPROVED",
                "BOOKING_CHECKED_IN",
                "ROOM_UNLOCKED",
                "BOOKING_CHECKED_OUT",
                "ROOM_LOCKED"
        );
        assertThat(events.get(0).get("actor_role")).isEqualTo("STUDENT");
        assertThat(events.get(2).get("actor_role")).isEqualTo("LAB_INCHARGE");
        assertThat(events.get(3).get("actor_role")).isEqualTo("SECURITY");
        assertThat(events).allSatisfy(e -> {
            assertThat(e.get("actor_id")).isNotNull();
            assertThat(e.get("booking_id")).isEqualTo(bookingId);
            assertThat(e.get("created_at")).isNotNull();
        });
    }

    @Test
    void cancellationReleasesTemporalExclusionRangeAndInvalidatesQrPass() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String cseIcToken = loginAndGetAccessToken("cselabincharge@vnrvjiet.in", "Campus@123");
        String securityToken = loginAndGetAccessToken("security@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String student1 = registerAndLoginStudent("e2e.c1." + tag + "@vnrvjiet.in", "Cancel Student 1");
        String student2 = registerAndLoginStudent("e2e.c2." + tag + "@vnrvjiet.in", "Cancel Student 2");

        Long cseIcId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email = 'cselabincharge@vnrvjiet.in'", Long.class);
        Long labId = createResource(adminToken, Map.of(
                "code", "CANLAB-" + tag,
                "name", "Cancel Test Lab " + tag,
                "resourceType", "LAB",
                "capacity", 20,
                "amenities", List.of("computers"),
                "inchargeUserId", cseIcId
        ));
        Long seatId = createResource(adminToken, Map.of(
                "parentId", labId,
                "code", "CAN-" + tag + "-S01",
                "name", "Seat 01",
                "resourceType", "LAB_SEAT",
                "capacity", 1,
                "amenities", List.of("computers")
        ));

        Instant start = campusTime(2, 11, 0);
        Instant end = campusTime(2, 12, 0);

        // Student 1 holds, confirms, gets approved + QR pass
        Long booking1 = holdAndConfirm(student1, seatId, start, end, "Practice", "can-1-" + tag);
        mockMvc.perform(post("/api/v1/approvals/" + booking1 + "/approve")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED"));

        String qrToken = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/bookings/" + booking1 + "/qr-pass")
                                .header("Authorization", "Bearer " + student1))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()
        ).get("qrToken").asText();

        // While confirmed, Student 2 is blocked by overlap (409)
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + student2)
                        .header("Idempotency-Key", "can-blocked-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", seatId,
                                "startTime", start.toString(),
                                "endTime", end.toString()
                        ))))
                .andExpect(status().isConflict());

        // Student 1 cancels -> releases PostgreSQL GiST exclusion range
        mockMvc.perform(post("/api/v1/bookings/" + booking1 + "/cancel")
                        .header("Authorization", "Bearer " + student1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        // Student 2 now succeeds with HTTP 201 for exact same seat & window
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + student2)
                        .header("Idempotency-Key", "can-rebook-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", seatId,
                                "startTime", start.toString(),
                                "endTime", end.toString()
                        ))))
                .andExpect(status().isCreated());

        // Previously issued QR pass for booking1 is invalidated (BOOKING_CANCELLED)
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "qrToken", qrToken,
                                "recordCheckIn", false
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("BOOKING_CANCELLED"));
    }

    @Test
    void negativePathsSecurityPreemptionPrivilegeViolationsXxeAndProbes() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String cseIcToken = loginAndGetAccessToken("cselabincharge@vnrvjiet.in", "Campus@123");
        String securityToken = loginAndGetAccessToken("security@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String studentToken = registerAndLoginStudent("e2e.neg." + tag + "@vnrvjiet.in", "Negative Path Student");

        Long cseIcId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email = 'cselabincharge@vnrvjiet.in'", Long.class);
        Long labId = createResource(adminToken, Map.of(
                "code", "NEGLAB-" + tag,
                "name", "Neg Test Lab " + tag,
                "resourceType", "LAB",
                "capacity", 20,
                "amenities", List.of("computers"),
                "inchargeUserId", cseIcId
        ));
        Long seatId = createResource(adminToken, Map.of(
                "parentId", labId,
                "code", "NEG-" + tag + "-S01",
                "name", "Seat 01",
                "resourceType", "LAB_SEAT",
                "capacity", 1,
                "amenities", List.of("computers")
        ));

        Instant start = testClock.instant().plus(5, ChronoUnit.MINUTES);
        Instant end = start.plus(1, ChronoUnit.HOURS);

        // Cross-role privilege violations return 403 Forbidden
        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/approvals/pending")
                        .header("Authorization", "Bearer " + facultyToken))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + securityToken)
                        .header("Idempotency-Key", "sec-preempt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", labId,
                                "startTime", start.toString(),
                                "endTime", end.toString(),
                                "purpose", "Unauthorized",
                                "preemptionReason", "None",
                                "expectedPreemptedBookingIds", List.of()
                        ))))
                .andExpect(status().isForbidden());

        // Student seat approved -> QR pass -> tampered QR rejected & audited
        Long seatBookingId = holdAndConfirm(studentToken, seatId, start, end, "Lab work", "neg-seat-" + tag);
        mockMvc.perform(post("/api/v1/approvals/" + seatBookingId + "/approve")
                        .header("Authorization", "Bearer " + cseIcToken))
                .andExpect(status().isOk());

        String qrToken = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/bookings/" + seatBookingId + "/qr-pass")
                                .header("Authorization", "Bearer " + studentToken))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()
        ).get("qrToken").asText();

        String tampered = qrToken.substring(0, qrToken.length() - 2) + (qrToken.endsWith("aa") ? "bb" : "aa");
        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("qrToken", tampered, "recordCheckIn", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("INVALID_SIGNATURE"));

        // Preemption transitions displaced seat -> PREEMPTED, invalidates QR, writes immutable audit row
        mockMvc.perform(post("/api/v1/bookings/preempt-and-book")
                        .header("Authorization", "Bearer " + cseIcToken)
                        .header("Idempotency-Key", "neg-preempt-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", labId,
                                "startTime", start.toString(),
                                "endTime", end.toString(),
                                "purpose", "Internal exam",
                                "preemptionReason", "Lab exam priority",
                                "expectedPreemptedBookingIds", List.of(seatBookingId)
                        ))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.preemptedBookingIds[0]").value(seatBookingId));

        mockMvc.perform(post("/api/v1/security/verify-qr")
                        .header("Authorization", "Bearer " + securityToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("qrToken", qrToken, "recordCheckIn", false))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false))
                .andExpect(jsonPath("$.verdict").value("BOOKING_PREEMPTED"));

        Integer preemptAudit = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE booking_id = ? AND action = 'BOOKING_PREEMPTED'",
                Integer.class, seatBookingId);
        assertThat(preemptAudit).isEqualTo(1);

        // XXE payload rejected cleanly without entity resolution
        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE timetable [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <timetable semesterStart="2027-03-01" semesterEnd="2027-03-07" timezone="Asia/Kolkata">
                  <slot room="CLASS-101" day="MON" start="09:00" end="10:00" course="&xxe;" />
                </timetable>
                """;
        mockMvc.perform(post("/api/v1/admin/timetables/import")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_XML)
                        .content(xxeXml))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TIMETABLE_XML"));

        // Actuator liveness & readiness probes return 200 UP; sensitive endpoints are NOT exposed
        mockMvc.perform(get("/actuator/health/liveness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/actuator/health/readiness"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mockMvc.perform(get("/actuator/env"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/actuator/beans"))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/api/v1/public/runtime"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.operatingHoursOpen").value("09:00"))
                .andExpect(jsonPath("$.operatingHoursClose").value("18:00"));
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
}
