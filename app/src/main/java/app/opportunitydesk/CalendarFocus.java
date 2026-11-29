package app.opportunitydesk;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.CalendarContract;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

public final class CalendarFocus extends JobService {
    static final String OPEN = "app.opportunitydesk.OPEN_FOCUS_CONFLICTS";
    private static final int JOB_ID = 4242;
    private static final String CHANNEL = "focus-conflicts";
    private volatile JobParameters running;

    static void schedule(Context context) {
        var scheduler = context.getSystemService(JobScheduler.class);
        var prefs = DeskData.prefs(context);
        if (!prefs.getBoolean("focusAlerts", false)) {
            scheduler.cancel(JOB_ID);
            context.getSystemService(NotificationManager.class).cancel(JOB_ID);
            prefs.edit().remove("reportedFocusConflicts").apply();
            return;
        }
        if (scheduler.getPendingJob(JOB_ID) == null) {
            scheduler.schedule(new JobInfo.Builder(JOB_ID, new ComponentName(context, CalendarFocus.class))
                .setPeriodic(30 * 60_000L).setPersisted(true).build());
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        running = params;
        new Thread(() -> {
            var prefs = DeskData.prefs(this);
            var focus = new ArrayList<JSONObject>();
            var rows = DeskData.array(this, "focus");
            for (int i = 0; i < rows.length(); i++) {
                var row = rows.optJSONObject(i);
                if (row != null) focus.add(row);
            }
            String activeId = "";
            try {
                activeId = new JSONObject(prefs.getString("activeSession", "{}")).optString("focusId");
            } catch (JSONException ignored) {
                // There is no readable active timer.
            }
            var conflicts = conflicts(this, ZonedDateTime.now(), focus, activeId);
            new android.os.Handler(getMainLooper()).post(() -> {
                if (running != params) return;
                if (prefs.getBoolean("focusAlerts", false)) notifyConflicts(conflicts);
                running = null;
                jobFinished(params, false);
            });
        }, "desk-calendar-focus").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        if (running == params) running = null;
        return true;
    }

    private void notifyConflicts(List<JSONObject> conflicts) {
        var manager = getSystemService(NotificationManager.class);
        var prefs = DeskData.prefs(this);
        if (conflicts.isEmpty()) {
            prefs.edit().remove("reportedFocusConflicts").apply();
            manager.cancel(JOB_ID);
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) return;
        if (!manager.areNotificationsEnabled()) return;
        String fingerprint = conflicts.stream().map(row -> row.optString("id") + ":" + row.optLong("start") + ":" + row.optLong("end"))
            .sorted().collect(java.util.stream.Collectors.joining(","));
        if (fingerprint.equals(prefs.getString("reportedFocusConflicts", ""))) return;
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Focus schedule conflicts", NotificationManager.IMPORTANCE_DEFAULT));
        var open = PendingIntent.getActivity(this, JOB_ID, new Intent(this, MainActivity.class).setAction(OPEN),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        manager.notify(JOB_ID, new Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle("A focus block may need moving")
            .setContentText("Review calendar conflicts and replacement times.").setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open).setAutoCancel(true).build());
        prefs.edit().putString("reportedFocusConflicts", fingerprint).apply();
    }

    record CalendarSlot(Planner.Busy time, String title) {}

    static List<CalendarSlot> calendarSlots(Context context, ZonedDateTime now) {
        List<CalendarSlot> busy = new ArrayList<>();
        Uri.Builder range = CalendarContract.Instances.CONTENT_URI.buildUpon();
        range.appendPath(Long.toString(now.toInstant().toEpochMilli()));
        range.appendPath(Long.toString(now.plusDays(7).toInstant().toEpochMilli()));
        try (var events = context.getContentResolver().query(range.build(), new String[]{
            CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Events.ALL_DAY,
            CalendarContract.Events.TITLE
        }, CalendarContract.Events.AVAILABILITY + " != ? AND " + CalendarContract.Calendars.VISIBLE + " = 1 AND ("
            + CalendarContract.Events.STATUS + " IS NULL OR " + CalendarContract.Events.STATUS + " != ?)",
            new String[]{Integer.toString(CalendarContract.Events.AVAILABILITY_FREE),
                Integer.toString(CalendarContract.Events.STATUS_CANCELED)}, null)) {
            if (events == null) throw new IllegalStateException("Calendar provider unavailable");
            while (events.moveToNext()) {
                Instant start = Instant.ofEpochMilli(events.getLong(0));
                Instant end = Instant.ofEpochMilli(events.getLong(1));
                if (events.getInt(2) == 1) {
                    start = start.atZone(java.time.ZoneOffset.UTC).toLocalDate().atStartOfDay(now.getZone()).toInstant();
                    end = end.atZone(java.time.ZoneOffset.UTC).toLocalDate().atStartOfDay(now.getZone()).toInstant();
                }
                busy.add(new CalendarSlot(new Planner.Busy(start, end), events.getString(3)));
            }
        } catch (RuntimeException error) {
            return null;
        }
        return busy;
    }

    static List<JSONObject> conflicts(Context context, ZonedDateTime now, List<JSONObject> focus, String runningId) {
        if (focus.isEmpty() || context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return java.util.Collections.emptyList();
        }
        var busy = calendarSlots(context, now);
        if (busy == null) return java.util.Collections.emptyList();
        long current = now.toInstant().toEpochMilli();
        long horizon = now.plusDays(7).toInstant().toEpochMilli();
        return focus.stream().filter(row -> row.optLong("doneAt") == 0 && row.optLong("end") > current
            && row.optLong("start") < horizon && !row.optString("id").equals(runningId))
            .filter(row -> busy.stream().anyMatch(event -> overlapsTracked(event, row, current)))
            .sorted(Comparator.comparingLong(row -> row.optLong("start")))
            .collect(java.util.stream.Collectors.toList());
    }

    private static boolean overlapsTracked(CalendarSlot event, JSONObject row, long now) {
        long start = event.time().start().toEpochMilli();
        long end = event.time().end().toEpochMilli();
        long blockStart = row.optLong("start");
        long blockEnd = row.optLong("end");
        String ownTitle = row.optString("title") + " · " + row.optString("step");
        return start < blockEnd && end > Math.max(now, blockStart)
            && !(start == blockStart && end == blockEnd && ownTitle.equals(event.title()));
    }
}
