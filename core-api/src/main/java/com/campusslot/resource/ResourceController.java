package com.campusslot.resource;

import com.campusslot.ai.SmartSearchService;
import com.campusslot.auth.AuthenticatedUser;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/v1/resources")
public class ResourceController {

    private final ResourceSearchService searchService;
    private final SmartSearchService smartSearchService;

    public ResourceController(ResourceSearchService searchService, SmartSearchService smartSearchService) {
        this.searchService = searchService;
        this.smartSearchService = smartSearchService;
    }

    @PostMapping("/smart-search")
    public SmartSearchService.SmartSearchResponse smartSearch(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @Valid @RequestBody SmartSearchService.SmartSearchRequest request
    ) {
        return smartSearchService.smartSearch(caller, request);
    }

    @GetMapping
    public ResourceDtos.PagedResponse<ResourceDtos.ResourceResponse> listResources(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @RequestParam(required = false) ResourceType type,
            @RequestParam(required = false) Integer minCapacity,
            @RequestParam(name = "amenity", required = false) List<String> amenities,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant start,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant end,
            @RequestParam(defaultValue = "false") boolean availableOnly,
            @RequestParam(defaultValue = "true") boolean bookableOnly,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        return searchService.search(caller, type, minCapacity, amenities, start, end, availableOnly, bookableOnly, page, size);
    }

    @GetMapping("/{id}/schedule")
    public ResourceDtos.ResourceScheduleResponse getSchedule(
            @AuthenticationPrincipal AuthenticatedUser caller,
            @PathVariable Long id,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date
    ) {
        return searchService.getSchedule(caller, id, date);
    }
}
