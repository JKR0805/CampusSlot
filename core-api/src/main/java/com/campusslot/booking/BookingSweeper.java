package com.campusslot.booking;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.RefreshTokenRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

@Component
public class BookingSweeper {

    private static final Logger log = LoggerFactory.getLogger(BookingSweeper.class);
    private static final int BATCH_SIZE = 500;

    private final NamedParameterJdbcTemplate jdbc;
    private final AuditService auditService;
    private final IdempotencyService idempotencyService;
    private final RefreshTokenRepository refreshTokenRepository;
    private final Clock clock;

    public BookingSweeper(
            NamedParameterJdbcTemplate jdbc,
            AuditService auditService,
            IdempotencyService idempotencyService,
            RefreshTokenRepository refreshTokenRepository,
            Clock clock
    ) {
        this.jdbc = jdbc;
        this.auditService = auditService;
        this.idempotencyService = idempotencyService;
        this.refreshTokenRepository = refreshTokenRepository;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${campusslot.holds.sweeper-delay-ms:30000}")
    @Transactional
    public int sweepExpired() {
        Instant now = clock.instant();

        List<Long> expiredHolds = jdbc.queryForList("""
                UPDATE bookings
                SET status = 'EXPIRED',
                    hold_expires_at = NULL,
                    version = version + 1,
                    updated_at = :now
                WHERE id IN (
                    SELECT id FROM bookings
                    WHERE status = 'HELD' AND hold_expires_at <= :now
                    ORDER BY id ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("batchSize", BATCH_SIZE), Long.class);

        for (Long id : expiredHolds) {
            auditService.recordSystemBookingEvent(
                    id,
                    "HOLD_EXPIRED",
                    BookingStatus.HELD.name(),
                    BookingStatus.EXPIRED.name(),
                    "Background sweeper expired idle hold",
                    Map.of()
            );
        }

        List<Long> expiredApprovals = jdbc.queryForList("""
                UPDATE bookings
                SET status = 'EXPIRED',
                    version = version + 1,
                    updated_at = :now
                WHERE id IN (
                    SELECT id FROM bookings
                    WHERE status = 'PENDING_APPROVAL' AND start_time <= :now
                    ORDER BY id ASC
                    LIMIT :batchSize
                    FOR UPDATE SKIP LOCKED
                )
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("now", Timestamp.from(now))
                .addValue("batchSize", BATCH_SIZE), Long.class);

        for (Long id : expiredApprovals) {
            auditService.recordSystemBookingEvent(
                    id,
                    "APPROVAL_EXPIRED",
                    BookingStatus.PENDING_APPROVAL.name(),
                    BookingStatus.EXPIRED.name(),
                    "Approval request expired after start time passed",
                    Map.of()
            );
        }

        int total = expiredHolds.size() + expiredApprovals.size();
        if (total > 0) {
            log.info("Sweeper expired {} holds and {} pending approvals", expiredHolds.size(), expiredApprovals.size());
        }
        return total;
    }

    @Scheduled(cron = "0 0 3 * * *")
    @Transactional
    public void cleanupExpiredTokensAndKeys() {
        Instant now = clock.instant();
        int deletedKeys = idempotencyService.deleteExpired();
        int deletedTokens = refreshTokenRepository.deleteExpiredOrOldRevoked(now, now.minus(7, ChronoUnit.DAYS));
        if (deletedKeys > 0 || deletedTokens > 0) {
            log.info("Cleanup deleted {} expired idempotency keys and {} refresh tokens", deletedKeys, deletedTokens);
        }
    }
}
