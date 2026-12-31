package com.campusslot.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "campusslot")
public record CampusSlotProperties(
        String timezone,
        List<String> allowedEmailDomains,
        Jwt jwt,
        AiParser aiParser,
        Holds holds,
        StudentQuota studentQuota,
        GeneralRules generalRules,
        Timetable timetable,
        Security security,
        OperatingHours operatingHours,
        RateLimit rateLimit,
        Demo demo
) {
    public record Jwt(
            String secret,
            long accessTokenTtlMinutes,
            long refreshTokenTtlDays,
            boolean cookieSecure
    ) {}

    public record AiParser(
            String baseUrl,
            String internalToken,
            int timeoutMs
    ) {}

    public record Holds(
            long ttlMinutes,
            long sweeperDelayMs,
            int maxConcurrentHoldsNonStudent,
            int maxConcurrentHoldsClubRep
    ) {}

    public record OperatingHours(
            String open,
            String close
    ) {}

    public record StudentQuota(
            int maxActiveBookings,
            int maxDurationHours,
            int maxAdvanceDays
    ) {}

    public record GeneralRules(
            int maxDurationHours,
            int maxAdvanceDays
    ) {}

    public record Timetable(
            int maxPayloadBytes,
            int maxSemesterDays
    ) {}

    public record Security(
            int checkInGraceMinutes
    ) {}

    public record RateLimit(
            boolean enabled,
            int authPerMinute,
            int bookingPerMinute,
            int smartSearchPerMinute,
            int timetablePerMinute
    ) {}

    public record Demo(
            long resetIntervalMs
    ) {}
}
