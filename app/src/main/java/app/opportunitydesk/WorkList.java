package app.opportunitydesk;

import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class WorkList {
    private static final Pattern CAPTURE = Pattern.compile(
        "^(?:write down my tasks|add(?: to)? my work list|मेरे काम लिखो|मेरी लिस्ट में जोड़ो|(?:ये|यह) लिस्ट में डाल दो"
            + "|(?:ye|yeh) list (?:mein|me) daal do|mere kaam likho|आज मुझे|aaj mujhe)(?:\\s*[:;,।-]\\s*|\\s+)(.+)$",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ADD_SUFFIX = Pattern.compile(
        "^(.+?)[,।]?\\s+(?:(?:ये|यह|इसे) लिस्ट में डाल दो|(?:ye|yeh|ise) list (?:mein|me) daal do)[.!?।]*$",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    static boolean hindi(String text) { return text.matches("(?s).*\\p{IsDevanagari}.*"); }

    static boolean show(String text) {
        return text.trim().toLowerCase(Locale.ROOT).replaceFirst("[.!?।]+$", "")
            .matches("show (?:my )?(?:tasks|work list)|मेरे काम दिखाओ|मेरी लिस्ट दिखाओ|मेरी लिस्ट खोलो|meri list (?:dikhao|kholo)|mere kaam dikhao");
    }

    private static final Pattern PLAN_PREFIX = Pattern.compile(
        "(?is)^(?:plan this|turn this into a plan|ये प्लान बना दो|ye plan bana do)(?:\\s*[:;,।-]\\s*|\\s+)");

    static String planDraft(String text) {
        return planDraft(text, false);
    }

    static String planDraft(String text, boolean continuing) {
        var prefix = PLAN_PREFIX.matcher(AssistantCommand.withoutGreeting(text));
        if (!prefix.find() && !continuing) return "";
        return Arrays.stream(prefix.replaceFirst("").split(
            "(?i)[\\n;।]+|(?<=[.!?])\\s+(?:(?:and then|then|after that|aur phir|phir)\\s+)?|[, ]+\\b(?:and then|then|after that|aur phir|phir)\\s+|\\s+(?:और फिर|फिर)\\s+"))
            .map(line -> line.trim().replaceFirst("^[, .!?:]+|[.!?।]+$", ""))
            .filter(line -> !line.isEmpty()).limit(30).collect(Collectors.joining("\n"));
    }

    static boolean startPlan(String text) {
        return AssistantCommand.normalized(text).replaceFirst("।$", "").matches(
            "plan this|turn this into a plan|ये प्लान बना दो|ye plan bana do");
    }

    static java.util.List<String> lines(String text) {
        return Arrays.stream(text.split("\\R")).map(String::trim).filter(line -> !line.isEmpty())
            .distinct().collect(Collectors.toList());
    }

    static String itemId(String task) {
        return java.util.UUID.nameUUIDFromBytes(("work-list:" + task).getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    static String draft(String text) {
        String request = AssistantCommand.withoutGreeting(text);
        var suffix = ADD_SUFFIX.matcher(request);
        boolean hasSuffix = suffix.matches();
        if (hasSuffix) request = suffix.group(1);
        var prefix = CAPTURE.matcher(request);
        if (prefix.matches()) request = prefix.group(1);
        else if (!hasSuffix) return "";
        return Arrays.stream(request.split("(?i)[\\n,;।]+|\\s+(?:और फिर|और|फिर|aur phir|aur|phir|and then|then)\\s+"))
            .map(step -> step.trim().replaceFirst("[.!?।]+$", "")).filter(step -> !step.isEmpty()).limit(30)
            .collect(Collectors.joining("\n"));
    }
}
