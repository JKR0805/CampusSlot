package com.campusslot.ai;

import com.campusslot.common.CampusSlotProperties;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Reports ai-parser availability as UP or DEGRADED (never DOWN) so readiness
 * remains healthy while keyword fallback handles search queries.
 */
@Component("aiParser")
public class AiParserHealthIndicator implements HealthIndicator {

    private final RestClient restClient;

    public AiParserHealthIndicator(CampusSlotProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(400))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(800));
        this.restClient = RestClient.builder()
                .baseUrl(properties.aiParser().baseUrl())
                .requestFactory(factory)
                .build();
    }

    @Override
    public Health health() {
        try {
            String body = restClient.get()
                    .uri("/health")
                    .retrieve()
                    .body(String.class);
            if (body != null && body.contains("ok")) {
                return Health.up().withDetail("mode", "ai-parser").build();
            }
            return Health.status("DEGRADED")
                    .withDetail("fallback", "keyword-search")
                    .withDetail("reason", "unexpected health payload")
                    .build();
        } catch (Exception ex) {
            return Health.status("DEGRADED")
                    .withDetail("fallback", "keyword-search")
                    .withDetail("reason", ex.getClass().getSimpleName())
                    .build();
        }
    }
}
