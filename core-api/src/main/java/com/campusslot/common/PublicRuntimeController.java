package com.campusslot.common;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/public")
public class PublicRuntimeController {

    private final Environment environment;
    private final CampusSlotProperties properties;

    public PublicRuntimeController(Environment environment, CampusSlotProperties properties) {
        this.environment = environment;
        this.properties = properties;
    }

    public record RuntimeInfoResponse(
            boolean demoMode,
            long demoResetIntervalHours,
            String operatingHoursOpen,
            String operatingHoursClose,
            String timezone
    ) {}

    @GetMapping("/runtime")
    public RuntimeInfoResponse runtimeInfo() {
        boolean demo = environment.acceptsProfiles(Profiles.of("demo"));
        long hours = properties.demo() != null
                ? Math.max(1L, properties.demo().resetIntervalMs() / 3_600_000L)
                : 12L;
        return new RuntimeInfoResponse(
                demo,
                hours,
                properties.operatingHours().open(),
                properties.operatingHours().close(),
                properties.timezone()
        );
    }
}
