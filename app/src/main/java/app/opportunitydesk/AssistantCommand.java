package app.opportunitydesk;

import java.util.Locale;
import java.util.regex.Pattern;

record AssistantCommand(Kind kind, int minutes, int mood, int energy) {
    enum Kind { TODAY, NEXT, DEADLINES, WEEK, REVIEW, RADAR, CHECK_IN, REMOTE, COMPARE, RESCUE, PREFERENCES, HELP }
    private static final Pattern MINUTES = Pattern.compile("\\b(\\d{1,3}|five|ten|fifteen|twenty[- ]five|twenty|thirty|forty[- ]five|forty|sixty)\\s*min(?:ute)?s?\\b");
    private static final Pattern MOOD = Pattern.compile("\\bmood(?:\\s+is)?\\s+([1-5]|one|two|three|four|five)\\b");
    private static final Pattern ENERGY = Pattern.compile("\\benergy(?:\\s+is)?\\s+([1-5]|one|two|three|four|five)\\b");
    private static final Pattern NOTE = Pattern.compile("(?is)^(?:remember(?: this)?|save (?:a )?note|note this)(?:\\s*[:;,]\\s*|\\s+)(.*)$");
    private static final Pattern GOAL = Pattern.compile("(?is)^(?:set|add|create) (?:a |my )?goal(?:\\s*:\\s*|\\s+to\\s+)(.+)$");
    private static final Pattern GREETING = Pattern.compile("(?i)^hey[, ]+bro(?:[,.:!? ]+|$)");

    static String withoutGreeting(String input) {
        return GREETING.matcher(input.trim()).replaceFirst("");
    }

    static String noteText(String words) {
        var match = NOTE.matcher(words.trim());
        return match.matches() ? match.group(1).trim() : "";
    }

    static String goalText(String words) {
        var match = GOAL.matcher(withoutGreeting(words));
        return match.matches() ? match.group(1).trim() : "";
    }

    static boolean savePrevious(String words) {
        return words.trim().toLowerCase(Locale.ROOT).replaceFirst("[.!?]+$", "")
            .matches("save (?:that|this)(?: as a note)?|remember (?:that|this)");
    }

    static boolean research(String words) {
        return words.trim().toLowerCase(Locale.ROOT)
            .matches("(?s)^(?:research|look up|search(?: the web)?(?: for)?|browse(?: the web)?(?: for)?|verify|check eligibility for|follow up(?: on)?)\\b.*");
    }

    static AssistantCommand parse(String input) {
        String text = withoutGreeting(input).toLowerCase(Locale.ROOT).replace('’', '\'');
        int minutes = number(MINUTES, text);
        if (minutes == 0 && (text.contains("one hour") || text.contains("an hour") || text.contains("1 hour"))) minutes = 60;
        int mood = number(MOOD, text);
        int energy = number(ENERGY, text);
        Kind kind;
        if (text.contains("deadline rescue") || text.contains("missed") && (text.contains("prep") || text.contains("session"))
            || text.contains("rescue my plan")) kind = Kind.RESCUE;
        else if ((text.contains("compare") || text.contains("which") || text.contains("pick"))
            && (text.contains("opportunit") || text.contains("hackathon") || text.contains("internship") || text.contains("scholarship"))) kind = Kind.COMPARE;
        else if (text.contains("my preferences") || text.contains("assistant preferences")) kind = Kind.PREFERENCES;
        else if (text.contains("remote laptop") || text.contains("remote desktop") ||
            (text.contains("laptop") && (text.contains("connect") || text.contains("control")))) kind = Kind.REMOTE;
        else if (text.contains("check-in") || text.contains("check in") || text.contains("log mood") || mood > 0) kind = Kind.CHECK_IN;
        else if (text.contains("review") || text.contains("how am i doing") || text.contains("progress")) kind = Kind.REVIEW;
        else if (text.contains("deadline") || text.contains("due") || text.contains("registration")) kind = Kind.DEADLINES;
        else if (text.trim().replaceFirst("[.!?]+$", "").matches(
            "plan (?:my day|today)|daily (?:plan|brief|briefing)|(?:give me |show me )?my (?:daily (?:plan|brief|briefing)|plan for today)|what should i do today|what(?:'s| is) on my schedule today")) kind = Kind.TODAY;
        else if (text.contains("week") || text.contains("schedule")) kind = Kind.WEEK;
        else if (text.contains("radar") || text.contains("new opportunities") || text.contains("source")) kind = Kind.RADAR;
        else if (minutes > 0 || text.contains("prep") || text.contains("next") || text.contains("today") ||
            text.contains("what should") || text.contains("what can") || text.contains("right now")) kind = Kind.NEXT;
        else kind = Kind.HELP;
        if (energy == 0) {
            if (text.contains("low energy") || text.contains("tired") || text.contains("exhausted")) energy = 2;
            else if (text.contains("high energy")) energy = 5;
        }
        return new AssistantCommand(kind, minutes == 0 ? 0 : Math.max(5, Math.min(120, minutes)), mood, energy);
    }

    private static int number(Pattern pattern, String text) {
        var match = pattern.matcher(text);
        if (!match.find()) return 0;
        String number = match.group(1).replace('-', ' ');
        return switch (number) {
            case "one" -> 1;
            case "two" -> 2;
            case "three" -> 3;
            case "four" -> 4;
            case "five" -> 5;
            case "ten" -> 10;
            case "fifteen" -> 15;
            case "twenty" -> 20;
            case "twenty five" -> 25;
            case "thirty" -> 30;
            case "forty" -> 40;
            case "forty five" -> 45;
            case "sixty" -> 60;
            default -> Integer.parseInt(number);
        };
    }
}
