package com.campusslot;

import com.campusslot.auth.User;
import com.campusslot.auth.UserRepository;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingStatus;
import com.campusslot.resource.Resource;
import com.campusslot.resource.ResourceRepository;
import com.campusslot.resource.ResourceType;
import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
class HibernateQueryCountVerificationTest extends AbstractIntegrationTest {

    @Autowired
    private EntityManagerFactory emf;

    @Autowired
    private BookingRepository bookingRepository;

    @Autowired
    private ResourceRepository resourceRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private TransactionTemplate txTemplate;

    @Test
    void joinFetchEliminatesNPlusOneOnPendingApprovalsQuery() {
        int n = 20;
        String tag = UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        Instant base = Instant.now().plus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.HOURS);

        // Seed 20 distinct club-lead users + 20 distinct classrooms + 20 PENDING_APPROVAL bookings
        txTemplate.executeWithoutResult(status -> {
            for (int i = 0; i < n; i++) {
                User u = userRepository.save(new User(
                        "nplus1." + tag + "." + i + "@vnrvjiet.in",
                        passwordEncoder.encode("Pass@1234"),
                        "Club Lead " + i,
                        com.campusslot.auth.Role.CLUB_LEAD,
                        "Clubs",
                        Instant.now()
                ));
                Resource r = resourceRepository.save(new Resource(
                        null,
                        "NP1-" + tag + "-" + i,
                        "Classroom NP1 " + i,
                        ResourceType.CLASSROOM,
                        40,
                        List.of("whiteboard")
                ));
                bookingRepository.save(new Booking(
                        r, u,
                        base.plus(i * 2L, ChronoUnit.HOURS),
                        base.plus(i * 2L + 1, ChronoUnit.HOURS),
                        BookingStatus.PENDING_APPROVAL,
                        null,
                        "Event " + i,
                        null,
                        Instant.now()
                ));
            }
        });

        Statistics stats = emf.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);

        // 1. Naive query (lazy Resource + lazy User per row -> N+1 explosion)
        stats.clear();
        long naiveQueries = txTemplate.execute(status -> {
            List<Booking> bookings = bookingRepository.findPendingApprovalsNaive(Instant.now());
            for (Booking b : bookings) {
                b.getResource().getCode();
                b.getUser().getFullName();
            }
            return stats.getPrepareStatementCount();
        });

        // 2. Optimized JOIN FETCH query (constant query count regardless of N)
        stats.clear();
        long optimizedQueries = txTemplate.execute(status -> {
            List<Booking> bookings = bookingRepository.findPendingApprovals(Instant.now());
            for (Booking b : bookings) {
                b.getResource().getCode();
                b.getUser().getFullName();
            }
            return stats.getPrepareStatementCount();
        });

        System.out.printf("N+1 Proof (N >= %d): naive=%d SQL statements vs optimized JOIN FETCH=%d SQL statements%n",
                n, naiveQueries, optimizedQueries);

        assertThat(naiveQueries).isGreaterThan(n);
        assertThat(optimizedQueries).isEqualTo(1);
    }
}
