package app.opportunitydesk;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class VoiceNotes {
    private static final String OWN = "assistantNotes";
    private static final String CACHE = "sharedVoiceNotesCache";
    private static final String FOLDER = "sharedVoiceNotesFolder";
    private static final String DEVICE = "voiceNotesDevice";
    private static final String PREFIX = "opportunity-desk-notes-";
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final java.util.concurrent.Executor WORK = Executors.newSingleThreadExecutor();
    private static final Object LOCK = new Object();

    static String folder(Context context) {
        return DeskData.prefs(context).getString(FOLDER, "");
    }

    static void link(Context context, String uri) {
        synchronized (LOCK) {
            if (!folder(context).equals(uri)) DeskData.prefs(context).edit()
                .putString(FOLDER, uri).remove(CACHE).apply();
        }
    }

    static void save(Context context, JSONObject previous, String text) {
        synchronized (LOCK) {
            var note = new JSONObject();
            if (previous != null) {
                DeskData.put(note, "id", previous.optString("id"));
                DeskData.put(note, "updatedAt", previous.optLong("updatedAt"));
            }
            DeskData.touch(note);
            DeskData.put(note, "text", text == null ? "" : text.substring(0, Math.min(text.length(), 16_000)));
            if (text == null) DeskData.put(note, "deleted", true);
            JSONArray owned = merge(DeskData.array(context, OWN), new JSONArray().put(note));
            DeskData.prefs(context).edit().putString(OWN, owned.toString()).apply();
        }
    }

    static JSONArray visible(Context context) {
        synchronized (LOCK) {
            var rows = merge(DeskData.array(context, OWN), DeskData.array(context, CACHE));
            var result = new JSONArray();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject note = rows.optJSONObject(i);
                if (!note.optBoolean("deleted")) result.put(note);
            }
            return result;
        }
    }

    static JSONArray merge(JSONArray first, JSONArray second) {
        var byId = new HashMap<String, JSONObject>();
        for (JSONArray notes : new JSONArray[]{first, second}) {
            for (int i = 0; i < notes.length(); i++) {
                var note = notes.optJSONObject(i);
                if (note == null || note.optString("id").isEmpty()) continue;
                String id = note.optString("id");
                var previous = byId.get(id);
                if (previous == null || compare(note, previous) > 0) byId.put(id, note);
            }
        }
        var rows = new ArrayList<>(byId.values());
        rows.sort(Comparator.comparingLong((JSONObject note) -> note.optLong("updatedAt")).reversed()
            .thenComparing(note -> note.optString("id")));
        return new JSONArray(rows);
    }

    private static int compare(JSONObject first, JSONObject second) {
        int order = Long.compare(first.optLong("updatedAt"), second.optLong("updatedAt"));
        if (order == 0) order = Boolean.compare(first.optBoolean("deleted"), second.optBoolean("deleted"));
        if (order == 0) order = first.optString("text").compareTo(second.optString("text"));
        return order;
    }

    static void refresh(Context context, Consumer<Boolean> result) {
        var app = context.getApplicationContext();
        WORK.execute(() -> {
            String linked = folder(app);
            boolean success = true;
            if (!linked.isEmpty()) {
                try {
                    sync(app, linked);
                } catch (IOException | JSONException | RuntimeException error) {
                    success = false;
                }
            }
            result.accept(success);
        });
    }

    private static void sync(Context context, String linked) throws IOException, JSONException {
        SharedPreferences prefs = DeskData.prefs(context);
        String device = prefs.getString(DEVICE, "");
        if (device.isEmpty()) {
            device = UUID.randomUUID().toString();
            if (!prefs.edit().putString(DEVICE, device).commit()) throw new IOException("Could not save the device ID.");
        }
        String name = PREFIX + device + ".json";
        Uri tree = Uri.parse(linked);
        String root = DocumentsContract.getTreeDocumentId(tree);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root);
        var resolver = context.getContentResolver();
        Uri owned = null;
        JSONArray incoming = new JSONArray();
        boolean complete = true;
        try (var cursor = resolver.query(children, new String[]{Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (cursor == null) throw new IOException("Could not open the sync folder.");
            while (cursor.moveToNext()) {
                String file = cursor.getString(1);
                if (file == null || !file.matches("opportunity-desk-notes-[0-9a-fA-F-]{36}\\.json")) continue;
                Uri item = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                if (file.equals(name)) {
                    owned = item;
                } else {
                    try { incoming = merge(incoming, read(context, item)); }
                    catch (IOException | JSONException error) { complete = false; }
                }
            }
        }
        JSONArray snapshot;
        synchronized (LOCK) {
            if (!folder(context).equals(linked)) return;
            if (incoming.length() > 0) {
                var cache = merge(DeskData.array(context, CACHE), incoming);
                prefs.edit().putString(CACHE, cache.toString()).apply();
            }
            snapshot = DeskData.array(context, OWN);
        }
        if (snapshot.length() > 0 && !sameDocument(context, owned, snapshot)) {
            byte[] bytes = snapshot.toString().getBytes(StandardCharsets.UTF_8);
            if (bytes.length > MAX_BYTES) throw new IOException("Voice notes exceed the sync size limit.");
            if (owned == null) {
                Uri directory = DocumentsContract.buildDocumentUriUsingTree(tree, root);
                owned = DocumentsContract.createDocument(resolver, directory, "application/json", name);
            }
            if (owned == null) throw new IOException("The provider could not create a notes file.");
            try (var stream = resolver.openOutputStream(owned, "wt")) {
                if (stream == null) throw new IOException("The provider could not write the notes file.");
                stream.write(bytes);
            }
        }
        if (!complete) throw new IOException("Some note files are unavailable.");
    }

    private static boolean sameDocument(Context context, Uri uri, JSONArray expected) {
        if (uri == null) return false;
        try { return read(context, uri).toString().equals(expected.toString()); }
        catch (IOException | JSONException error) { return false; }
    }

    private static JSONArray read(Context context, Uri uri) throws IOException, JSONException {
        try (var stream = context.getContentResolver().openInputStream(uri)) {
            if (stream == null) throw new IOException("Could not read the notes file.");
            var bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int count; (count = stream.read(buffer)) != -1; ) {
                if (bytes.size() + count > MAX_BYTES) throw new IOException("Voice notes exceed the sync size limit.");
                bytes.write(buffer, 0, count);
            }
            JSONArray rows = new JSONArray(bytes.toString("UTF-8"));
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || !row.optString("id").matches("[0-9a-fA-F-]{36}") || row.optLong("updatedAt") < 0
                    || !(row.opt("text") instanceof String) || row.optString("text").length() > 16_000) {
                    throw new IOException("Invalid voice note.");
                }
            }
            return rows;
        }
    }
}
