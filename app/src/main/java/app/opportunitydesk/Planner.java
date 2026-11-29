package app.opportunitydesk;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;

final class Planner {
    record Busy(Instant start, Instant end) {}
    record Step(String label, int minutes) {}
    record Request(String id, String title, Step step, Instant cutoff) {}
    record Block(Request request, ZonedDateTime start) {}
    record Hours(boolean weeknightsBusy, boolean weekendsBusy) {
        static final Hours DEFAULT = new Hours(false, false);
        java.time.LocalTime close(LocalDate day) {
            boolean weekend = day.getDayOfWeek().getValue() >= 6;
            if (weekend && weekendsBusy) return java.time.LocalTime.of(9, 0);
            return java.time.LocalTime.of(!weekend && weeknightsBusy ? 17 : 21, 0);
        }
    }

    static List<Step> steps(String type) {
        return switch (type) {
            case "Hackathon" -> Arrays.asList(new Step("Check rules and eligibility", 15),
                new Step("Choose a project idea and team setup", 25), new Step("Draft the application", 30),
                new Step("Review and submit the application", 15));
            case "Internship", "Scholarship" -> Arrays.asList(new Step("Check requirements and eligibility", 15),
                new Step("Gather your supporting materials", 25), new Step("Draft your application answers", 40),
                new Step("Review and submit the application", 15));
            default -> Arrays.asList(new Step("Read the details and confirm the deadline", 15),
                new Step("Gather what you need to apply", 25), new Step("Complete the application", 30),
                new Step("Review and submit", 15));
        };
    }

    static Step fit(Step next, int minutes, int energy) {
        int time = Math.max(5, Math.min(minutes, energy <= 2 ? 15 : minutes));
        if (next.minutes() <= time) return next;
        return new Step("Start with a rough pass: " + next.label(), time);
    }

    static ZonedDateTime firstSlotBefore(ZonedDateTime now, Instant cutoff, int minutes, List<Busy> busy) {
        return firstSlotBefore(now, cutoff, minutes, busy, Hours.DEFAULT);
    }

    static ZonedDateTime firstSlotBefore(ZonedDateTime now, Instant cutoff, int minutes, List<Busy> busy, Hours hours) {
        ZonedDateTime start = now.withSecond(0).withNano(0);
        start = start.minusMinutes(start.getMinute() % 15);
        if (start.isBefore(now)) start = start.plusMinutes(15);
        for (int day = 0; day < 7; day++) {
            LocalDate date = now.toLocalDate().plusDays(day);
            ZonedDateTime cursor = date.atTime(9, 0).atZone(now.getZone());
            ZonedDateTime close = date.atTime(hours.close(date)).atZone(now.getZone());
            if (cursor.isBefore(start)) cursor = start;
            while (!cursor.plusMinutes(minutes).isAfter(close)) {
                Instant from = cursor.toInstant();
                Instant to = cursor.plusMinutes(minutes).toInstant();
                if (cutoff != null && to.isAfter(cutoff)) return null;
                if (busy.stream().noneMatch(event -> event.start().isBefore(to) && event.end().isAfter(from))) {
                    return cursor;
                }
                cursor = cursor.plusMinutes(15);
            }
        }
        return null;
    }

    static List<Block> week(ZonedDateTime now, List<Request> requests, List<Busy> calendar) {
        return week(now, requests, calendar, Hours.DEFAULT);
    }

    static List<Block> week(ZonedDateTime now, List<Request> requests, List<Busy> calendar, Hours hours) {
        return schedule(now, requests, calendar, hours, null);
    }

    static List<Block> today(ZonedDateTime now, List<Request> requests, List<Busy> calendar, Hours hours) {
        Instant close = now.toLocalDate().atTime(hours.close(now.toLocalDate())).atZone(now.getZone()).toInstant();
        return schedule(now, requests, calendar, hours, close);
    }

    static List<ZonedDateTime> alternatives(ZonedDateTime now, Instant cutoff, int minutes, List<Busy> busy, Hours hours) {
        var occupied = new java.util.ArrayList<>(busy);
        var slots = new java.util.ArrayList<ZonedDateTime>();
        for (int i = 0; i < 2; i++) {
            var start = firstSlotBefore(now, cutoff, minutes, occupied, hours);
            if (start == null) break;
            slots.add(start);
            occupied.add(new Busy(start.toInstant(), start.plusMinutes(minutes).toInstant()));
        }
        return slots;
    }

    private static List<Block> schedule(ZonedDateTime now, List<Request> requests, List<Busy> calendar, Hours hours,
                                         Instant horizon) {
        var occupied = new java.util.ArrayList<>(calendar);
        var blocks = new java.util.ArrayList<Block>();
        for (Request request : requests) {
            int minutes = request.step().minutes();
            Instant cutoff = request.cutoff();
            if (horizon != null && (cutoff == null || horizon.isBefore(cutoff))) cutoff = horizon;
            ZonedDateTime start = firstSlotBefore(now, cutoff, minutes, occupied, hours);
            blocks.add(new Block(request, start));
            if (start != null) occupied.add(new Busy(start.toInstant(), start.plusMinutes(minutes).toInstant()));
        }
        return blocks;
    }
}
