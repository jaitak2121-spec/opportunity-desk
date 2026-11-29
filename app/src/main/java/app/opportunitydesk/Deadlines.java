package app.opportunitydesk;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.json.JSONObject;

final class Deadlines {
    enum Kind {
        REGISTRATION("deadline", "Registration"), EVENT("event", "Event"), SUBMISSION("submission", "Submission");
        final String key;
        final String label;
        Kind(String key, String label) { this.key = key; this.label = label; }
    }

    record Date(Kind kind, LocalDate day, LocalTime time, ZoneId zone) {
        ZonedDateTime at() {
            return day.atTime(time == null ? LocalTime.of(23, 59) : time).atZone(zone);
        }

        String label() {
            return kind.label + " · " + day.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu"))
                + (time == null ? " · time unspecified" : " · " + at().format(DateTimeFormatter.ofPattern("h:mm a z")));
        }
    }

    static Date get(JSONObject item, Kind kind) {
        try {
            String time = item.optString(kind.key + "Time");
            String zone = item.optString(kind.key + "Zone", ZoneId.systemDefault().getId());
            return new Date(kind, LocalDate.parse(item.optString(kind.key)),
                time.isEmpty() ? null : LocalTime.parse(time), ZoneId.of(zone));
        } catch (java.time.DateTimeException error) {
            return null;
        }
    }

    static void set(JSONObject item, Kind kind, Date date) {
        DeskData.put(item, kind.key, date == null ? "" : date.day().toString());
        DeskData.put(item, kind.key + "Time", date == null || date.time() == null ? "" : date.time().toString());
        DeskData.put(item, kind.key + "Zone", date == null ? "" : date.zone().getId());
    }

    static List<Date> all(JSONObject item) {
        var dates = new ArrayList<Date>();
        for (Kind kind : Kind.values()) {
            Date date = get(item, kind);
            if (date != null) dates.add(date);
        }
        dates.sort(Comparator.comparing(date -> date.at().toInstant()));
        return dates;
    }

    static Date next(JSONObject item, ZonedDateTime now) {
        return all(item).stream().filter(date -> date.at().isAfter(now)).findFirst().orElse(null);
    }
}
