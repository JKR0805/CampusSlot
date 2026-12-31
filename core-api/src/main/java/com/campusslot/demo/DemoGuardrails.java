package com.campusslot.demo;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Protects core seeded demo accounts and rooms from destructive admin mutations
 * when running under SPRING_PROFILES_ACTIVE=demo (public recruiter demo).
 */
@Component
public class DemoGuardrails {

    public static final Set<String> PROTECTED_DEMO_EMAILS = Set.of(
            "admin@vnrvjiet.in",
            "student@vnrvjiet.in",
            "student2@vnrvjiet.in",
            "roboticsclub@vnrvjiet.in",
            "faculty@vnrvjiet.in",
            "cselabincharge@vnrvjiet.in",
            "ecelabincharge@vnrvjiet.in",
            "security@vnrvjiet.in"
    );

    public static final Set<String> PROTECTED_DEMO_RESOURCE_CODES = Set.of(
            "CSE-LAB-302",
            "ECE-LAB-201",
            "SEM-HALL-1",
            "CLASS-101",
            "CLASS-102",
            "CLASS-103"
    );

    private final Environment environment;

    public DemoGuardrails(Environment environment) {
        this.environment = environment;
    }

    public boolean isDemoMode() {
        return environment.acceptsProfiles(Profiles.of("demo"));
    }

    public boolean isProtectedDemoAccount(String email) {
        return isDemoMode() && email != null && PROTECTED_DEMO_EMAILS.contains(email.trim().toLowerCase(Locale.ROOT));
    }

    public boolean isProtectedDemoResource(String code) {
        return isDemoMode() && code != null && PROTECTED_DEMO_RESOURCE_CODES.contains(code.trim().toUpperCase(Locale.ROOT));
    }
}
