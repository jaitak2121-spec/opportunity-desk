package app.opportunitydesk;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class OpportunityAdvice {
    enum Eligibility { UNKNOWN, ELIGIBLE, INELIGIBLE }
    enum Fit { FITS, TOO_TIGHT, CONFLICT, UNCHECKED, UNKNOWN_CUTOFF }
    enum RescueKind { COMPLETE, CHECK, PASS, FULL, RESCHEDULE, SHORTEN }
    record Task(int index, Planner.Step step) {}
    record Slot(Task task, ZonedDateTime start) {
        Instant end() { return start.plusMinutes(task.step().minutes()).toInstant(); }
    }
    record Candidate(String id, String title, Eligibility eligibility, List<String> matches, Instant cutoff,
                     boolean datePassed, boolean dateUnconfirmed, boolean sourceChecked,
                     Planner.Busy event, boolean eventUnconfirmed, List<Task> remaining, boolean committed) {}
    record Ranking(Candidate candidate, Fit fit, int minutes, int score) {
        boolean blocked() { return candidate.eligibility() == Eligibility.INELIGIBLE || candidate.datePassed()
            || fit == Fit.CONFLICT; }
        boolean tentative() { return candidate.eligibility() != Eligibility.ELIGIBLE || !candidate.sourceChecked()
            || candidate.dateUnconfirmed() || candidate.eventUnconfirmed() || fit != Fit.FITS; }
    }
    record Rescue(RescueKind kind, List<Slot> slots) {}
    record PreferenceChange(Boolean weeknightsBusy, Boolean weekendsBusy, String topic) {}

    private static final Pattern PRACTICE = Pattern.compile(
        "(?i)^(?:i want to (?:practice|practise|focus on)|i want more opportunities where i can (?:practice|practise)|i prefer)\\s+(.{2,80})[.!]?$");
    private static final String[] STOP = {"about", "around", "build", "draft", "first", "finish", "from", "have",
        "improve", "learn", "practice", "prepare", "project", "resume", "start", "that", "this", "with", "work", "write"};

    static PreferenceChange preference(String input) {
        String text = input.trim().toLowerCase(Locale.ROOT).replace('’', '\'').replaceFirst("[.!]+$", "");
        return switch (text) {
            case "weeknights are busy", "my weeknights are busy", "i'm busy on weeknights", "avoid weeknights" ->
                new PreferenceChange(true, null, "");
            case "weeknights work for me", "weeknights are free" -> new PreferenceChange(false, null, "");
            case "weekends are busy", "my weekends are busy", "avoid weekends" -> new PreferenceChange(null, true, "");
            case "weekends work for me", "weekends are free" -> new PreferenceChange(null, false, "");
            default -> {
                var match = PRACTICE.matcher(input.trim().replaceFirst("[.!]+$", ""));
                yield match.matches() ? new PreferenceChange(null, null, match.group(1).trim()) : null;
            }
        };
    }

    static List<String> matches(String listing, String topics, String goal) {
        var hits = new LinkedHashSet<String>();
        var words = words(listing);
        for (String topic : topics.split("[,\\n]")) {
            String label = topic.trim();
            var topicWords = words(label);
            if (!topicWords.isEmpty() && words.containsAll(topicWords)) hits.add(label);
        }
        for (String goalWord : goal.split("[^\\p{L}\\p{N}]+")) {
            String word = normalize(goalWord);
            if (word.length() >= 4 && !java.util.Arrays.asList(STOP).contains(word) && words.contains(word)) {
                hits.add(goalWord.toLowerCase(Locale.ROOT));
            }
            if (hits.size() >= 4) break;
        }
        return new ArrayList<>(hits);
    }

    private static java.util.Set<String> words(String content) {
        var words = new LinkedHashSet<String>();
        for (String part : content.split("[^\\p{L}\\p{N}]+")) {
            if (!part.isEmpty()) words.add(normalize(part));
        }
        return words;
    }

    private static String normalize(String word) {
        return word.toLowerCase(Locale.ROOT).replaceFirst("(?<=.{4})(?:ing|es|s)$", "");
    }

    static List<Ranking> rank(List<Candidate> candidates, ZonedDateTime now, List<Planner.Busy> busy, Planner.Hours hours) {
        var ranks = new ArrayList<Ranking>();
        for (Candidate item : candidates) {
            Fit fit = fit(item, now, busy, hours);
            int minutes = minutes(item.remaining());
            int score = (item.eligibility() == Eligibility.ELIGIBLE ? 12 : 0)
                + Math.min(3, item.matches().size()) * 5 + (item.committed() ? 2 : 0)
                + (item.sourceChecked() ? 4 : 0)
                + (fit == Fit.FITS ? 22 : fit == Fit.TOO_TIGHT ? -12 : 0)
                - Math.min(8, minutes / 30);
            ranks.add(new Ranking(item, fit, minutes, score));
        }
        ranks.sort(Comparator.comparing(Ranking::blocked).thenComparing(rank -> rank.fit() == Fit.TOO_TIGHT)
            .thenComparing(Ranking::tentative)
            .thenComparing(Comparator.comparingInt(Ranking::score).reversed())
            .thenComparing(rank -> rank.candidate().title(), String.CASE_INSENSITIVE_ORDER));
        return ranks;
    }

    private static Fit fit(Candidate item, ZonedDateTime now, List<Planner.Busy> busy, Planner.Hours hours) {
        if (busy == null) return Fit.UNCHECKED;
        if (conflicts(item.event(), busy) || eventOutsideHours(item.event(), now, hours)) return Fit.CONFLICT;
        if (item.cutoff() == null && !item.remaining().isEmpty()) return Fit.UNKNOWN_CUTOFF;
        if (!item.remaining().isEmpty() && schedule(item.remaining(), now, item.cutoff(), busy, hours).isEmpty()) return Fit.TOO_TIGHT;
        return Fit.FITS;
    }

    static Rescue rescue(Candidate item, ZonedDateTime now, List<Planner.Busy> busy, Planner.Hours hours, boolean missed) {
        if (item.datePassed() || item.eligibility() == Eligibility.INELIGIBLE) return new Rescue(RescueKind.PASS, java.util.Collections.emptyList());
        if (item.remaining().isEmpty()) return new Rescue(RescueKind.COMPLETE, java.util.Collections.emptyList());
        if (busy == null || item.cutoff() == null || (item.dateUnconfirmed() && !item.cutoff().isAfter(now.toInstant()))) {
            return new Rescue(RescueKind.CHECK, java.util.Collections.emptyList());
        }
        if (conflicts(item.event(), busy) || eventOutsideHours(item.event(), now, hours)) return new Rescue(RescueKind.PASS, java.util.Collections.emptyList());
        List<Slot> full = schedule(item.remaining(), now, item.cutoff(), busy, hours);
        if (!full.isEmpty()) return new Rescue(missed ? RescueKind.RESCHEDULE : RescueKind.FULL, full);
        // Keep every required checklist step, even when time is tight.
        var smaller = new ArrayList<Task>();
        for (Task task : item.remaining()) {
            var step = task.step();
            int minutes = Math.min(step.minutes(), task.index() == 0 || task.index() == 3 ? 10 : 15);
            smaller.add(new Task(task.index(), new Planner.Step(step.label(), minutes)));
        }
        List<Slot> shortPlan = schedule(smaller, now, item.cutoff(), busy, hours);
        if (!shortPlan.isEmpty()) return new Rescue(RescueKind.SHORTEN, shortPlan);
        boolean beyondObservedWindow = item.cutoff().isAfter(now.toLocalDate().plusDays(7).atStartOfDay(now.getZone()).toInstant());
        return new Rescue(beyondObservedWindow ? RescueKind.CHECK : RescueKind.PASS, java.util.Collections.emptyList());
    }

    private static boolean conflicts(Planner.Busy event, List<Planner.Busy> busy) {
        return event != null && busy.stream().anyMatch(block -> block.start().isBefore(event.end()) && block.end().isAfter(event.start()));
    }

    private static boolean eventOutsideHours(Planner.Busy event, ZonedDateTime now, Planner.Hours hours) {
        if (event == null || hours.equals(Planner.Hours.DEFAULT)) return false;
        var start = event.start().atZone(now.getZone());
        var end = event.end().atZone(now.getZone());
        for (var day = start.toLocalDate(); !day.isAfter(end.toLocalDate()); day = day.plusDays(1)) {
            var close = day.getDayOfWeek().getValue() >= 6 && hours.weekendsBusy()
                ? day.atStartOfDay(now.getZone()) : day.atTime(hours.close(day)).atZone(now.getZone());
            var dayEnd = day.plusDays(1).atStartOfDay(now.getZone());
            if (event.start().isBefore(dayEnd.toInstant()) && event.end().isAfter(close.toInstant())
                && !hours.close(day).equals(java.time.LocalTime.of(21, 0))) return true;
        }
        return false;
    }

    static int minutes(List<Task> tasks) {
        return tasks.stream().mapToInt(task -> task.step().minutes()).sum();
    }

    private static List<Slot> schedule(List<Task> tasks, ZonedDateTime now, Instant cutoff,
                                       List<Planner.Busy> calendar, Planner.Hours hours) {
        var slots = new ArrayList<Slot>();
        var occupied = new ArrayList<>(calendar);
        ZonedDateTime cursor = now;
        Instant horizon = now.toLocalDate().plusDays(7).atStartOfDay(now.getZone()).toInstant();
        Instant limit = cutoff == null || cutoff.isAfter(horizon) ? horizon : cutoff;
        for (Task task : tasks) {
            var start = Planner.firstSlotBefore(cursor, limit, task.step().minutes(), occupied, hours);
            if (start == null) return java.util.Collections.emptyList();
            var slot = new Slot(task, start);
            slots.add(slot);
            occupied.add(new Planner.Busy(start.toInstant(), slot.end()));
            cursor = slot.end().atZone(now.getZone());
        }
        return slots;
    }
}
