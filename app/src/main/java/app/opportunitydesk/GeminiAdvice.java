package app.opportunitydesk;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

final class GeminiAdvice {
    static final String SECRET = "gemini";
    private static final Pattern PREFIX = Pattern.compile(
        "^\\s*(?:(?:hey\\s+)?jeevan[,\\s]+)?ask\\s+gemini\\b[\\s,:.!?]*", Pattern.CASE_INSENSITIVE);
    private static final String ENDPOINT =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.8-flash:generateContent";
    private static final String INSTRUCTIONS = "You are Jeevan’s advisory mode. Reply naturally in the user’s language, "
        + "including Hindi or Hinglish. Be concise and practical. If a name, deadline, or other important detail is "
        + "missing, ask a focused follow-up before giving a specific plan. You cannot see their screen or calendar, "
        + "browse the web, save anything, or execute actions. Never claim that you did. Do not invent deadlines or availability.";

    static String question(String prompt) {
        var match = PREFIX.matcher(prompt);
        return match.find() ? prompt.substring(match.end()).trim() : null;
    }

    static boolean validKey(String value) {
        return value.matches("[A-Za-z0-9_-]{16,256}");
    }

    static String answer(String question, String key) throws Exception {
        var connection = (HttpsURLConnection) new URL(ENDPOINT).openConnection();
        connection.setConnectTimeout(8_000);
        connection.setReadTimeout(25_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("x-goog-api-key", key);
        connection.setDoOutput(true);
        try {
            var content = new JSONObject().put("role", "user")
                .put("parts", new JSONArray().put(new JSONObject().put("text", question)));
            var payload = new JSONObject().put("contents", new JSONArray().put(content))
                .put("systemInstruction", new JSONObject().put("parts",
                    new JSONArray().put(new JSONObject().put("text", INSTRUCTIONS))))
                .put("generationConfig", new JSONObject().put("maxOutputTokens", 1500));
            byte[] data = payload.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(data.length);
            try (var output = connection.getOutputStream()) {
                output.write(data);
            }
            if (connection.getResponseCode() != 200) throw new IOException("Gemini request failed.");
            try (var input = connection.getInputStream()) {
                var body = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (body.size() + count > 256 * 1024) throw new IOException("Gemini reply is too large.");
                    body.write(buffer, 0, count);
                }
                return decode(new JSONObject(new String(body.toByteArray(), StandardCharsets.UTF_8)));
            }
        } finally {
            connection.disconnect();
        }
    }

    static String decode(JSONObject reply) throws Exception {
        var parts = reply.getJSONArray("candidates").getJSONObject(0).getJSONObject("content").getJSONArray("parts");
        var text = new StringBuilder();
        for (int i = 0; i < parts.length(); i++) {
            var part = parts.getJSONObject(i);
            if (part.optBoolean("thought") || !part.has("text")) continue;
            if (text.length() > 0) text.append('\n');
            text.append(part.getString("text"));
        }
        String result = text.toString().trim();
        if (result.isEmpty()) throw new IOException("Gemini returned no answer.");
        return result.substring(0, result.offsetByCodePoints(0, Math.min(result.codePointCount(0, result.length()), 3_000)));
    }
}
