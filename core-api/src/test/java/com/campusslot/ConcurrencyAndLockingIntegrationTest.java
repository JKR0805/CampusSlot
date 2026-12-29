package com.campusslot;

import com.campusslot.booking.BookingSweeper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConcurrencyAndLockingIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private BookingSweeper bookingSweeper;

    @Test
    void fiftyThreadsRacingForSameSeatYieldExactlyOneWinnerAndZeroDbOverlaps() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        Long labId = createLab(adminToken, "CONC-LAB-" + shortId());
        Long seatId = createSeat(adminToken, labId, "CONC-S-" + shortId());

        int threadCount = 50;
        List<String> studentTokens = new ArrayList<>(threadCount);
        String batch = shortId();
        for (int i = 0; i < threadCount; i++) {
            studentTokens.add(registerAndLoginStudent("race50." + batch + "." + i + "@vnrvjiet.in", "Racer " + i));
        }

        Instant start = campusTime(2, 10, 0);
        Instant end = campusTime(2, 11, 0);

        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch go = new CountDownLatch(1);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());

        try (ExecutorService pool = Executors.newFixedThreadPool(threadCount)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threadCount; i++) {
                String token = studentTokens.get(i);
                String key = "race50-" + batch + "-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(15, TimeUnit.SECONDS);
                        MvcResult res = mockMvc.perform(post("/api/v1/bookings/holds")
                                        .header("Authorization", "Bearer " + token)
                                        .header("Idempotency-Key", key)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(objectMapper.writeValueAsString(Map.of(
                                                "resourceId", seatId,
                                                "startTime", start.toString(),
                                                "endTime", end.toString()
                                        ))))
                                .andReturn();
                        statuses.add(res.getResponse().getStatus());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        long created = statuses.stream().filter(s -> s == 201).count();
        long conflicts = statuses.stream().filter(s -> s == 409).count();
        assertThat(created).isEqualTo(1);
        assertThat(conflicts).isEqualTo(threadCount - 1);

        // Verify zero overlapping active rows in PostgreSQL
        Integer overlappingPairs = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bookings b1
                JOIN bookings b2 ON b1.id < b2.id AND b1.resource_id = b2.resource_id
                WHERE b1.resource_id = ?
                  AND b1.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                  AND b2.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                  AND tstzrange(b1.start_time, b1.end_time, '[)') && tstzrange(b2.start_time, b2.end_time, '[)')
                """, Integer.class, seatId);
        assertThat(overlappingPairs).isZero();
    }

    @Test
    void wholeLabAndChildSeatContentionMaintainsStrictMutualExclusion() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String facultyToken = loginAndGetAccessToken("faculty@vnrvjiet.in", "Campus@123");

        String tag = shortId();
        Long labId = createLab(adminToken, "LABX-" + tag);
        List<Long> seatIds = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            seatIds.add(createSeat(adminToken, labId, "LX-" + tag + "-S" + i));
        }

        int studentCount = 10;
        int facultyCount = 10;
        List<String> studentTokens = new ArrayList<>();
        for (int i = 0; i < studentCount; i++) {
            studentTokens.add(registerAndLoginStudent("labrace." + tag + "." + i + "@vnrvjiet.in", "Student " + i));
        }

        Instant start = campusTime(3, 11, 0);
        Instant end = campusTime(3, 12, 0);

        CountDownLatch ready = new CountDownLatch(studentCount + facultyCount);
        CountDownLatch go = new CountDownLatch(1);
        List<Integer> labResults = Collections.synchronizedList(new ArrayList<>());
        List<Integer> seatResults = Collections.synchronizedList(new ArrayList<>());

        try (ExecutorService pool = Executors.newFixedThreadPool(studentCount + facultyCount)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < facultyCount; i++) {
                String key = "lab-race-" + tag + "-f-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(15, TimeUnit.SECONDS);
                        MvcResult res = mockMvc.perform(post("/api/v1/bookings/holds")
                                        .header("Authorization", "Bearer " + facultyToken)
                                        .header("Idempotency-Key", key)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(objectMapper.writeValueAsString(Map.of(
                                                "resourceId", labId,
                                                "startTime", start.toString(),
                                                "endTime", end.toString(),
                                                "purpose", "Lab practical"
                                        ))))
                                .andReturn();
                        labResults.add(res.getResponse().getStatus());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            for (int i = 0; i < studentCount; i++) {
                String sToken = studentTokens.get(i);
                Long seatId = seatIds.get(i % seatIds.size());
                String key = "lab-race-" + tag + "-s-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(15, TimeUnit.SECONDS);
                        MvcResult res = mockMvc.perform(post("/api/v1/bookings/holds")
                                        .header("Authorization", "Bearer " + sToken)
                                        .header("Idempotency-Key", key)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(objectMapper.writeValueAsString(Map.of(
                                                "resourceId", seatId,
                                                "startTime", start.toString(),
                                                "endTime", end.toString()
                                        ))))
                                .andReturn();
                        seatResults.add(res.getResponse().getStatus());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            assertThat(ready.await(20, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        long labWins = labResults.stream().filter(s -> s == 201).count();
        long seatWins = seatResults.stream().filter(s -> s == 201).count();
        assertThat(labWins + seatWins).isGreaterThan(0);
        // Strict mutual exclusion: never both a whole-lab booking and a child-seat booking
        assertThat(labWins > 0 && seatWins > 0).isFalse();
        assertThat(labWins).isLessThanOrEqualTo(1);

        Integer crossOverlaps = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM bookings lab_b
                JOIN bookings seat_b ON lab_b.resource_id = ?
                JOIN resources sr ON sr.id = seat_b.resource_id AND sr.parent_id = ?
                WHERE lab_b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                  AND seat_b.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK')
                  AND tstzrange(lab_b.start_time, lab_b.end_time, '[)') && tstzrange(seat_b.start_time, seat_b.end_time, '[)')
                """, Integer.class, labId, labId);
        assertThat(crossOverlaps).isZero();
    }

    @Test
    void studentQuotaHoldsUnderConcurrentRequests() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String studentToken = registerAndLoginStudent("quota." + tag + "@vnrvjiet.in", "Quota Student");

        Long labId = createLab(adminToken, "QLAB-" + tag);
        List<Long> roomIds = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            roomIds.add(createSeat(adminToken, labId, "QS-" + tag + "-" + i));
        }

        CountDownLatch ready = new CountDownLatch(roomIds.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());

        try (ExecutorService pool = Executors.newFixedThreadPool(roomIds.size())) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < roomIds.size(); i++) {
                Long rid = roomIds.get(i);
                // Non-overlapping slots so this specifically exercises the max-2 active booking quota
                Instant slotStart = campusTime(4, 9 + i, 0);
                Instant slotEnd = campusTime(4, 10 + i, 0);
                String key = "quota-" + tag + "-" + i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(15, TimeUnit.SECONDS);
                        MvcResult res = mockMvc.perform(post("/api/v1/bookings/holds")
                                        .header("Authorization", "Bearer " + studentToken)
                                        .header("Idempotency-Key", key)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(objectMapper.writeValueAsString(Map.of(
                                                "resourceId", rid,
                                                "startTime", slotStart.toString(),
                                                "endTime", slotEnd.toString()
                                        ))))
                                .andReturn();
                        statuses.add(res.getResponse().getStatus());
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(2);
        assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(roomIds.size() - 2);
    }

    @Test
    void sameUserCannotDoubleBookTwoDifferentSeatsAtOverlappingTime() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        String studentToken = registerAndLoginStudent("dbl." + tag + "@vnrvjiet.in", "Double Book Student");

        Long labId = createLab(adminToken, "DBLLAB-" + tag);
        Long seat1 = createSeat(adminToken, labId, "DBL-" + tag + "-S01");
        Long seat2 = createSeat(adminToken, labId, "DBL-" + tag + "-S02");

        Instant start = campusTime(3, 10, 0);
        Instant end = campusTime(3, 11, 0);

        // First seat hold succeeds
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + studentToken)
                        .header("Idempotency-Key", "dbl-1-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", seat1,
                                "startTime", start.toString(),
                                "endTime", end.toString()
                        ))))
                .andExpect(status().isCreated());

        // Second seat hold in overlapping window by same user is rejected with 409 BOOKING_CONFLICT
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + studentToken)
                        .header("Idempotency-Key", "dbl-2-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", seat2,
                                "startTime", start.plus(30, ChronoUnit.MINUTES).toString(),
                                "endTime", end.plus(30, ChronoUnit.MINUTES).toString()
                        ))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("BOOKING_CONFLICT"))
                .andExpect(jsonPath("$.doubleBooking").value(true));
    }

    @Test
    void concurrentDuplicateIdempotencyKeysReturnIdenticalResponseAndPayloadMismatchReturns422() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        Long labId = createLab(adminToken, "IDEMPLAB-" + tag);
        Long roomId = createSeat(adminToken, labId, "IDEMP-" + tag);
        String studentToken = registerAndLoginStudent("idemp." + tag + "@vnrvjiet.in", "Idemp Student");

        Instant start = campusTime(2, 11, 0);
        Instant end = campusTime(2, 12, 0);
        String sharedKey = "same-key-" + tag;
        String payload = objectMapper.writeValueAsString(Map.of(
                "resourceId", roomId,
                "startTime", start.toString(),
                "endTime", end.toString()
        ));

        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Long> bookingIds = Collections.synchronizedList(new ArrayList<>());
        List<Integer> statuses = Collections.synchronizedList(new ArrayList<>());

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await(15, TimeUnit.SECONDS);
                        MvcResult res = mockMvc.perform(post("/api/v1/bookings/holds")
                                        .header("Authorization", "Bearer " + studentToken)
                                        .header("Idempotency-Key", sharedKey)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content(payload))
                                .andReturn();
                        statuses.add(res.getResponse().getStatus());
                        if (res.getResponse().getStatus() == 201) {
                            bookingIds.add(objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong());
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }

        assertThat(statuses).allMatch(s -> s == 201);
        assertThat(bookingIds).hasSize(threads);
        assertThat(bookingIds.stream().distinct().count()).isEqualTo(1);

        Integer rowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM bookings WHERE resource_id = ?", Integer.class, roomId);
        assertThat(rowCount).isEqualTo(1);

        // Reusing key with a different payload -> 422 Unprocessable Entity
        mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + studentToken)
                        .header("Idempotency-Key", sharedKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", roomId,
                                "startTime", start.plus(2, ChronoUnit.HOURS).toString(),
                                "endTime", end.plus(2, ChronoUnit.HOURS).toString()
                        ))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void expiredHoldCannotBeConfirmedAndSweeperAuditsExpiryOnce() throws Exception {
        String adminToken = loginAndGetAccessToken("admin@vnrvjiet.in", "Campus@123");
        String tag = shortId();
        Long labId = createLab(adminToken, "EXPLAB-" + tag);
        Long roomId = createSeat(adminToken, labId, "EXP-" + tag);
        String studentToken = registerAndLoginStudent("exp." + tag + "@vnrvjiet.in", "Expiry Student");

        Instant start = campusTime(2, 14, 0);
        Instant end = campusTime(2, 15, 0);

        MvcResult holdRes = mockMvc.perform(post("/api/v1/bookings/holds")
                        .header("Authorization", "Bearer " + studentToken)
                        .header("Idempotency-Key", "exp-" + tag)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "resourceId", roomId,
                                "startTime", start.toString(),
                                "endTime", end.toString()
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        Long bookingId = objectMapper.readTree(holdRes.getResponse().getContentAsString()).get("id").asLong();

        // Force hold expiry in DB via migrator/superuser container connection is not needed since campus_app has UPDATE on bookings
        jdbcTemplate.update(
                "UPDATE bookings SET hold_expires_at = ? WHERE id = ?",
                Timestamp.from(testClock.instant().minus(1, ChronoUnit.MINUTES)),
                bookingId
        );

        // Confirm must fail with 409 HOLD_EXPIRED and commit EXPIRED state
        mockMvc.perform(post("/api/v1/bookings/" + bookingId + "/confirm")
                        .header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("HOLD_EXPIRED"));

        String statusAfter = jdbcTemplate.queryForObject("SELECT status FROM bookings WHERE id = ?", String.class, bookingId);
        assertThat(statusAfter).isEqualTo("EXPIRED");

        // Sweeper running afterwards must NOT emit a duplicate HOLD_EXPIRED audit row
        bookingSweeper.sweepExpired();
        Integer expiredAuditCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_events WHERE booking_id = ? AND action = 'HOLD_EXPIRED'",
                Integer.class, bookingId);
        assertThat(expiredAuditCount).isEqualTo(1);
    }

    private Long createLab(String adminToken, String code) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/admin/resources")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", code,
                                "name", "Lab " + code,
                                "resourceType", "LAB",
                                "capacity", 20,
                                "amenities", List.of("computers", "projector")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private Long createSeat(String adminToken, Long labId, String code) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/admin/resources")
                        .header("Authorization", "Bearer " + adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "parentId", labId,
                                "code", code,
                                "name", "Seat " + code,
                                "resourceType", "LAB_SEAT",
                                "capacity", 1,
                                "amenities", List.of("computers")
                        ))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
    }

    private String shortId() {
        return UUID.randomUUID().toString().substring(0, 6).toUpperCase();
    }
}
