package com.campusslot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.MountableFile;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(AbstractIntegrationTest.TestClockConfig.class)
public abstract class AbstractIntegrationTest {

    protected static final ZoneId CAMPUS_ZONE = ZoneId.of("Asia/Kolkata");

    protected static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16.6-alpine")
            .withDatabaseName("campusslot")
            .withUsername("postgres")
            .withPassword("postgres")
            .withStartupTimeout(Duration.ofMinutes(2))
            .withEnv("CAMPUS_MIGRATOR_PASSWORD", "migrator_test_secret")
            .withEnv("CAMPUS_APP_PASSWORD", "app_test_secret")
            .withCopyFileToContainer(
                    MountableFile.forHostPath(Path.of("../db/init/01-init-roles.sh")),
                    "/docker-entrypoint-initdb.d/01-init-roles.sh"
            );

    static {
        POSTGRES.start();
    }

    public static class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        public MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        public void setInstant(Instant instant) {
            this.current.set(instant);
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return new MutableClock(current.get(), zone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(defaultTestInstant(), ZoneId.of("UTC"));
        }
    }

    protected static Instant defaultTestInstant() {
        return LocalDate.now(CAMPUS_ZONE).plusDays(1).atTime(10, 0).atZone(CAMPUS_ZONE).toInstant();
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", () -> "campus_app");
        registry.add("spring.datasource.password", () -> "app_test_secret");
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", () -> "campus_migrator");
        registry.add("spring.flyway.password", () -> "migrator_test_secret");
        registry.add("campusslot.holds.sweeper-delay-ms", () -> "600000");
        registry.add("campusslot.jwt.secret", () -> "test_jwt_secret_key_for_campusslot_integration_suite_64bytes_ok!");
        registry.add("campusslot.jwt.cookie-secure", () -> "false");
        registry.add("campusslot.ai-parser.internal-token", () -> "test-internal-parser-token");
        registry.add("campusslot.rate-limit.enabled", () -> "false");
        registry.add("spring.main.allow-bean-definition-overriding", () -> "true");
    }

    @Autowired
    protected MockMvc mockMvc;

    @Autowired
    protected ObjectMapper objectMapper;

    @Autowired
    protected JdbcTemplate jdbcTemplate;

    @Autowired
    protected MutableClock testClock;

    @BeforeEach
    void resetTestClock() {
        testClock.setInstant(defaultTestInstant());
    }

    protected Instant campusTime(int daysAhead, int hour, int minute) {
        LocalDate base = LocalDate.ofInstant(testClock.instant(), CAMPUS_ZONE);
        return base.plusDays(daysAhead).atTime(hour, minute).atZone(CAMPUS_ZONE).toInstant();
    }

    protected String loginAndGetAccessToken(String email, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode json = objectMapper.readTree(result.getResponse().getContentAsString());
        return json.get("accessToken").asText();
    }

    protected MvcResult loginResult(String email, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("email", email, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
    }

    protected String registerAndLoginStudent(String email, String fullName) throws Exception {
        mockMvc.perform(post("/api/v1/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "email", email,
                                "password", "TestPass@123",
                                "fullName", fullName,
                                "department", "CS"
                        ))))
                .andExpect(status().isCreated());
        return loginAndGetAccessToken(email, "TestPass@123");
    }
}
