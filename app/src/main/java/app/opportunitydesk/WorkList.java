package app.opportunitydesk;

import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class WorkList {
    private static final Pattern CAPTURE = Pattern.compile(
        "^(?:write down my tasks|add(?: to)? my work list|मेरे काम लिखो|मेरी लिस्ट में जोड़ो|आज मुझे)\\s*[:;,।-]?\\s+(.+)$",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    static boolean hindi(String text) { return text.matches("(?s).*\\p{IsDevanagari}.*"); }

    static boolean show(String text) {
        return text.trim().toLowerCase(Locale.ROOT).replaceFirst("[.!?।]+$", "")
            .matches("show (?:my )?(?:tasks|work list)|मेरे काम दिखाओ|मेरी लिस्ट दिखाओ");
    }

    static String draft(String text) {
        var match = CAPTURE.matcher(AssistantCommand.withoutGreeting(text));
        if (!match.matches()) return "";
        return Arrays.stream(match.group(1).split("[\\n,;।]+|\\s+(?:और फिर|और|फिर|and then|then)\\s+"))
            .map(step -> step.trim().replaceFirst("[.!?।]+$", "")).filter(step -> !step.isEmpty()).limit(30)
            .collect(Collectors.joining("\n"));
    }
}
