package com.campusslot.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RateLimitingFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitingFilter.class);

    private final CampusSlotProperties properties;
    private final ObjectMapper objectMapper;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimitingFilter(CampusSlotProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (properties.rateLimit() == null || !properties.rateLimit().enabled()) {
            filterChain.doFilter(request, response);
            return;
        }
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        RoutePolicy policy = matchRoute(request.getRequestURI());
        if (policy == null) {
            filterChain.doFilter(request, response);
            return;
        }

        String clientIp = extractClientIp(request);
        String key = policy.group() + ":" + clientIp;
        Bucket bucket = buckets.computeIfAbsent(key, k -> createBucket(policy.requestsPerMinute()));
        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);

        if (probe.isConsumed()) {
            response.setHeader("X-Rate-Limit-Remaining", String.valueOf(probe.getRemainingTokens()));
            filterChain.doFilter(request, response);
            return;
        }

        long waitSeconds = Math.max(1L, TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()));
        log.warn("Rate limit exceeded for routeGroup={} clientIp={} retryAfterSeconds={}",
                policy.group(), clientIp, waitSeconds);
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", String.valueOf(waitSeconds));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        ProblemDetail pd = GlobalExceptionHandler.buildProblem(
                HttpStatus.TOO_MANY_REQUESTS,
                ErrorCode.RATE_LIMIT_EXCEEDED,
                "Too many requests. Please retry in " + waitSeconds + " second(s).",
                null
        );
        objectMapper.writeValue(response.getWriter(), pd);
    }

    private RoutePolicy matchRoute(String uri) {
        var rl = properties.rateLimit();
        if (uri.equals("/api/v1/auth/login") || uri.equals("/api/v1/auth/register")) {
            return new RoutePolicy("auth", Math.max(1, rl.authPerMinute()));
        }
        if (uri.equals("/api/v1/bookings/holds") || uri.equals("/api/v1/bookings/preempt-and-book")) {
            return new RoutePolicy("booking", Math.max(1, rl.bookingPerMinute()));
        }
        if (uri.equals("/api/v1/resources/smart-search")) {
            return new RoutePolicy("smart-search", Math.max(1, rl.smartSearchPerMinute()));
        }
        if (uri.equals("/api/v1/admin/timetables/import")) {
            return new RoutePolicy("timetable", Math.max(1, rl.timetablePerMinute()));
        }
        return null;
    }

    private Bucket createBucket(int perMinute) {
        Bandwidth limit = Bandwidth.builder()
                .capacity(perMinute)
                .refillGreedy(perMinute, Duration.ofMinutes(1))
                .build();
        return Bucket.builder().addLimit(limit).build();
    }

    private String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        String realIp = request.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }

    public void clearBuckets() {
        buckets.clear();
    }

    private record RoutePolicy(String group, int requestsPerMinute) {}
}
