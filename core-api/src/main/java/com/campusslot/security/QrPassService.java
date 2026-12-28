package com.campusslot.security;

import com.campusslot.auth.AuthenticatedUser;
import com.campusslot.auth.Role;
import com.campusslot.booking.Booking;
import com.campusslot.booking.BookingRepository;
import com.campusslot.booking.BookingStatus;
import com.campusslot.common.ApiErrorException;
import com.campusslot.common.CampusSlotProperties;
import com.campusslot.common.ErrorCode;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class QrPassService {

    private static final String TOKEN_VERSION = "CS1";
    private static final String HMAC_ALGO = "HmacSHA256";

    private final SecretKeySpec qrHmacKey;
    private final BookingRepository bookingRepository;

    public QrPassService(CampusSlotProperties properties, BookingRepository bookingRepository) {
        this.qrHmacKey = deriveKey(properties.jwt().secret());
        this.bookingRepository = bookingRepository;
    }

    public record ParsedQrToken(Long bookingId, UUID nonce, String signature) {}

    public record QrPassResponse(
            Long bookingId,
            Long resourceId,
            String resourceCode,
            String resourceName,
            String parentResourceCode,
            Long holderId,
            String holderName,
            String holderEmail,
            Role holderRole,
            String holderDepartment,
            Instant startTime,
            Instant endTime,
            BookingStatus status,
            String qrToken,
            String manualCode,
            String qrSvg,
            Instant checkedInAt,
            Long checkedInBy
    ) {}

    @Transactional(readOnly = true)
    public QrPassResponse getQrPass(AuthenticatedUser caller, Long bookingId) {
        Booking booking = bookingRepository.findByIdWithResourceAndUser(bookingId)
                .orElseThrow(() -> new ApiErrorException(HttpStatus.NOT_FOUND, ErrorCode.NOT_FOUND, "Booking not found"));

        if (!caller.id().equals(booking.getUserId()) && !caller.isAdmin()) {
            throw new ApiErrorException(
                    HttpStatus.FORBIDDEN,
                    ErrorCode.FORBIDDEN,
                    "Only the reservation owner or ADMIN can view this QR pass"
            );
        }
        if (booking.getStatus() != BookingStatus.CONFIRMED || booking.getQrNonce() == null) {
            throw new ApiErrorException(
                    HttpStatus.CONFLICT,
                    ErrorCode.QR_PASS_UNAVAILABLE,
                    "QR pass is only available for CONFIRMED bookings"
            );
        }

        String sig = computeSignature(booking.getId(), booking.getQrNonce(), booking.getUserId(), booking.getResourceId());
        String qrToken = formatToken(booking.getId(), booking.getQrNonce(), sig);
        String manualCode = formatManualCode(sig);
        String qrSvg = renderQrSvg(qrToken, 200);

        var r = booking.getResource();
        var u = booking.getUser();
        return new QrPassResponse(
                booking.getId(),
                r.getId(),
                r.getCode(),
                r.getName(),
                r.getParent() != null ? r.getParent().getCode() : null,
                u.getId(),
                u.getFullName(),
                u.getEmail(),
                u.getRole(),
                u.getDepartment(),
                booking.getStartTime(),
                booking.getEndTime(),
                booking.getStatus(),
                qrToken,
                manualCode,
                qrSvg,
                booking.getCheckedInAt(),
                booking.getCheckedInBy()
        );
    }

    public String computeSignature(Long bookingId, UUID qrNonce, Long userId, Long resourceId) {
        String payload = bookingId + ":" + qrNonce + ":" + userId + ":" + resourceId;
        try {
            Mac mac = Mac.getInstance(HMAC_ALGO);
            mac.init(qrHmacKey);
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 32);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute QR HMAC signature", e);
        }
    }

    public String formatToken(Long bookingId, UUID qrNonce, String signature) {
        return TOKEN_VERSION + "." + bookingId + "." + qrNonce + "." + signature;
    }

    public String formatManualCode(String signature) {
        String upper = signature.substring(0, 8).toUpperCase(Locale.ROOT);
        return upper.substring(0, 4) + "-" + upper.substring(4, 8);
    }

    public Optional<ParsedQrToken> parseToken(String qrToken) {
        if (qrToken == null || qrToken.isBlank()) {
            return Optional.empty();
        }
        String[] parts = qrToken.trim().split("\\.");
        if (parts.length != 4 || !TOKEN_VERSION.equals(parts[0])) {
            return Optional.empty();
        }
        try {
            Long bookingId = Long.parseLong(parts[1]);
            UUID nonce = UUID.fromString(parts[2]);
            String sig = parts[3].toLowerCase(Locale.ROOT);
            if (sig.length() != 32 || !sig.matches("[0-9a-f]{32}")) {
                return Optional.empty();
            }
            return Optional.of(new ParsedQrToken(bookingId, nonce, sig));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public boolean verifyFullToken(Booking booking, ParsedQrToken parsed) {
        if (booking.getQrNonce() == null || !booking.getQrNonce().equals(parsed.nonce())) {
            return false;
        }
        String expected = computeSignature(booking.getId(), booking.getQrNonce(), booking.getUserId(), booking.getResourceId());
        return constantTimeEquals(expected, parsed.signature());
    }

    public boolean verifyManualCode(Booking booking, String manualCode) {
        if (booking.getQrNonce() == null || manualCode == null || manualCode.isBlank()) {
            return false;
        }
        String expected = computeSignature(booking.getId(), booking.getQrNonce(), booking.getUserId(), booking.getResourceId());
        String expectedCode = formatManualCode(expected).replace("-", "");
        String candidate = manualCode.trim().toUpperCase(Locale.ROOT).replace("-", "");
        return constantTimeEquals(expectedCode, candidate);
    }

    public String renderQrSvg(String content, int sizePx) {
        try {
            QRCodeWriter writer = new QRCodeWriter();
            Map<EncodeHintType, Object> hints = Map.of(
                    EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M,
                    EncodeHintType.MARGIN, 2
            );
            BitMatrix matrix = writer.encode(content, BarcodeFormat.QR_CODE, 0, 0, hints);
            int width = matrix.getWidth();
            int height = matrix.getHeight();
            StringBuilder path = new StringBuilder();
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    if (matrix.get(x, y)) {
                        path.append("M").append(x).append(",").append(y).append("h1v1h-1z");
                    }
                }
            }
            return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + width + " " + height
                    + "\" width=\"" + sizePx + "\" height=\"" + sizePx
                    + "\" shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"Reservation QR Pass\">"
                    + "<rect width=\"100%\" height=\"100%\" fill=\"#ffffff\"/>"
                    + "<path d=\"" + path + "\" fill=\"#000000\"/></svg>";
        } catch (WriterException e) {
            throw new IllegalStateException("Failed to generate QR code SVG", e);
        }
    }

    private SecretKeySpec deriveKey(String jwtSecret) {
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            byte[] keyBytes = sha256.digest(("CAMPUSSLOT_QR_V1:" + jwtSecret).getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(keyBytes, HMAC_ALGO);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }
}
