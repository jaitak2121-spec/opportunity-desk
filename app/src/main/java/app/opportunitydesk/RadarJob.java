package app.opportunitydesk;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.text.Html;
import android.util.Xml;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

public final class RadarJob extends JobService {
    private static final int PERIODIC = 41;
    private static final int NOW = 42;
    private final java.util.Map<Integer, Thread> workers = new java.util.HashMap<>();
    private static final Object LOCK = new Object();

    static void schedule(Context context) {
        var scheduler = context.getSystemService(JobScheduler.class);
        if (DeskData.array(context, "radarSources").length() == 0) {
            scheduler.cancel(PERIODIC);
        } else if (scheduler.getPendingJob(PERIODIC) == null) {
            scheduler.schedule(job(context, PERIODIC).setPeriodic(6 * 60 * 60 * 1000L).build());
        }
    }

    static void refresh(Context context) {
        context.getSystemService(JobScheduler.class).schedule(job(context, NOW).build());
    }

    private static JobInfo.Builder job(Context context, int id) {
        return new JobInfo.Builder(id, new ComponentName(context, RadarJob.class))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
    }

    @Override public boolean onStartJob(JobParameters params) {
        int jobId = params.getJobId();
        Thread worker = new Thread(() -> {
            JSONArray sources = DeskData.array(this, "radarSources");
            for (int i = 0; i < sources.length() && !Thread.currentThread().isInterrupted(); i++) {
                JSONObject source = sources.optJSONObject(i);
                if (source != null) check(this, source);
            }
            Thread completed = Thread.currentThread();
            new android.os.Handler(getMainLooper()).post(() -> {
                if (!workers.remove(jobId, completed)) return;
                jobFinished(params, false);
            });
        }, "opportunity-radar");
        workers.put(jobId, worker);
        worker.start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Thread worker = workers.remove(params.getJobId());
        if (worker != null) worker.interrupt();
        return true;
    }

    static boolean isHttps(String value) {
        Uri uri = Uri.parse(value);
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
    }

    static JSONObject result(Context context, String id) {
        try {
            return new JSONObject(DeskData.prefs(context).getString("radar:" + id, "{}"));
        } catch (org.json.JSONException error) {
            return new JSONObject();
        }
    }

    static void markRead(Context context, String id) {
        synchronized (LOCK) {
            var result = result(context, id);
            DeskData.put(result, "changed", false);
            DeskData.prefs(context).edit().putString("radar:" + id, result.toString()).apply();
        }
    }

    private static void check(Context context, JSONObject source) {
        String id = source.optString("id");
        String href = source.optString("url");
        String filter = source.optString("filter");
        long started = System.currentTimeMillis();
        JSONObject update = new JSONObject();
        try {
            byte[] bytes = fetch(href);
            if (source.optBoolean("watch")) {
                String html = new String(bytes, StandardCharsets.UTF_8)
                    .replaceAll("(?is)<(?:script|style)\\b[^>]*>.*?</(?:script|style)>", " ");
                String text = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString()
                    .replaceAll("\\s+", " ").trim();
                int match = text.toLowerCase(Locale.ROOT).indexOf(filter.toLowerCase(Locale.ROOT));
                DeskData.put(update, "excerpt", match < 0 ? "" : text.substring(Math.max(0, match - 40),
                    Math.min(text.length(), match + filter.length() + 160)));
            } else {
                DeskData.put(update, "entries", feed(bytes, href, filter, source.optString("format")));
            }
        } catch (Exception error) {
            DeskData.put(update, "error", error instanceof IOException ? error.getMessage() : "Could not read this source.");
        }
        if (Thread.currentThread().isInterrupted()) return;
        synchronized (LOCK) {
            JSONArray current = DeskData.array(context, "radarSources");
            boolean stillExists = false;
            for (int i = 0; i < current.length(); i++) {
                var row = current.optJSONObject(i);
                if (row != null && id.equals(row.optString("id"))) stillExists = true;
            }
            if (!stillExists) return;
            JSONObject previous = result(context, id);
            if (previous.optLong("startedAt") > started) return;
            JSONObject next = update;
            if (update.has("error")) {
                next = previous;
                DeskData.put(next, "error", update.optString("error"));
            } else if (source.optBoolean("watch")) {
                boolean changed = previous.optBoolean("changed") || previous.has("excerpt")
                    && !previous.optString("excerpt").equals(update.optString("excerpt"));
                DeskData.put(next, "changed", changed);
                if (changed) DeskData.put(next, "before", previous.optBoolean("changed") ?
                    previous.optString("before") : previous.optString("excerpt"));
            }
            DeskData.put(next, "checkedAt", System.currentTimeMillis());
            DeskData.put(next, "startedAt", started);
            DeskData.prefs(context).edit().putString("radar:" + id, next.toString()).apply();
        }
    }

