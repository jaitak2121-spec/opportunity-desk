package app.opportunitydesk;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class Workload {
    enum Status { TODAY, THIS_WEEK, NO_SLOT, UNCHECKED, ALREADY_TRACKED }
    record Item(Planner.Request request, boolean goal, boolean work, boolean tracked) {}
    record Entry(Item item, ZonedDateTime start, Status status) {}

    static List<Entry> plan(ZonedDateTime now, List<Item> items, List<Planner.Busy> busy, Planner.Hours hours) {
        var sorted = new ArrayList<>(items);
        sorted.sort(Comparator.comparing(item -> item.request().cutoff(), Comparator.nullsLast(Comparator.naturalOrder())));
        var occupied = busy == null ? null : new ArrayList<>(busy);
        var entries = new ArrayList<Entry>();
        for (var item : sorted) {
            var request = item.request();
            if (item.tracked()) {
                entries.add(new Entry(item, null, Status.ALREADY_TRACKED));
                continue;
            }
            if (request.cutoff() != null && !request.cutoff().isAfter(now.toInstant())) {
                entries.add(new Entry(item, null, Status.NO_SLOT));
                continue;
            }
            if (occupied == null) {
                entries.add(new Entry(item, null, Status.UNCHECKED));
                continue;
            }
            var start = Planner.firstSlotBefore(now, request.cutoff(), request.step().minutes(), occupied, hours);
            if (start == null) {
                entries.add(new Entry(item, null, Status.NO_SLOT));
            } else {
                Instant end = start.plusMinutes(request.step().minutes()).toInstant();
                occupied.add(new Planner.Busy(start.toInstant(), end));
                entries.add(new Entry(item, start, start.toLocalDate().equals(now.toLocalDate()) ? Status.TODAY : Status.THIS_WEEK));
            }
        }
        return entries;
    }

    static boolean command(String text) {
        return AssistantCommand.normalized(text).replaceFirst("।$", "").matches(
            "manage my work|show (?:my )?workload|what should i tackle next|काम का प्लान दिखाओ|kaam ka plan dikhao");
    }
}
