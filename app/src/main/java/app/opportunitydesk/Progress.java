package app.opportunitydesk;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;

final class Progress {
    record Period(LocalDate start, ZoneId zone, boolean weekly) {
        long from() { return start.atStartOfDay(zone).toInstant().toEpochMilli(); }
        long until() { return start.plusDays(weekly ? 7 : 1).atStartOfDay(zone).toInstant().toEpochMilli(); }
        boolean contains(long stamp) { return stamp >= from() && stamp < until(); }
        String id() { return (weekly ? "week-" : "day-") + start; }
    }

    static Period period(LocalDate date, ZoneId zone, boolean weekly) {
        return new Period(weekly ? date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) : date, zone, weekly);
    }

    static int percent(long actualSeconds, int targetMinutes) {
        return (int) Math.min(9999, Math.round(100.0 * actualSeconds / (60 * targetMinutes)));
    }
}
