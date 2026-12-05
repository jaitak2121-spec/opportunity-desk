package app.opportunitydesk;

import android.content.Context;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

final class ResearchClient {
    record Config(String endpoint, String token) {}
    record Citation(int start, int end, String url, String title) {}
    record Section(String text, List<Citation> citations) {}
    record Answer(List<Section> sections, boolean partial, int prepMinutes, java.time.Instant cutoff) {
        String plainText() {
            var body = new StringBuilder();
            for (Section section : sections) {
                if (body.length() > 0) body.append("\n\n");
                body.append(section.text());
            }
            return body.toString();
        }
    }

    private static final String ALIAS = "opportunity-desk.research-token";

    static boolean validEndpoint(String value) {
        try {
            var uri = new java.net.URI(value);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                && uri.getFragment() == null && uri.getQuery() == null && "/research".equals(uri.getPath());
        } catch (java.net.URISyntaxException error) {
            return false;
        }
    }

    static void save(Context context, Config config) throws Exception {
        var edit = DeskData.prefs(context).edit().putString("researchEndpoint", config.endpoint());
        storeSecret(edit, "research", config.token());
        edit.apply();
    }

    static Config load(Context context) throws Exception {
        String endpoint = DeskData.prefs(context).getString("researchEndpoint", "");
        return endpoint.isEmpty() ? null : new Config(endpoint, loadSecret(context, "research"));
    }

    static void clear(Context context) {
        DeskData.prefs(context).edit().remove("researchEndpoint").remove("researchIv").remove("researchToken").apply();
    }

    static void storeSecret(android.content.SharedPreferences.Editor edit, String prefix, String secret) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] encrypted = cipher.doFinal(secret.getBytes(StandardCharsets.UTF_8));
        edit.putString(prefix + "Iv", Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
            .putString(prefix + "Token", Base64.encodeToString(encrypted, Base64.NO_WRAP));
    }

    static String loadSecret(Context context, String prefix) throws Exception {
        var prefs = DeskData.prefs(context);
        String encrypted = prefs.getString(prefix + "Token", "");
        if (encrypted.isEmpty()) return "";
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] iv = Base64.decode(prefs.getString(prefix + "Iv", ""), Base64.NO_WRAP);
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
        byte[] secret = cipher.doFinal(Base64.decode(encrypted, Base64.NO_WRAP));
        return new String(secret, StandardCharsets.UTF_8);
    }

    private static SecretKey key() throws Exception {
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        var existing = store.getKey(ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        var generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    static Answer search(Config config, String question, String context) throws Exception {
        if (!validEndpoint(config.endpoint())) throw new IOException("Enter a valid HTTPS research endpoint.");
        var connection = (HttpsURLConnection) new URL(config.endpoint()).openConnection();
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(80_000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("Authorization", "Bearer " + config.token());
        connection.setDoOutput(true);
        try {
            var payload = new JSONObject().put("question", question).put("context", context);
            byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(bytes.length);
            try (var output = connection.getOutputStream()) { output.write(bytes); }
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) throw new IOException("Use the final /research URL, without a redirect.");
            try (var input = status == 200 ? connection.getInputStream() : connection.getErrorStream()) {
                if (input == null) throw new IOException("Research server returned HTTP " + status + ".");
                var output = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                int read;
                while ((read = input.read(chunk)) != -1) {
                    if (output.size() + read > 256 * 1024) throw new IOException("The research answer is too large.");
                    output.write(chunk, 0, read);
                }
                var reply = new JSONObject(new String(output.toByteArray(), StandardCharsets.UTF_8));
                if (status != 200) throw new IOException(reply.optString("error", "Research request failed."));
                return parse(reply);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static Answer parse(JSONObject reply) throws Exception {
        var sections = new ArrayList<Section>();
        var raw = reply.getJSONArray("sections");
        for (int i = 0; i < raw.length(); i++) {
            var part = raw.getJSONObject(i);
            String text = part.getString("text");
            var citations = new ArrayList<Citation>();
            var links = part.getJSONArray("citations");
            for (int j = 0; j < links.length(); j++) {
                var link = links.getJSONObject(j);
                String url = link.getString("url");
                Uri uri = Uri.parse(url);
                if (!("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null) continue;
                int start = link.getInt("start");
                int end = link.getInt("end");
                if (start >= 0 && end > start && end <= text.codePointCount(0, text.length())) {
                    citations.add(new Citation(text.offsetByCodePoints(0, start), text.offsetByCodePoints(0, end),
                        url, link.optString("title", uri.getHost())));
                }
            }
            sections.add(new Section(text, citations));
        }
        if (sections.stream().allMatch(section -> section.citations().isEmpty())) throw new IOException("No usable sources were returned.");
        java.time.Instant cutoff;
        try {
            cutoff = java.time.OffsetDateTime.parse(reply.optString("cutoff")).toInstant();
        } catch (java.time.DateTimeException error) {
            cutoff = null;
        }
        int estimate = reply.optInt("prepMinutes");
        return new Answer(sections, reply.optBoolean("partial"), estimate >= 1 && estimate <= 720 ? estimate : 0, cutoff);
    }
}
