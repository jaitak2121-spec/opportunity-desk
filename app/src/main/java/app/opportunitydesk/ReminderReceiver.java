package app.opportunitydesk;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import org.json.JSONObject;

public final class ReminderReceiver extends BroadcastReceiver {
    private static final String ALARM = "app.opportunitydesk.REMINDER";
    static final String OPEN = "app.opportunitydesk.OPEN_OPPORTUNITY";

    @Override public void onReceive(Context context, Intent intent) {
        if (ALARM.equals(intent.getAction())) update(context, true);
        else {
            update(context, false);
            RadarJob.schedule(context);
            CalendarFocus.schedule(context);
        }
    }

    static void update(Context context, boolean deliver) {
        var prefs = DeskData.prefs(context);
        var sent = new HashSet<>(prefs.getStringSet("sentReminders", java.util.Collections.emptySet()));
        var valid = new HashSet<String>();
        var alarm = context.getSystemService(AlarmManager.class);
        var manager = context.getSystemService(NotificationManager.class);
        var intent = new Intent(context, ReminderReceiver.class).setAction(ALARM);
        var pending = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        alarm.cancel(pending);
        Instant now = Instant.now();
        Instant next = null;
        if (prefs.getBoolean("reminders", false) && manager.areNotificationsEnabled()) {
            var rows = DeskData.array(context, "opportunities");
            for (int i = 0; i < rows.length(); i++) {
                JSONObject item = rows.optJSONObject(i);
                if (item == null || !item.optString("state").equals("Committed") || item.optString("id").isEmpty()) continue;
                for (var date : Deadlines.all(item)) {
                    Instant cutoff = date.at().toInstant();
                    for (int hours : new int[]{24, 3}) {
                        String key = item.optString("id") + ":" + date.kind() + ":" + cutoff + ":" + hours;
                        valid.add(key);
                        Instant time = cutoff.minus(Duration.ofHours(hours));
                        if (!cutoff.isAfter(now) || sent.contains(key)) continue;
                        if (time.isAfter(now)) {
                            if (next == null || time.isBefore(next)) next = time;
                        } else if (Duration.between(time, now).compareTo(Duration.ofHours(2)) <= 0) {
                            if (deliver) {
                                notify(context, manager, item, date);
                                sent.add(key);
                            } else {
                                next = now.plusSeconds(5);
                            }
                        }
                    }
                }
            }
        }
        sent.retainAll(valid);
        prefs.edit().putStringSet("sentReminders", sent).apply();
        if (next != null) alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.toEpochMilli(), pending);
    }

    private static void notify(Context context, NotificationManager manager, JSONObject item, Deadlines.Date date) {
        String channel = "deadlines";
        manager.createNotificationChannel(new NotificationChannel(channel, "Opportunity deadlines", NotificationManager.IMPORTANCE_DEFAULT));
        String id = item.optString("id");
        var intent = new Intent(context, MainActivity.class).setAction(OPEN)
            .setData(Uri.parse("opportunitydesk://opportunity/" + Uri.encode(id))).putExtra("id", id);
        var open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        var notification = new Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.notification_icon).setContentTitle(item.optString("title"))
            .setContentText(date.label()).setContentIntent(open).setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE).addAction(new Notification.Action.Builder(null, "Open prep", open).build())
            .build();
        manager.notify(id + date.kind(), 1, notification);
    }
}
