package com.campusslot.ai;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.resource.ResourceDtos;
import com.campusslot.resource.ResourceSearchService;
import com.campusslot.resource.ResourceType;
import com.campusslot.resource.RolePermissions;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

@Service
public class SmartSearchService {

    private static final Logger log = LoggerFactory.getLogger(SmartSearchService.class);

    private final AiParserClient aiParserClient;
    private final ResourceSearchService resourceSearchService;
    private final ZoneId campusZoneId;
    private final Clock clock;

    public SmartSearchService(
            AiParserClient aiParserClient,
            ResourceSearchService resourceSearchService,
            ZoneId campusZoneId,
            Clock clock
    ) {
        this.aiParserClient = aiParserClient;
        this.resourceSearchService = resourceSearchService;
        this.campusZoneId = campusZoneId;
        this.clock = clock;
    }

    public record SmartSearchRequest(@NotBlank @Size(max = 500) String query) {}

    public record ParsedFiltersDto(
            ResourceType resourceType,
            Integer minCapacity,
            List<String> amenities,
            Instant startTime,
            Instant endTime
    ) {}

    public record SmartSearchResponse(
            ParsedFiltersDto parsedFilters,
            List<String> warnings,
            boolean fallbackUsed,
            List<ResourceDtos.ResourceResponse> results
    ) {}

    public SmartSearchResponse smartSearch(AuthenticatedUser caller, SmartSearchRequest request) {
        OffsetDateTime referenceDatetime = OffsetDateTime.ofInstant(clock.instant(), campusZoneId);
        try {
            AiParserClient.ValidatedParsedFilters parsed = aiParserClient.parse(
                    request.query().trim(),
                    referenceDatetime,
                    campusZoneId.getId()
            );

            ParsedFiltersDto dto = new ParsedFiltersDto(
                    parsed.resourceType(),
                    parsed.minCapacity(),
                    parsed.amenities(),
                    parsed.startTime(),
                    parsed.endTime()
            );
            List<String> warnings = new ArrayList<>(parsed.warnings());

            if (caller.role() == Role.STUDENT
                    && (parsed.resourceType() == null
                        || parsed.resourceType() == ResourceType.LAB
                        || parsed.resourceType() == ResourceType.LAB_SEAT)) {
                List<ResourceDtos.ResourceResponse> labs = resourceSearchService.labsWithFreeSeats(
                        parsed.minCapacity(),
                        parsed.amenities(),
                        parsed.startTime(),
                        parsed.endTime()
                );
                return new SmartSearchResponse(dto, warnings, false, labs);
            }

            if (parsed.resourceType() != null && !RolePermissions.canBook(caller.role(), parsed.resourceType())) {
                warnings.add("role_not_permitted_for_type: " + parsed.resourceType());
                return new SmartSearchResponse(dto, warnings, false, List.of());
            }

            boolean availableOnly = parsed.startTime() != null && parsed.endTime() != null;
            ResourceDtos.PagedResponse<ResourceDtos.ResourceResponse> page = resourceSearchService.search(
                    caller,
                    parsed.resourceType(),
                    parsed.minCapacity(),
                    parsed.amenities(),
                    parsed.startTime(),
                    parsed.endTime(),
                    availableOnly,
                    true,
                    true,
                    0,
                    50
            );
            return new SmartSearchResponse(dto, warnings, false, page.items());
        } catch (Exception ex) {
            log.warn("ai-parser call failed; falling back to keyword search: {}", ex.getMessage());
            List<ResourceDtos.ResourceResponse> fallbackResults =
                    resourceSearchService.keywordFallbackSearch(caller, request.query(), 50);
            return new SmartSearchResponse(
                    null,
                    List.of("ai_parser_unavailable_fallback_used"),
                    true,
                    fallbackResults
            );
        }
    }
}
