package com.campusslot.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Fails application startup immediately if required secrets are missing, blank,
 * placeholder values, or below 32 bytes (256 bits) outside the test profile.
 */
@Component
@Profile("!test")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class StartupSecretValidator implements ApplicationRunner {

    private final CampusSlotProperties properties;
    private final String datasourcePassword;
    private final String flywayPassword;

    public StartupSecretValidator(
            CampusSlotProperties properties,
            @Value("${spring.datasource.password:}") String datasourcePassword,
            @Value("${spring.flyway.password:}") String flywayPassword
    ) {
        this.properties = properties;
        this.datasourcePassword = datasourcePassword;
        this.flywayPassword = flywayPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        validateJwtSecret(properties.jwt() != null ? properties.jwt().secret() : null);
        validateRequiredSecret("AI_PARSER_INTERNAL_TOKEN",
                properties.aiParser() != null ? properties.aiParser().internalToken() : null);
        validateRequiredSecret("SPRING_DATASOURCE_PASSWORD", datasourcePassword);
        validateRequiredSecret("SPRING_FLYWAY_PASSWORD", flywayPassword);
    }

    static void validateJwtSecret(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("Startup aborted: JWT_SECRET must be provided and non-blank");
        }
        String lower = secret.toLowerCase(Locale.ROOT);
        if (lower.contains("replace_with") || lower.contains("change_in_prod")) {
            throw new IllegalStateException("Startup aborted: JWT_SECRET must not use a placeholder value");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalStateException("Startup aborted: JWT_SECRET must be at least 32 bytes (256 bits)");
        }
    }

    private static void validateRequiredSecret(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Startup aborted: " + name + " must be provided and non-blank");
        }
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.contains("replace_with") || lower.contains("change_in_prod")) {
            throw new IllegalStateException("Startup aborted: " + name + " must not use a placeholder value");
        }
    }
}
