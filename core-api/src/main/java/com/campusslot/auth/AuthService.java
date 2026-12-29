package com.campusslot.auth;

import com.campusslot.audit.AuditService;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

@Service
public class AuthService {

    public static final String REFRESH_COOKIE_NAME = "campusslot_refresh";

    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final AuditService auditService;
    private final CampusSlotProperties properties;
    private final Set<String> allowedDomains;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    public AuthService(
            UserRepository userRepository,
            RefreshTokenRepository refreshTokenRepository,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            AuditService auditService,
            CampusSlotProperties properties,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.auditService = auditService;
        this.properties = properties;
        this.allowedDomains = properties.allowedEmailDomains().stream()
                .map(d -> d.trim().toLowerCase(Locale.ROOT))
                .filter(d -> !d.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        this.clock = clock;
    }

    public record AuthResult(AuthDtos.AuthResponse body, String rawRefreshToken) {}

    @Transactional
    public AuthDtos.UserSummary register(AuthDtos.RegisterRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        validateEmailDomain(normalizedEmail);
        if (userRepository.existsByEmailIgnoreCase(normalizedEmail)) {
            throw new ApiErrorException(HttpStatus.CONFLICT, ErrorCode.CONFLICT, "An account with this email already exists");
        }
        String hash = passwordEncoder.encode(request.password());
        User user = new User(
                normalizedEmail,
                hash,
                request.fullName().trim(),
                Role.STUDENT,
                request.department() == null ? null : request.department().trim(),
                clock.instant()
        );
        user = userRepository.save(user);
        auditService.record(
                null,
                user.getId(),
                user.getRole().name(),
                "USER_REGISTERED",
                null,
                null,
                null,
                Map.of("email", user.getEmail())
        );
        return AuthDtos.UserSummary.from(user);
    }

    @Transactional
    public AuthResult login(AuthDtos.LoginRequest request) {
        String normalizedEmail = request.email().trim().toLowerCase(Locale.ROOT);
        User user = userRepository.findByEmailIgnoreCase(normalizedEmail)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "Invalid email or password"));
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "Invalid email or password");
        }
        if (!user.isActive()) {
            throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Account is deactivated");
        }
        String rawRefresh = createRefreshTokenEntity(user.getId(), clock.instant(), java.util.UUID.randomUUID()).rawToken();
        String accessToken = jwtService.issueAccessToken(user);
        return new AuthResult(
                new AuthDtos.AuthResponse(accessToken, jwtService.getAccessTokenTtlSeconds(), AuthDtos.UserSummary.from(user)),
                rawRefresh
        );
    }

    @Transactional(noRollbackFor = ApiErrorException.class)
    public AuthResult refresh(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            throw new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "Refresh token missing");
        }
        String tokenHash = sha256Hex(rawRefreshToken);
        Instant now = clock.instant();
        RefreshToken existing = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "Invalid refresh token"));

        if (existing.getRevokedAt() != null) {
            // Reuse detected: revoke only this session's token family (other concurrent sessions of a
            // shared club account stay signed in) and reject
            refreshTokenRepository.revokeActiveByFamilyId(existing.getFamilyId(), now);
            auditService.recordSystemBookingEvent(
                    null,
                    "REFRESH_TOKEN_REUSE_DETECTED",
                    null,
                    null,
                    "Previously rotated refresh token presented; revoked that session's token family",
                    Map.of("userId", existing.getUserId(), "familyId", existing.getFamilyId().toString())
            );
            throw new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "Refresh token has been revoked");
        }
        if (!existing.getExpiresAt().isAfter(now)) {
            existing.revoke(now, null);
            throw new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "Refresh token expired");
        }

        User user = userRepository.findById(existing.getUserId())
                .orElseThrow(() -> new ApiErrorException(HttpStatus.UNAUTHORIZED, ErrorCode.AUTHENTICATION_FAILED, "User not found"));
        if (!user.isActive()) {
            refreshTokenRepository.revokeAllActiveForUser(user.getId(), now);
            throw new ApiErrorException(HttpStatus.FORBIDDEN, ErrorCode.FORBIDDEN, "Account is deactivated");
        }

        IssuedToken issued = createRefreshTokenEntity(user.getId(), now, existing.getFamilyId());
        existing.revoke(now, issued.entity().getId());
        String accessToken = jwtService.issueAccessToken(user);
        return new AuthResult(
                new AuthDtos.AuthResponse(accessToken, jwtService.getAccessTokenTtlSeconds(), AuthDtos.UserSummary.from(user)),
                issued.rawToken()
        );
    }

    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
            return;
        }
        String tokenHash = sha256Hex(rawRefreshToken);
        refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .filter(rt -> rt.getRevokedAt() == null)
                .ifPresent(rt -> rt.revoke(clock.instant(), null));
    }

    private void validateEmailDomain(String email) {
        int at = email.lastIndexOf('@');
        if (at < 0 || at == email.length() - 1) {
            throw new ApiErrorException(HttpStatus.BAD_REQUEST, ErrorCode.VALIDATION_ERROR, "Invalid email address");
        }
        String domain = email.substring(at + 1);
        if (!allowedDomains.isEmpty() && !allowedDomains.contains(domain)) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.VALIDATION_ERROR,
                    "Email domain is not allowed for self-registration"
            );
        }
    }

    private record IssuedToken(String rawToken, RefreshToken entity) {}

    private IssuedToken createRefreshTokenEntity(Long userId, Instant now, java.util.UUID familyId) {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String hash = sha256Hex(raw);
        Instant expiresAt = now.plus(properties.jwt().refreshTokenTtlDays(), ChronoUnit.DAYS);
        RefreshToken saved = refreshTokenRepository.save(new RefreshToken(userId, hash, expiresAt, now, familyId));
        return new IssuedToken(raw, saved);
    }

    public static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
