package app.opportunitydesk;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;

public final class PlannerSmoke {
    public static void main(String[] arguments) {
        var now = ZonedDateTime.parse("2026-11-30T09:00:30+05:30[Asia/Kolkata]");
        var start = now.toLocalDate().atTime(9, 30).atZone(now.getZone());
        var busy = List.of(new Planner.Busy(now.toInstant(), start.toInstant()));
        var step = new Planner.Step("Draft the application", 20);
        var requests = List.of(
            new Planner.Request("first", "First", step, start.plusMinutes(20).toInstant()),
            new Planner.Request("second", "Second", step, start.plusMinutes(30).toInstant()),
            new Planner.Request("goal", "Goal", step, null));
        var plan = Planner.week(now, requests, busy);
        check(start.equals(plan.get(0).start()), "cutoff equality or busy interval");
        check(plan.get(1).start() == null, "overlapping task crossed its cutoff");
        check(start.plusMinutes(30).equals(plan.get(2).start()), "work blocks overlap");
        check(Planner.firstSlotBefore(now, Instant.EPOCH, 20, busy) == null, "past cutoff offered");
        check(Planner.fit(step, 30, 2).minutes() == 15, "low-energy step does not fit");
        check(Planner.fit(step, 10, 4).minutes() == 10, "short window does not fit");
        var prep = AssistantCommand.parse("I have twenty minutes and low energy.");
        check(prep.kind() == AssistantCommand.Kind.NEXT && prep.minutes() == 20 && prep.energy() == 2, "spoken prep request");
        var checkIn = AssistantCommand.parse("Log mood three energy two");
        check(checkIn.kind() == AssistantCommand.Kind.CHECK_IN && checkIn.mood() == 3 && checkIn.energy() == 2, "spoken check-in");
        check(AssistantCommand.parse("What’s due?").kind() == AssistantCommand.Kind.DEADLINES, "nearest deadline request");
        check(AssistantCommand.parse("Plan my week").kind() == AssistantCommand.Kind.WEEK, "weekly plan request");
        check(AssistantCommand.parse("Connect to my laptop").kind() == AssistantCommand.Kind.REMOTE, "explicit remote laptop request");
        check(AssistantCommand.parse("What is due on my laptop?").kind() == AssistantCommand.Kind.DEADLINES, "mentioning laptop does not trigger remote access");
        check(AssistantCommand.noteText("Remember this: test my pitch").equals("test my pitch"), "explicit note capture");
        check(AssistantCommand.savePrevious("Save that."), "save previous answer");
        check(AssistantCommand.noteText("I think I might remember this").isEmpty(), "casual speech is not a note");
        check(AssistantCommand.research("Research the hackathon eligibility"), "explicit research");
        check(!AssistantCommand.research("Read my private notes"), "unsupported text does not go to research");
        System.out.println("Planner and assistant checks passed.");
    }

    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
