package com.campusslot.demo;

import com.campusslot.audit.AuditService;
import com.campusslot.auth.Role;
import com.campusslot.auth.User;
import com.campusslot.auth.UserRepository;
import com.campusslot.resource.LockStatus;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Seeds deterministic demo accounts and campus spaces ONLY under SPRING_PROFILES_ACTIVE=demo (or test).
 * Default production configuration ships with zero seeded demo accounts.
 */
@Service
@Profile({"demo", "test"})
public class DemoDataService implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataService.class);
    private static final String DEMO_PASSWORD = "Campus@123";

    private final UserRepository userRepository;
    private final ResourceRepository resourceRepository;
    private final NamedParameterJdbcTemplate jdbc;
    private final PasswordEncoder passwordEncoder;
    private final AuditService auditService;
    private final Clock clock;

    public DemoDataService(
            UserRepository userRepository,
            ResourceRepository resourceRepository,
            NamedParameterJdbcTemplate jdbc,
            PasswordEncoder passwordEncoder,
            AuditService auditService,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.resourceRepository = resourceRepository;
        this.jdbc = jdbc;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
        this.clock = clock;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        ensureSeededData();
    }

    @Transactional
    public void ensureSeededData() {
        Instant now = clock.instant();
        String hash = passwordEncoder.encode(DEMO_PASSWORD);

        ensureUser("admin@vnrvjiet.in", "Campus Admin", Role.ADMIN, "Administration", hash, now);
        ensureUser("faculty@vnrvjiet.in", "Dr. Anita Sharma", Role.FACULTY, "Computer Science", hash, now);
        ensureUser("roboticsclub@vnrvjiet.in", "Robotics Club", Role.CLUB_REP, "Student Clubs", hash, now);
        ensureUser("student@vnrvjiet.in", "Priya Nair", Role.STUDENT, "Computer Science", hash, now);
        ensureUser("student2@vnrvjiet.in", "Arjun Mehta", Role.STUDENT, "Electronics", hash, now);
        ensureUser("security@vnrvjiet.in", "Vikram Singh", Role.SECURITY, "Campus Security", hash, now);
        User cseIc = ensureUser("cselabincharge@vnrvjiet.in", "Suresh Reddy", Role.LAB_INCHARGE, "Computer Science", hash, now);
        User eceIc = ensureUser("ecelabincharge@vnrvjiet.in", "Kavitha Rao", Role.LAB_INCHARGE, "Electronics", hash, now);

        Resource cseLab = ensureResource(null, "CSE-LAB-302", "CSE Systems Lab 302", ResourceType.LAB, 30,
                List.of("computers", "projector", "air_conditioning"), cseIc.getId());
        Resource eceLab = ensureResource(null, "ECE-LAB-201", "ECE Embedded Lab 201", ResourceType.LAB, 25,
                List.of("computers", "whiteboard"), eceIc.getId());
        ensureResource(null, "SEM-HALL-1", "Main Seminar Hall 1", ResourceType.SEMINAR_HALL, 120,
                List.of("projector", "sound_system", "air_conditioning", "video_conferencing"), null);
        ensureResource(null, "CLASS-101", "Lecture Classroom 101", ResourceType.CLASSROOM, 60,
                List.of("projector", "whiteboard"), null);
        ensureResource(null, "CLASS-102", "Tutorial Classroom 102", ResourceType.CLASSROOM, 30,
                List.of("whiteboard", "air_conditioning"), null);
        ensureResource(null, "CLASS-103", "Tutorial Classroom 103", ResourceType.CLASSROOM, 30,
                List.of("whiteboard", "smart_board", "air_conditioning"), null);

        for (int i = 1; i <= 6; i++) {
            String code = String.format("CSE-LAB-302-S%02d", i);
            ensureResource(cseLab, code, String.format("CSE-LAB-302 Seat %02d", i), ResourceType.LAB_SEAT, 1,
                    List.of("computers"), null);
        }
        for (int i = 1; i <= 4; i++) {
            String code = String.format("ECE-LAB-201-S%02d", i);
            ensureResource(eceLab, code, String.format("ECE-LAB-201 Seat %02d", i), ResourceType.LAB_SEAT, 1,
                    List.of("computers"), null);
        }
    }

    /**
     * Resets live demo bookings and door locks back to a clean deterministic state without
     * mutating the append-only audit_events ledger.
     */
    @Transactional
    public void resetDemoState() {
        Instant now = clock.instant();
        int cancelled = jdbc.update("""
                UPDATE bookings
                SET status = 'CANCELLED',
                    hold_expires_at = NULL,
                    version = version + 1,
                    updated_at = :now
                WHERE status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
                """, new MapSqlParameterSource("now", Timestamp.from(now)));

        jdbc.update("""
                UPDATE resources
                SET lock_status = 'LOCKED',
                    lock_updated_at = :now,
                    lock_updated_by = NULL
                WHERE resource_type <> 'LAB_SEAT'
                """, new MapSqlParameterSource("now", Timestamp.from(now)));

        ensureSeededData();

        auditService.recordSystemBookingEvent(
                null,
                "DEMO_STATE_RESET",
                null,
                null,
                "Scheduled public demo reset completed",
                Map.of("cancelledBookings", cancelled)
        );
        log.info("Demo state reset completed: cancelledBookings={}", cancelled);
    }

    private User ensureUser(String email, String fullName, Role role, String dept, String hash, Instant now) {
        return userRepository.findByEmailIgnoreCase(email).map(u -> {
            if (!u.isActive()) {
                u.setActive(true);
            }
            if (u.getRole() != role) {
                u.setRole(role);
            }
            return u;
        }).orElseGet(() -> userRepository.save(new User(email, hash, fullName, role, dept, now)));
    }

    private Resource ensureResource(
            Resource parent,
            String code,
            String name,
            ResourceType type,
            int capacity,
            List<String> amenities,
            Long inchargeUserId
    ) {
        return resourceRepository.findByCode(code).map(r -> {
            if (!r.isActive()) {
                r.setActive(true);
            }
            if (inchargeUserId != null && !inchargeUserId.equals(r.getInchargeUserId())) {
                r.setInchargeUserId(inchargeUserId);
            }
            return r;
        }).orElseGet(() -> {
            Resource r = new Resource(parent, code, name, type, capacity, amenities);
            if (inchargeUserId != null) {
                r.setInchargeUserId(inchargeUserId);
            }
            r.updateLock(LockStatus.LOCKED, null, clock.instant());
            return resourceRepository.save(r);
        });
    }

    /**
     * Periodic reset job active strictly under SPRING_PROFILES_ACTIVE=demo (never in prod or test).
     */
    @Component
    @Profile("demo")
    static class DemoScheduledResetJob {
        private final DemoDataService demoDataService;

        DemoScheduledResetJob(DemoDataService demoDataService) {
            this.demoDataService = demoDataService;
        }

        @Scheduled(
                initialDelayString = "${campusslot.demo.reset-interval-ms:43200000}",
                fixedDelayString = "${campusslot.demo.reset-interval-ms:43200000}"
        )
        void scheduledReset() {
            demoDataService.resetDemoState();
        }
    }
}
