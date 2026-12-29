package com.campusslot.common;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

/** Campus operating-hours rules (default 09:00-18:00 in the campus time zone). */
@Component
public class CampusCalendar {

    public record Window(Instant start, Instant end) {}

    private final ZoneId zone;
    private final LocalTime open;
    private final LocalTime close;
    private final Clock clock;

    public CampusCalendar(ZoneId campusZoneId, CampusSlotProperties properties, Clock clock) {
        this.zone = campusZoneId;
        this.open = LocalTime.parse(properties.operatingHours().open());
        this.close = LocalTime.parse(properties.operatingHours().close());
        this.clock = clock;
    }

    public ZoneId zone() {
        return zone;
    }

    public Instant openOn(LocalDate date) {
        return date.atTime(open).atZone(zone).toInstant();
    }

    public Instant closeOn(LocalDate date) {
        return date.atTime(close).atZone(zone).toInstant();
    }

    public String openLabel() {
        return open.toString();
    }

    public String closeLabel() {
        return close.toString();
    }

    /** Both ends must fall on the same campus day inside [open, close]. */
    public void assertWithinOperatingHours(Instant start, Instant end) {
        ZonedDateTime s = start.atZone(zone);
        ZonedDateTime e = end.atZone(zone);
        boolean sameDay = s.toLocalDate().equals(e.toLocalDate());
        boolean inside = !s.toLocalTime().isBefore(open) && !e.toLocalTime().isAfter(close)
                && !(e.toLocalTime().equals(LocalTime.MIDNIGHT));
        if (!sameDay || !inside) {
            throw new ApiErrorException(
                    HttpStatus.BAD_REQUEST,
                    ErrorCode.OUTSIDE_OPERATING_HOURS,
                    "Bookings must start and end on the same day between " + open + " and " + close
                            + " (" + zone.getId() + ")"
            );
        }
    }

    public boolean isWithinOperatingHours(Instant start, Instant end) {
        try {
            assertWithinOperatingHours(start, end);
            return true;
        } catch (ApiErrorException ex) {
            return false;
        }
    }

    /** Next valid one-hour window at or after now (today if it still fits, otherwise tomorrow at opening). */
    public Window defaultWindow() {
        Instant now = clock.instant();
        LocalDate today = now.atZone(zone).toLocalDate();
        Instant start = now.truncatedTo(ChronoUnit.MINUTES);
        Instant todayOpen = openOn(today);
        if (start.isBefore(todayOpen)) {
            start = todayOpen;
        }
        Instant end = start.plus(Duration.ofHours(1));
        if (end.isAfter(closeOn(today))) {
            start = openOn(today.plusDays(1));
            end = start.plus(Duration.ofHours(1));
        }
        return new Window(start, end);
    }
}
