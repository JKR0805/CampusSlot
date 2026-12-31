package com.campusslot.ai;

import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.RequestCorrelationFilter;
import com.campusslot.resource.AmenityVocabulary;
import com.campusslot.resource.ResourceType;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

@Component
public class AiParserClient {

    private final RestClient restClient;
    private final String internalToken;

    public AiParserClient(CampusSlotProperties properties) {
        int totalBudgetMs = Math.max(200, properties.aiParser().timeoutMs());
        int connectTimeoutMs = Math.min(500, totalBudgetMs / 3);
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(totalBudgetMs));

        this.restClient = RestClient.builder()
                .baseUrl(properties.aiParser().baseUrl())
                .requestFactory(factory)
                .build();
        this.internalToken = properties.aiParser().internalToken();
    }

    public record ParseSearchRequestPayload(
            String query,
            @JsonProperty("reference_datetime") String referenceDatetime,
            String timezone
    ) {}

    public record RawParseSearchResponse(
            @JsonProperty("resource_type") String resourceType,
            @JsonProperty("min_capacity") Integer minCapacity,
            List<String> amenities,
            @JsonProperty("start_time") String startTime,
            @JsonProperty("end_time") String endTime,
            List<String> warnings
    ) {}

    public record ValidatedParsedFilters(
            ResourceType resourceType,
            Integer minCapacity,
            List<String> amenities,
            Instant startTime,
            Instant endTime,
            List<String> warnings
    ) {}

    public ValidatedParsedFilters parse(String query, OffsetDateTime referenceDatetime, String timezone) {
        ParseSearchRequestPayload payload = new ParseSearchRequestPayload(
                query,
                referenceDatetime.toString(),
                timezone
        );
        String requestId = MDC.get(RequestCorrelationFilter.MDC_KEY);
        RestClient.RequestBodySpec req = restClient.post()
                .uri("/v1/parse-search")
                .header("X-Internal-Token", internalToken)
                .contentType(MediaType.APPLICATION_JSON);
        if (requestId != null && !requestId.isBlank()) {
            req = req.header(RequestCorrelationFilter.HEADER_NAME, requestId);
        }
        RawParseSearchResponse raw = req
                .body(payload)
                .retrieve()
                .body(RawParseSearchResponse.class);

        if (raw == null) {
            throw new IllegalStateException("ai-parser returned empty response body");
        }
        return validate(raw);
    }

    private ValidatedParsedFilters validate(RawParseSearchResponse raw) {
        ResourceType type = null;
        if (raw.resourceType() != null && !raw.resourceType().isBlank()) {
            type = ResourceType.valueOf(raw.resourceType().trim());
        }
        Integer minCapacity = raw.minCapacity();
        if (minCapacity != null && minCapacity <= 0) {
            throw new IllegalArgumentException("min_capacity must be positive");
        }

        List<String> amenities = new ArrayList<>();
        List<String> warnings = new ArrayList<>(raw.warnings() == null ? List.of() : raw.warnings());
        if (raw.amenities() != null) {
            for (String a : raw.amenities()) {
                if (AmenityVocabulary.isValid(a)) {
                    String norm = AmenityVocabulary.normalize(a);
                    if (!amenities.contains(norm)) {
                        amenities.add(norm);
                    }
                } else {
                    warnings.add("unrecognized_amenity_dropped: " + a);
                }
            }
        }

        Instant start = null;
        Instant end = null;
        if (raw.startTime() != null && raw.endTime() != null) {
            start = OffsetDateTime.parse(raw.startTime()).toInstant();
            end = OffsetDateTime.parse(raw.endTime()).toInstant();
            if (!start.isBefore(end)) {
                throw new IllegalArgumentException("ai-parser returned invalid time range");
            }
        }

        return new ValidatedParsedFilters(type, minCapacity, amenities, start, end, warnings);
    }
}
