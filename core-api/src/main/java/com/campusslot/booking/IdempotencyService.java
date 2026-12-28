package com.campusslot.booking;

import com.campusslot.auth.AuthService;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class IdempotencyService {

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ObjectMapper canonicalMapper;
    private final Clock clock;

    public IdempotencyService(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper, Clock clock) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.canonicalMapper = objectMapper.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        this.clock = clock;
    }

    public sealed interface ClaimResult {
        record Acquired(long rowId) implements ClaimResult {}
        record Replay(int status, String responseJson) implements ClaimResult {}
    }

    public void validateKeyHeader(String key) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.IDEMPOTENCY_KEY_REQUIRED,
                    "A non-empty Idempotency-Key header (max 128 characters) is required"
            );
        }
    }

    public String computeRequestHash(String method, String path, Object payload) {
        try {
            String canonicalBody = canonicalMapper.writeValueAsString(payload);
            return AuthService.sha256Hex(method + "\n" + path + "\n" + canonicalBody);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to hash request payload", e);
        }
    }

    /**
     * Race-free claim: inserts first so concurrent duplicate keys block on PostgreSQL's unique index
     * until the first transaction commits or rolls back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public ClaimResult claim(Long userId, String key, String requestHash) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(24, ChronoUnit.HOURS);

        // Clear an expired record with the same key if one exists
        jdbc.update("""
                DELETE FROM idempotency_keys
                WHERE user_id = :userId AND idempotency_key = :key AND expires_at <= :now
                """, new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("key", key)
                .addValue("now", Timestamp.from(now)));

        List<Long> inserted = jdbc.queryForList("""
                INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, created_at, expires_at)
                VALUES (:userId, :key, :hash, :now, :expiresAt)
                ON CONFLICT (user_id, idempotency_key) DO NOTHING
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("key", key)
                .addValue("hash", requestHash)
                .addValue("now", Timestamp.from(now))
                .addValue("expiresAt", Timestamp.from(expiresAt)), Long.class);

        if (!inserted.isEmpty()) {
            return new ClaimResult.Acquired(inserted.get(0));
        }

        // Duplicate key: read the committed owner's row
        record ExistingRow(String hash, int status, String body) {}
        Optional<ExistingRow> existingOpt = jdbc.query("""
                SELECT request_hash, response_status, response_body::text AS response_body_text
                FROM idempotency_keys
                WHERE user_id = :userId AND idempotency_key = :key
                """, new MapSqlParameterSource()
                .addValue("userId", userId)
                .addValue("key", key), (rs, rowNum) -> new ExistingRow(
                rs.getString("request_hash").trim(),
                rs.getInt("response_status"),
                rs.getString("response_body_text")
        )).stream().findFirst();

        if (existingOpt.isEmpty()) {
            // Very rare race where row expired between statements; retry once
            return claim(userId, key, requestHash);
        }

        ExistingRow existing = existingOpt.get();
        if (!requestHash.equals(existing.hash())) {
            throw new ApiErrorException(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    ErrorCode.IDEMPOTENCY_KEY_REUSED,
                    "Idempotency-Key was already used with a different request payload"
            );
        }
        return new ClaimResult.Replay(existing.status(), existing.body());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void storeResponse(long rowId, int status, Object body) {
        try {
            String json = objectMapper.writeValueAsString(body);
            jdbc.update("""
                    UPDATE idempotency_keys
                    SET response_status = :status,
                        response_body = CAST(:body AS jsonb)
                    WHERE id = :id
                    """, new MapSqlParameterSource()
                    .addValue("id", rowId)
                    .addValue("status", status)
                    .addValue("body", json));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize idempotency response", e);
        }
    }

    public <T> T deserialize(String json, Class<T> type) {
        try {
            return objectMapper.readValue(json, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize stored idempotency response", e);
        }
    }

    @Transactional
    public int deleteExpired() {
        return jdbc.update(
                "DELETE FROM idempotency_keys WHERE expires_at <= :now",
                new MapSqlParameterSource("now", Timestamp.from(clock.instant()))
        );
    }
}