    private static byte[] fetch(String href) throws IOException {
        if (!isHttps(href)) throw new IOException("Use a public HTTPS address.");
        var connection = (HttpsURLConnection) new URL(href).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        connection.setInstanceFollowRedirects(false);
        try {
            int status = connection.getResponseCode();
            if (status >= 300 && status < 400) throw new IOException("Use the source's final URL (this address redirects).");
            if (status != 200) throw new IOException("Source returned HTTP " + status + ".");
            try (var input = connection.getInputStream(); var output = new ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                int count;
                while (!Thread.currentThread().isInterrupted() && (count = input.read(chunk)) != -1) {
                    if (output.size() + count > 1024 * 1024) throw new IOException("Source is larger than 1 MB.");
                    output.write(chunk, 0, count);
                }
                return output.toByteArray();
            }
        } finally {
            connection.disconnect();
        }
    }

    static JSONArray feed(byte[] bytes, String href, String filter, String format) throws Exception {
        var parser = Xml.newPullParser();
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        parser.setInput(new ByteArrayInputStream(bytes), null);
        var entries = new JSONArray();
        var links = new java.util.HashSet<String>();
        int depth = -1;
        String title = "";
        String description = "";
        String url = "";
        for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event == XmlPullParser.START_TAG) {
                String tag = parser.getName();
                if (depth < 0 && ("item".equals(tag) || "entry".equals(tag))) {
                    depth = parser.getDepth();
                    title = description = url = "";
                } else if (depth >= 0 && parser.getDepth() == depth + 1) {
                    switch (tag) {
                        case "title" -> title = elementText(parser);
                        case "description", "summary", "content" -> description = elementText(parser);
                        case "link" -> {
                            String relation = parser.getAttributeValue(null, "rel");
                            String address = parser.getAttributeValue(null, "href");
                            if (relation == null || "alternate".equals(relation)) {
                                url = address == null ? elementText(parser) : address;
                            }
                        }
                    }
                }
            } else if (event == XmlPullParser.END_TAG && parser.getDepth() == depth) {
                depth = -1;
                if (title.isEmpty() || url.isEmpty()) continue;
                String target;
                try {
                    target = new URL(new URL(href), url).toString();
                } catch (java.net.MalformedURLException error) {
                    continue;
                }
                String searchable = (title + " " + description).toLowerCase(Locale.ROOT);
                if (!isHttps(target) || !links.add(target) || !matchesFormat(searchable, format)
                    || !searchable.contains(filter.toLowerCase(Locale.ROOT))) continue;
                JSONObject entry = new JSONObject();
                DeskData.put(entry, "title", title.substring(0, Math.min(title.length(), 250)));
                DeskData.put(entry, "link", target);
                entries.put(entry);
                if (entries.length() >= 20) break;
            }
        }
        return entries;
    }

    private static boolean matchesFormat(String text, String format) {
        return switch (format) {
            case "Online" -> text.matches("(?s).*\\b(online|virtual|remote|hybrid)\\b.*");
            case "In person" -> text.matches("(?s).*\\b(in[- ]person|on[- ]?site|hybrid)\\b.*");
            default -> true;
        };
    }

    private static String elementText(XmlPullParser parser) throws Exception {
        int depth = parser.getDepth();
        var text = new StringBuilder();
        for (int event = parser.next(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
            if (event == XmlPullParser.TEXT) text.append(parser.getText());
            if (event == XmlPullParser.END_TAG && parser.getDepth() == depth) break;
        }
        return text.toString().trim();
    }
}
