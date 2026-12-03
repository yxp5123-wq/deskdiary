package app.deskdiary.android;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

final class OfficeSchedule {
    private static final LocalTime DAILY_TIME = LocalTime.of(6, 0);

    static boolean eligible(LocalDate recordingDay, Instant now, ZoneId zone) {
        return !now.isBefore(recordingDay.plusDays(1).atTime(DAILY_TIME).atZone(zone).toInstant());
    }

    static Instant nextWake(Instant now, ZoneId zone) {
        LocalDate today = now.atZone(zone).toLocalDate();
        Instant wake = today.atTime(DAILY_TIME).atZone(zone).toInstant();
        return now.isBefore(wake) ? wake : today.plusDays(1).atTime(DAILY_TIME).atZone(zone).toInstant();
    }
}
