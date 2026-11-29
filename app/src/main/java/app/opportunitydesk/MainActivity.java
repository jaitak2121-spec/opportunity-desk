package app.opportunitydesk;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CalendarContract;
import android.view.View;
import android.view.WindowInsets;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final int PAPER = 0xfff7f5ef;
    private static final int INK = 0xff192d29;
    private static final int MUTED = 0xff51655f;
    private static final int TEAL = 0xff14665b;
    private static final int MINT = 0xffdcece4;
    private static final Pattern URL = Pattern.compile("https?://[^\\s<>]+", Pattern.CASE_INSENSITIVE);
    private static final String[] TABS = {"Today", "Saved", "Goals", "Check-in"};
    private static final String[] TYPES = {"Hackathon", "Internship", "Scholarship", "Other"};
    private static final String[] STATES = {"Considering", "Committed", "Passed", "Finished"};
    private final List<JSONObject> opportunities = new ArrayList<>();
    private final List<JSONObject> goals = new ArrayList<>();
    private final List<JSONObject> checkIns = new ArrayList<>();
    private final List<JSONObject> radarSources = new ArrayList<>();
    private final List<JSONObject> sessions = new ArrayList<>();
    private LinearLayout page;
    private int tab;
    private int freeMinutes = 30;
    private Runnable afterCalendarPermission;
    private boolean handoffMood;
    private final VoiceOutput voice = new VoiceOutput(this);
    private final VoiceInput microphone = new VoiceInput(this);
    private java.util.function.Consumer<Boolean> microphonePermission;
    private java.util.function.Consumer<String> phoneSpeechResult;
    private Runnable interruptSpeech;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        load("opportunities", opportunities);
        load("goals", goals);
        load("checkIns", checkIns);
        load("radarSources", radarSources);
        load("sessions", sessions);
        for (JSONObject item : opportunities) if (item.optString("id").isEmpty()) DeskData.touch(item);
        for (JSONObject goal : goals) if (goal.optString("id").isEmpty()) DeskData.touch(goal);
        save("opportunities", opportunities);
        save("goals", goals);
        RadarJob.schedule(this);
        tab = state == null ? 0 : state.getInt("tab");
        freeMinutes = state == null ? 30 : state.getInt("minutes", 30);
        handoffMood = state != null && state.getBoolean("handoffMood");
        render();
        if (state == null) handleLaunch(getIntent());
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("tab", tab);
        state.putInt("minutes", freeMinutes);
        state.putBoolean("handoffMood", handoffMood);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLaunch(intent);
    }

    @Override protected void onDestroy() {
        microphone.cancel();
        voice.close();
        super.onDestroy();
    }

    @Override protected void onStop() {
        if (interruptSpeech != null) interruptSpeech.run();
        voice.stop();
        super.onStop();
    }

    private void handleLaunch(Intent intent) {
        if (ReminderReceiver.OPEN.equals(intent.getAction())) {
            opportunities.stream().filter(item -> item.optString("id").equals(intent.getStringExtra("id")))
                .findFirst().ifPresent(this::opportunityDetails);
        } else openShare(intent);
    }

    private void openShare(Intent intent) {
        if (!Intent.ACTION_SEND.equals(intent.getAction())) return;
        CharSequence extra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (extra != null) {
            String shared = extra.toString();
            var match = URL.matcher(shared);
            String link = match.find() ? match.group().replaceFirst("[).,;!?]+$", "") : "";
            String title = intent.getStringExtra(Intent.EXTRA_SUBJECT);
            if (title == null) title = shared.replace(link, "").trim();
            if (title.trim().isEmpty()) title = Uri.parse(link).getHost();
            opportunityForm(null, title, link);
        }
    }

    private void load(String key, List<JSONObject> list) {
        try {
            JSONArray saved = new JSONArray(getPreferences(MODE_PRIVATE).getString(key, "[]"));
            for (int i = 0; i < saved.length(); i++) list.add(saved.getJSONObject(i));
        } catch (JSONException ignored) {
            Toast.makeText(this, "Some saved entries could not be read.", Toast.LENGTH_LONG).show();
        }
    }

    private void save(String key, List<JSONObject> list) {
        getPreferences(MODE_PRIVATE).edit().putString(key, new JSONArray(list).toString()).apply();
        if (key.equals("opportunities")) ReminderReceiver.update(this, false);
    }

    private static void put(JSONObject entry, String key, Object value) {
        try {
            entry.put(key, value);
        } catch (JSONException error) {
            throw new IllegalArgumentException(key, error);
        }
    }

    private void render() {
        LinearLayout root = column();
        root.setBackgroundColor(PAPER);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            }
            return insets;
        });
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        page = column();
        page.setPadding(dp(22), dp(24), dp(22), dp(18));
        scroll.addView(page);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout nav = new LinearLayout(this);
        nav.setPadding(dp(8), dp(4), dp(8), dp(5));
        for (int i = 0; i < TABS.length; i++) {
            int destination = i;
            Button item = button(TABS[i], i == tab, () -> {
                tab = destination;
                render();
            });
            item.setSelected(i == tab);
            item.setPadding(dp(4), 0, dp(4), 0);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
            params.setMargins(dp(3), 0, dp(3), 0);
            nav.addView(item, params);
        }
        root.addView(nav);
        setContentView(root);
        switch (tab) {
            case 1 -> showSaved();
            case 2 -> showGoals();
            case 3 -> showCheckIn();
            default -> showToday();
        }
    }

    private void showToday() {
        heading("Today", LocalDate.now().format(DateTimeFormatter.ofPattern("EEEE, d MMMM")));
        addButton(page, "Talk to Desk Assistant", true, () -> showAssistant("", false));
        addButton(page, "Plan the next 7 days", false, this::showWeek);
        addButton(page, "Remote laptop", false, this::showRemoteLaptop);
        showActiveSession();
        addButton(page, "Available time · " + freeMinutes + " min", false, () -> {
            String[] options = {"15 minutes", "30 minutes", "60 minutes", "120 minutes"};
            int[] values = {15, 30, 60, 120};
            new AlertDialog.Builder(this).setTitle("How much time do you have?")
                .setItems(options, (dialog, which) -> { freeMinutes = values[which]; render(); }).show();
        });
        JSONObject latest = todayCheckIn();
        boolean checkedToday = latest != null;
        int energy = checkedToday ? latest.optInt("energy", 3) : 3;
        addText(page, checkedToday ? "Today's energy · " + energy + "/5" : "Add a check-in to tailor today's plan.", 15, MUTED, false);
        JSONObject choice = suggestedOpportunity();
        if (choice == null) {
            LinearLayout card = card(page, MINT);
            addText(card, "Make room for an opportunity", 23, INK, true);
            addText(card, "Share a link from another app or save one here to get a prep checklist.", 16, MUTED, false);
            addButton(card, "Save an opportunity", true, () -> opportunityForm(null, "", ""));
        } else {
            Planner.Step next = nextStep(choice);
            Planner.Step recommendation = Planner.fit(next, freeMinutes, energy);
            LinearLayout card = card(page, MINT);
            addText(card, choice.optString("title"), 24, INK, true);
            addText(card, recommendation.label() + " · " + recommendation.minutes() + " min", 17, INK, false);
            addText(card, deadlineLabel(choice), 14, MUTED, false);
            addButton(card, "Find calendar time", true, () -> planBlock(choice.optString("title"), cutoff(choice), recommendation));
            addButton(card, "Start " + recommendation.minutes() + "-minute prep", false,
                () -> startSession(choice, next, recommendation, false));
            addButton(card, "Open prep checklist", false, () -> opportunityDetails(choice));
        }
        if (!goals.isEmpty()) {
            addText(page, "This week", 23, INK, true);
            for (JSONObject goal : goals) {
                if (goal.optBoolean("done")) continue;
                LinearLayout card = card(page, Color.WHITE);
                addText(card, goal.optString("title"), 19, INK, true);
                addText(card, goal.optString("week"), 16, MUTED, false);
                Planner.Step next = goalStep(goal);
                Planner.Step step = Planner.fit(next, freeMinutes, energy);
                addButton(card, "Plan a work session", false, () -> {
                    planBlock(goal.optString("title"), null, step);
                });
                addButton(card, "Start " + step.minutes() + "-minute session", false, () -> startSession(goal, next, step, true));
                break;
            }
        }
    }

    private void showSaved() {
        heading("Opportunities", "Keep deadlines and your next prep step together.");
        addButton(page, "Save an opportunity", true, () -> opportunityForm(null, "", ""));
        addButton(page, "Voice notes", false, this::showAssistantNotes);
        long unread = radarSources.stream().filter(source -> RadarJob.result(this, source.optString("id")).optBoolean("changed")).count();
        addButton(page, unread == 0 ? "Opportunity radar" : "Opportunity radar · " + unread + " changed", false, this::showRadar);
        boolean reminders = getPreferences(MODE_PRIVATE).getBoolean("reminders", false);
        addButton(page, reminders ? "Turn off deadline reminders" : "Enable deadline reminders", false,
            () -> setReminders(!reminders));
        if (opportunities.isEmpty()) addText(page, "Saved links will appear here.", 16, MUTED, false);
        for (JSONObject entry : opportunities) {
            LinearLayout card = card(page, Color.WHITE);
            addText(card, entry.optString("type") + " · " + entry.optString("state"), 13, TEAL, true);
            addText(card, entry.optString("title"), 22, INK, true);
            addText(card, deadlineLabel(entry), 15, MUTED, false);
            addButton(card, "View prep", false, () -> opportunityDetails(entry));
        }
    }

    private void opportunityForm(JSONObject existing, String title, String link) {
        JSONObject entry = existing == null ? new JSONObject() : existing;
        LinearLayout form = dialogBody();
        EditText name = field(form, "Name", existing == null ? title : entry.optString("title"));
        EditText source = field(form, "Link", existing == null ? link : entry.optString("link"));
        source.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        Spinner kind = select(form, "Type", TYPES, index(TYPES, entry.optString("type")));
        Spinner state = select(form, "Status", STATES, index(STATES, entry.optString("state")));
        var dates = new java.util.EnumMap<Deadlines.Kind, Deadlines.Date>(Deadlines.Kind.class);
        for (var label : Deadlines.Kind.values()) {
            dates.put(label, Deadlines.get(entry, label));
            Button date = button(dateLabel(label, dates.get(label)), false, () -> {});
            date.setOnClickListener(view -> editDate(label, dates.get(label), updated -> {
                dates.put(label, updated);
                date.setText(dateLabel(label, updated));
            }));
            form.addView(date);
        }
        EditText notes = field(form, "Notes", entry.optString("notes"));
        AlertDialog dialog = formDialog(existing == null ? "Save an opportunity" : "Edit opportunity", form);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!required(name)) return;
            String url = value(source);
            if (!url.isEmpty() && (!URL.matcher(url).matches() || Uri.parse(url).getHost() == null)) {
                source.setError("Enter an http or https link");
                return;
            }
            String type = kind.getSelectedItem().toString();
            if (!type.equals(entry.optString("type"))) {
                put(entry, "completed", 0);
                entry.remove("stepCompletedAt");
            }
            put(entry, "title", value(name));
            put(entry, "link", url);
            put(entry, "type", type);
            put(entry, "state", state.getSelectedItem().toString());
            for (var label : Deadlines.Kind.values()) Deadlines.set(entry, label, dates.get(label));
            put(entry, "notes", value(notes));
            DeskData.touch(entry);
            if (existing == null) opportunities.add(0, entry);
            save("opportunities", opportunities);
            dialog.dismiss();
            tab = 1;
            render();
        });
    }

    private void opportunityDetails(JSONObject entry) {
        LinearLayout content = dialogBody();
        for (var date : Deadlines.all(entry)) addText(content, date.label(), 15, MUTED, false);
        if (!entry.optString("notes").isEmpty()) addText(content, entry.optString("notes"), 16, INK, false);
        List<Planner.Step> steps = Planner.steps(entry.optString("type"));
        int done = completed(entry);
        for (int i = 0; i < steps.size(); i++) {
            Planner.Step step = steps.get(i);
            addText(content, (i < done ? "✓  " : "○  ") + step.label() + " · " + step.minutes() + " min", 16, INK, false);
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(entry.optString("title"))
            .setView(scroll(content)).setNegativeButton("Close", null).create();
        if (done < steps.size()) {
            var next = nextStep(entry);
            var suggested = Planner.fit(next, freeMinutes, energyToday());
            addButton(content, "Find prep time", false, () -> planBlock(entry.optString("title"), cutoff(entry), suggested));
            addButton(content, "Start " + suggested.minutes() + "-minute prep", false, () -> {
                dialog.dismiss();
                startSession(entry, next, suggested, false);
            });
            addButton(content, "Complete next step", true, () -> {
                setPrepProgress(entry, done + 1);
                save("opportunities", opportunities);
                dialog.dismiss();
                render();
                opportunityDetails(entry);
            });
        }
        if (done > 0) addButton(content, "Undo last step", false, () -> {
            setPrepProgress(entry, done - 1);
            save("opportunities", opportunities);
            dialog.dismiss();
            render();
            opportunityDetails(entry);
        });
        if (!entry.optString("link").isEmpty()) addButton(content, "Open source link", false,
            () -> launch(new Intent(Intent.ACTION_VIEW, Uri.parse(entry.optString("link")))));
        if (!entry.optString("link").isEmpty()) addButton(content, "Research this opportunity", false, () -> {
            dialog.dismiss();
            showAssistant("Research " + entry.optString("title") + " at " + entry.optString("link")
                + ". Verify eligibility and the cutoff, and estimate prep time.", false);
        });
        if (RadarJob.isHttps(entry.optString("link"))) addButton(content, "Watch this page", false, () -> {
            dialog.dismiss();
            radarForm(entry.optString("link"), true);
        });
        addButton(content, "Edit opportunity", false, () -> { dialog.dismiss(); opportunityForm(entry, "", ""); });
        addButton(content, "Delete opportunity", false, () -> confirmDelete("opportunity", () -> {
            opportunities.remove(entry);
            save("opportunities", opportunities);
            dialog.dismiss();
            render();
        }));
        dialog.show();
    }

    private void showGoals() {
        heading("Goals", "Connect what you want long term with something you can do this week.");
        addButton(page, "Set a goal", true, () -> goalForm(null));
        addButton(page, "Phone / laptop handoff", false, this::showHandoff);
        if (goals.isEmpty()) {
            LinearLayout example = card(page, MINT);
            addText(example, "Build a portfolio by June", 22, INK, true);
            addText(example, "This month · Draft one case study\nThis week · Outline a project for 25 minutes", 16, MUTED, false);
        }
        for (JSONObject goal : goals) {
            LinearLayout card = card(page, Color.WHITE);
            addText(card, goal.optString("title"), 22, INK, true);
            addText(card, "Long term", 13, TEAL, true);
            addText(card, goal.optString("long"), 16, INK, false);
            addText(card, "This month", 13, TEAL, true);
            addText(card, goal.optString("month"), 16, INK, false);
            addText(card, goal.optBoolean("done") ? "This week · Done" : "This week", 13, TEAL, true);
            addText(card, goal.optString("week"), 16, INK, false);
            addButton(card, goal.optBoolean("done") ? "Reopen weekly action" : "Complete weekly action", true, () -> {
                put(goal, "done", !goal.optBoolean("done"));
                put(goal, "completedAt", goal.optBoolean("done") ? System.currentTimeMillis() : 0L);
                DeskData.touch(goal);
                save("goals", goals);
                render();
            });
            addButton(card, "Edit plan", false, () -> goalForm(goal));
        }
    }

    private void goalForm(JSONObject existing) {
        JSONObject goal = existing == null ? new JSONObject() : existing;
        LinearLayout form = dialogBody();
        EditText title = field(form, "Goal name", goal.optString("title"));
        EditText longTerm = field(form, "Long term · what would success look like?", goal.optString("long"));
        EditText month = field(form, "This month · one measurable milestone", goal.optString("month"));
        EditText week = field(form, "This week · one concrete action", goal.optString("week"));
        AlertDialog dialog = formDialog("Goal plan", form);
        if (existing == null) addButton(form, "Try a starter plan", false, () -> {
            String[] templates = {"Enter a hackathon", "Build a portfolio", "Learn a skill"};
            new AlertDialog.Builder(this).setTitle("Choose a starting point").setItems(templates, (picker, which) -> {
                if (value(title).isEmpty()) title.setText(templates[which]);
                if (value(longTerm).isEmpty()) longTerm.setText(new String[]{
                    "Submit a working demo and give a short pitch",
                    "Publish a portfolio with three case studies",
                    "Use the skill independently on a real project"
                }[which]);
                if (value(month).isEmpty()) month.setText(new String[]{
                    "Choose an event and finish a small practice demo",
                    "Draft and review the first case study",
                    "Finish a short course and build one practice project"
                }[which]);
                if (value(week).isEmpty()) week.setText(new String[]{
                    "Shortlist two events and check the rules and dates",
                    "Select one project and outline its problem, approach, and outcome",
                    "Choose one resource and complete the first hands-on exercise"
                }[which]);
            }).show();
        });
        if (existing != null) addButton(form, "Delete goal", false, () -> confirmDelete("goal", () -> {
            goals.remove(goal);
            save("goals", goals);
            dialog.dismiss();
            render();
        }));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!required(title) || !required(longTerm) || !required(month) || !required(week)) return;
            if (!value(week).equals(goal.optString("week")) || !value(month).equals(goal.optString("month"))) {
                put(goal, "done", false);
            }
            put(goal, "title", value(title));
            put(goal, "long", value(longTerm));
            put(goal, "month", value(month));
            put(goal, "week", value(week));
            DeskData.touch(goal);
            if (existing == null) goals.add(0, goal);
            save("goals", goals);
            dialog.dismiss();
            tab = 2;
            render();
        });
    }

    private void showCheckIn() {
        heading("Check-in", "Plan around the energy you have today.");
        JSONObject existing = todayCheckIn();
        addButton(page, existing == null ? "Log today's check-in" : "Edit today's check-in", true, () -> checkInForm(existing));
        int recent = 0;
        int mood = 0;
        int energy = 0;
        for (JSONObject entry : checkIns) {
            if (LocalDate.parse(entry.optString("date")).isBefore(LocalDate.now().minusDays(6))) continue;
            recent++;
            mood += entry.optInt("mood");
            energy += entry.optInt("energy");
        }
        if (recent > 0) {
            LinearLayout summary = card(page, MINT);
            addText(summary, "Last 7 days", 22, INK, true);
            addText(summary, String.format(java.util.Locale.getDefault(), "%d check-ins · Mood %.1f/5 · Energy %.1f/5",
                recent, (double) mood / recent, (double) energy / recent), 15, INK, false);
        }
        for (JSONObject entry : checkIns) {
            LinearLayout card = card(page, Color.WHITE);
            addText(card, formatDate(LocalDate.parse(entry.optString("date"))), 17, INK, true);
            addText(card, "Mood " + entry.optInt("mood") + "/5 · Energy " + entry.optInt("energy") + "/5", 15, MUTED, false);
            if (!entry.optString("note").isEmpty()) addText(card, entry.optString("note"), 16, INK, false);
            addButton(card, "Edit entry", false, () -> checkInForm(entry));
        }
    }

    private JSONObject todayCheckIn() {
        String today = LocalDate.now().toString();
        return checkIns.stream().filter(entry -> today.equals(entry.optString("date"))).findFirst().orElse(null);
    }

    private void checkInForm(JSONObject existing) {
        checkInForm(existing, 0, 0);
    }

    private void checkInForm(JSONObject existing, int suggestedMood, int suggestedEnergy) {
        JSONObject entry = existing == null ? new JSONObject() : existing;
        LinearLayout form = dialogBody();
        String[] levels = {"1 · Very low", "2 · Low", "3 · Medium", "4 · Good", "5 · High"};
        Spinner mood = select(form, "Mood", levels, (suggestedMood > 0 ? suggestedMood : entry.optInt("mood", 3)) - 1);
        Spinner energy = select(form, "Energy", levels, (suggestedEnergy > 0 ? suggestedEnergy : entry.optInt("energy", 3)) - 1);
        EditText note = field(form, "Optional note", entry.optString("note"));
        AlertDialog dialog = formDialog("Mood and energy", form);
        if (existing != null) addButton(form, "Delete entry", false, () -> confirmDelete("check-in", () -> {
            checkIns.remove(entry);
            save("checkIns", checkIns);
            dialog.dismiss();
            render();
        }));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (existing == null) {
                put(entry, "date", LocalDate.now().toString());
                checkIns.add(0, entry);
            }
            put(entry, "mood", mood.getSelectedItemPosition() + 1);
            put(entry, "energy", energy.getSelectedItemPosition() + 1);
            put(entry, "note", value(note));
            put(entry, "updatedAt", Math.max(System.currentTimeMillis(), entry.optLong("updatedAt") + 1));
            save("checkIns", checkIns);
            dialog.dismiss();
            render();
        });
    }

    private void planBlock(String title, Instant cutoff, Planner.Step step) {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            new AlertDialog.Builder(this).setTitle("Find time in your calendar")
                .setMessage("Allow calendar access to check for conflicts, or open your calendar to pick a time yourself.")
                .setPositiveButton("Allow access", (dialog, which) -> {
                    afterCalendarPermission = () -> planBlock(title, cutoff, step);
                    requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, 1);
                })
                .setNeutralButton("Pick a time myself", (dialog, which) -> insertBlock(title, step, null))
                .setNegativeButton("Cancel", null).show();
            return;
        }
        ZonedDateTime now = ZonedDateTime.now();
        List<Planner.Busy> busy = calendarBusy(now);
        if (busy == null) {
            new AlertDialog.Builder(this).setMessage("Calendar availability is unavailable. Choose a time in your calendar.")
                .setPositiveButton("Open calendar", (dialog, which) -> insertBlock(title, step, null))
                .setNegativeButton("Cancel", null).show();
            return;
        }
        ZonedDateTime start = Planner.firstSlotBefore(now, cutoff, step.minutes(), busy);
        String message = start == null ? "No free block found in the next seven days before the cutoff."
            : formatSlot(start) + " · " + step.minutes() + " min\n" + step.label();
        new AlertDialog.Builder(this).setTitle(start == null ? "Find another time" : "Suggested prep block").setMessage(message)
            .setPositiveButton("Open calendar", (dialog, which) -> insertBlock(title, step, start))
            .setNegativeButton("Cancel", null).show();
    }

    private List<Planner.Busy> calendarBusy(ZonedDateTime now) {
        List<Planner.Busy> busy = new ArrayList<>();
        Uri.Builder range = CalendarContract.Instances.CONTENT_URI.buildUpon();
        range.appendPath(Long.toString(now.toInstant().toEpochMilli()));
        range.appendPath(Long.toString(now.plusDays(7).toInstant().toEpochMilli()));
        try (var events = getContentResolver().query(range.build(), new String[]{
            CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Events.ALL_DAY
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
                busy.add(new Planner.Busy(start, end));
            }
        } catch (RuntimeException error) {
            return null;
        }
        return busy;
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(requestCode, permissions, result);
        if (requestCode == 3) {
            var callback = microphonePermission;
            microphonePermission = null;
            if (callback != null) callback.accept(result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED);
            return;
        }
        if (requestCode == 2) {
            if (result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED) setReminders(true);
            return;
        }
        if (requestCode != 1) return;
        Runnable pending = afterCalendarPermission;
        afterCalendarPermission = null;
        if (pending != null && result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED) pending.run();
    }

    private void insertBlock(String title, Planner.Step step, ZonedDateTime start) {
        Intent intent = new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title + " · " + step.label());
        if (start != null) intent.putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start.toInstant().toEpochMilli())
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, start.plusMinutes(step.minutes()).toInstant().toEpochMilli());
        launch(intent);
    }

    private void launch(Intent intent) {
        try {
            startActivity(intent);
        } catch (android.content.ActivityNotFoundException error) {
            Toast.makeText(this, "No app is available to open this.", Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDelete(String type, Runnable remove) {
        new AlertDialog.Builder(this).setTitle("Delete this " + type + "?")
            .setPositiveButton("Delete", (dialog, which) -> remove.run()).setNegativeButton("Cancel", null).show();
    }

    private boolean active(JSONObject item) {
        return item.optString("state").equals("Committed") || item.optString("state").equals("Considering");
    }

    private int completed(JSONObject item) {
        return Math.max(0, Math.min(item.optInt("completed"), Planner.steps(item.optString("type")).size()));
    }

    private Instant cutoff(JSONObject entry) {
        var next = Deadlines.next(entry, ZonedDateTime.now());
        if (next == null) return Deadlines.all(entry).isEmpty() ? null : Instant.now();
        return next.time() == null ? next.day().atStartOfDay(next.zone()).toInstant() : next.at().toInstant();
    }

    private String formatDate(LocalDate date) {
        return date.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu"));
    }

    private String deadlineLabel(JSONObject entry) {
        var next = Deadlines.next(entry, ZonedDateTime.now());
        if (next != null) return next.label();
        return Deadlines.all(entry).isEmpty() ? "Set a deadline" : "All dates have passed";
    }

    private String formatSlot(ZonedDateTime date) {
        return date.format(DateTimeFormatter.ofPattern("EEE, d MMM · h:mm a"));
    }

    private String dateLabel(Deadlines.Kind kind, Deadlines.Date date) {
        return date == null ? "Set " + kind.label.toLowerCase(java.util.Locale.ROOT) + " date" : date.label();
    }

    private void editDate(Deadlines.Kind kind, Deadlines.Date existing, java.util.function.Consumer<Deadlines.Date> onSave) {
        LinearLayout form = dialogBody();
        LocalDate[] day = {existing == null ? LocalDate.now() : existing.day()};
        LocalTime[] time = {existing == null ? null : existing.time()};
        Button date = button(formatDate(day[0]), false, () -> {});
        date.setOnClickListener(view -> new DatePickerDialog(this, (picker, year, month, pickedDay) -> {
            day[0] = LocalDate.of(year, month + 1, pickedDay);
            date.setText(formatDate(day[0]));
        }, day[0].getYear(), day[0].getMonthValue() - 1, day[0].getDayOfMonth()).show());
        form.addView(date);
        Button clock = button(time[0] == null ? "Set time (optional)" : time[0].toString(), false, () -> {});
        clock.setOnClickListener(view -> new android.app.TimePickerDialog(this, (picker, hour, minute) -> {
            time[0] = LocalTime.of(hour, minute);
            clock.setText(time[0].toString());
        }, time[0] == null ? 17 : time[0].getHour(), time[0] == null ? 0 : time[0].getMinute(),
            android.text.format.DateFormat.is24HourFormat(this)).show());
        form.addView(clock);
        addButton(form, "Use date only", false, () -> {
            time[0] = null;
            clock.setText(R.string.set_optional_time);
        });
        EditText zone = field(form, "Time zone (e.g. Asia/Kolkata)", (existing == null ? ZoneId.systemDefault() : existing.zone()).getId());
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(kind.label).setView(scroll(form))
            .setPositiveButton("Save date", null).setNegativeButton("Cancel", null)
            .setNeutralButton("Clear date", (d, which) -> onSave.accept(null)).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            try {
                onSave.accept(new Deadlines.Date(kind, day[0], time[0], ZoneId.of(value(zone))));
                dialog.dismiss();
            } catch (java.time.DateTimeException error) {
                zone.setError("Use a region time zone, e.g. Asia/Kolkata");
            }
        });
    }

    private void setReminders(boolean enabled) {
        if (enabled && android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
            return;
        }
        getPreferences(MODE_PRIVATE).edit().putBoolean("reminders", enabled).apply();
        ReminderReceiver.update(this, false);
        render();
    }

    private void showWeek() {
        ZonedDateTime now = ZonedDateTime.now();
        LinearLayout content = dialogBody();
        boolean calendarAllowed = checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED;
        List<Planner.Busy> busy = calendarAllowed ? calendarBusy(now) : null;
        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Next 7 days").setView(scroll(content)).setNegativeButton("Close", null).create();
        if (busy == null) {
            addText(content, "Connect your calendar to check suggested blocks against existing events.", 16, MUTED, false);
            if (!calendarAllowed) addButton(content, "Check my calendar", true, () -> {
                dialog.dismiss();
                afterCalendarPermission = this::showWeek;
                requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, 1);
            });
        }
        List<JSONObject> availableGoals = new ArrayList<>();
        for (JSONObject goal : goals) if (!goal.optBoolean("done")) availableGoals.add(goal);
        JSONObject goal = selectedWeeklyGoal();
        if (goal != null) addText(content, "Monthly milestone · " + goal.optString("month"), 15, TEAL, true);
        List<Planner.Request> requests = weeklyRequests(now, goal);
        if (availableGoals.size() > 1) addButton(content, "Choose a weekly goal", false, () -> {
            String[] names = availableGoals.stream().map(item -> item.optString("title")).toArray(String[]::new);
            new AlertDialog.Builder(this).setTitle("Weekly goal").setItems(names, (picker, index) -> {
                getPreferences(MODE_PRIVATE).edit().putString("weeklyGoal", availableGoals.get(index).optString("id")).apply();
                dialog.dismiss();
                showWeek();
            }).show();
        });
        if (requests.isEmpty()) addText(content, "Commit to an opportunity or set a weekly goal action to get a plan.", 16, MUTED, false);
        for (Planner.Block block : Planner.week(now, requests, busy == null ? java.util.Collections.emptyList() : busy)) {
            var request = block.request();
            var step = request.step();
            LinearLayout row = card(content, Color.WHITE);
            addText(row, request.title(), 19, INK, true);
            addText(row, step.label() + " · " + step.minutes() + " min", 15, INK, false);
            var start = block.start();
            addText(row, start == null ? "No block fits before the cutoff" :
                formatSlot(start) + (busy == null ? " · calendar unchecked" : ""), 15, MUTED, false);
            if (start != null) addButton(row, "Review in calendar", false, () -> {
                dialog.dismiss();
                insertBlock(request.title(), step, start);
            });
        }
        addText(content, "Upcoming dates", 20, INK, true);
        var due = new ArrayList<java.util.Map.Entry<Deadlines.Date, JSONObject>>();
        for (JSONObject item : opportunities) if (active(item)) {
            for (var date : Deadlines.all(item)) if (date.at().isAfter(now) && date.at().isBefore(now.plusDays(7))) {
                due.add(new java.util.AbstractMap.SimpleImmutableEntry<>(date, item));
            }
        }
        due.sort(Comparator.comparing(entry -> entry.getKey().at().toInstant()));
        if (due.isEmpty()) addText(content, "No upcoming dates saved.", 15, MUTED, false);
        for (var entry : due) addText(content, entry.getValue().optString("title") + "\n" + entry.getKey().label(), 15, MUTED, false);
        addButton(content, "Review last 7 days", false, () -> { dialog.dismiss(); showWeeklyReview(now); });
        dialog.show();
    }

    private void showWeeklyReview(ZonedDateTime now) {
        LinearLayout content = dialogBody();
        long since = now.minusDays(7).toInstant().toEpochMilli();
        int completed = 0;
        for (JSONObject goal : goals) if (goal.optLong("completedAt") >= since) {
            completed++;
            addText(content, "Done · " + goal.optString("week"), 16, INK, false);
        }
        if (completed == 0) addText(content, "No weekly goal actions marked done in the last 7 days.", 16, MUTED, false);
        for (JSONObject item : opportunities) {
            var dates = item.optJSONArray("stepCompletedAt");
            var steps = Planner.steps(item.optString("type"));
            for (int i = 0; dates != null && i < Math.min(completed(item), dates.length()); i++) {
                if (dates.optLong(i) >= since) addText(content, item.optString("title") + " · " + steps.get(i).label(), 15, INK, false);
            }
        }
        int count = 0;
        long seconds = 0;
        for (JSONObject session : sessions) if (session.optLong("endedAt") >= since) {
            count++;
            seconds += session.optLong("seconds");
        }
        addText(content, count + " prep sessions · " + Math.round(seconds / 60.0) + " min logged", 16, TEAL, true);
        for (JSONObject session : sessions) if (session.optLong("endedAt") >= since) {
            addText(content, session.optString("title") + " · " + session.optString("step") + " · "
                + Math.round(session.optLong("seconds") / 60.0) + " min", 15, MUTED, false);
        }
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Weekly review").setView(scroll(content))
            .setNegativeButton("Close", null).create();
        for (JSONObject goal : goals) addButton(content, "Choose next action · " + goal.optString("title"),
            false, () -> { dialog.dismiss(); goalForm(goal); });
        dialog.show();
    }

    private JSONObject selectedWeeklyGoal() {
        String preferred = getPreferences(MODE_PRIVATE).getString("weeklyGoal", "");
        JSONObject first = null;
        for (JSONObject goal : goals) {
            if (goal.optBoolean("done")) continue;
            if (goal.optString("id").equals(preferred)) return goal;
            if (first == null) first = goal;
        }
        return first;
    }

    private List<Planner.Request> weeklyRequests(ZonedDateTime now, JSONObject goal) {
        List<Planner.Request> requests = new ArrayList<>();
        opportunities.stream().filter(item -> item.optString("state").equals("Committed"))
            .filter(item -> completed(item) < Planner.steps(item.optString("type")).size())
            .filter(item -> cutoff(item) == null || cutoff(item).isAfter(now.toInstant()))
            .sorted(Comparator.comparing(item -> cutoff(item) == null ? Instant.MAX : cutoff(item)))
            .limit(2).forEach(item -> requests.add(new Planner.Request(item.optString("id"), item.optString("title"),
                nextStep(item), cutoff(item))));
        if (goal != null) requests.add(new Planner.Request(goal.optString("id"), goal.optString("title"), goalStep(goal), null));
        return requests;
    }

    private Planner.Step nextStep(JSONObject item) {
        var step = Planner.steps(item.optString("type")).get(completed(item));
        return estimate(item.optString("type"), step);
    }

    private void setPrepProgress(JSONObject item, int count) {
        JSONArray previous = item.optJSONArray("stepCompletedAt");
        int before = completed(item);
        var dates = new JSONArray();
        for (int i = 0; i < count; i++) {
            dates.put(i >= before ? System.currentTimeMillis() : previous == null ? 0L : previous.optLong(i));
        }
        put(item, "stepCompletedAt", dates);
        put(item, "completed", count);
        DeskData.touch(item);
    }

    private Planner.Step goalStep(JSONObject goal) {
        return new Planner.Step(goal.optString("week"), 25);
    }

    private void showHandoff() {
        LinearLayout content = dialogBody();
        addText(content, "Export a file, open and edit it in Opportunity Desk on your laptop, then import the updated file here.", 16, INK, false);
        addText(content, "Imports merge newer edits by item. A handoff file includes your opportunity notes and session history.", 15, MUTED, false);
        var mood = new android.widget.CheckBox(this);
        mood.setText(R.string.include_mood);
        content.addView(mood);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Phone / laptop handoff")
            .setView(scroll(content)).setNegativeButton("Close", null).create();
        addButton(content, "Export handoff file", true, () -> {
            handoffMood = mood.isChecked();
            startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE, "opportunity-desk.json"), 11);
            dialog.dismiss();
        });
        addButton(content, "Import edits", false, () -> {
            handoffMood = mood.isChecked();
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE), 12);
            dialog.dismiss();
        });
        dialog.show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 13) {
            var words = result == RESULT_OK && data != null
                ? data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS) : null;
            String phrase = VoiceInput.firstWords(words);
            var callback = phoneSpeechResult;
            phoneSpeechResult = null;
            if (callback != null) callback.accept(phrase);
            else showAssistant(phrase, !phrase.isEmpty());
            return;
        }
        if ((request != 11 && request != 12) || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        boolean includeMood = handoffMood;
        handoffMood = false;
        if (request == 11) {
            byte[] bytes = Handoff.snapshot(opportunities, goals, sessions, checkIns, includeMood)
                .toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            new Thread(() -> {
                try {
                    if (bytes.length > Handoff.MAX_BYTES) throw new java.io.IOException("File exceeds 4 MB.");
                    try (var output = getContentResolver().openOutputStream(uri, "wt")) {
                        if (output == null) throw new java.io.IOException("File could not be opened.");
                        output.write(bytes);
                    }
                    handoffMessage("Handoff exported.");
                } catch (java.io.IOException | SecurityException error) {
                    handoffMessage("Export failed: " + error.getMessage());
                }
            }, "desk-export").start();
        } else {
            new Thread(() -> {
                try (var input = getContentResolver().openInputStream(uri)) {
                    JSONObject file = Handoff.read(input);
                    runOnUiThread(() -> { if (!isDestroyed()) applyHandoff(file, includeMood); });
                } catch (java.io.IOException | JSONException | SecurityException error) {
                    handoffMessage("Import failed: " + error.getMessage());
                }
            }, "desk-import").start();
        }
    }

    private void handoffMessage(String message) {
        runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
    }

    private record AssistantReply(String answer, String actionLabel, Runnable action) {}

    private void showAssistant(String prompt, boolean answerNow) {
        LinearLayout content = dialogBody();
        TextView status = addText(content, "Tap Speak, then ask a question.", 16, TEAL, true);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        Button speak = button("Speak", true, () -> {});
        content.addView(speak);
        Button handsFree = button("Start hands-free", false, () -> {});
        content.addView(handsFree);
        EditText question = field(content, "Ask about your plan", prompt);
        question.setHint(R.string.assistant_hint);
        addText(content, "“Remember this…” · “Research this hackathon…” · “What’s due?”", 14, MUTED, false);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Desk Assistant").setView(scroll(content))
            .setNegativeButton("Close", null).create();
        LinearLayout answer = column();
        Button fallback = button("Use phone speech screen", false, () -> {});
        fallback.setVisibility(View.GONE);
        var speech = new AssistantSpeech(dialog, question, status, speak, fallback, answer, handsFree);
        addButton(content, "Ask", false, () -> {
            if (required(question)) speech.handle(value(question), false);
        });
        content.addView(fallback);
        speak.setOnClickListener(view -> speech.listen());
        fallback.setOnClickListener(view -> speech.openPhoneSpeech());
        handsFree.setOnClickListener(view -> speech.toggleHandsFree());
        content.addView(answer);
        addButton(content, "Research setup", false, () -> {
            speech.stopHandsFree("Voice paused for research setup.");
            showResearchSetup();
        });
        dialog.show();
        dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        interruptSpeech = () -> {
            if (speech.handsFree || microphone.isListening()) speech.stopHandsFree("Listening paused. Tap Speak to try again.");
        };
        dialog.setOnDismissListener(d -> {
            speech.stopHandsFree("");
            interruptSpeech = null;
            microphonePermission = null;
            phoneSpeechResult = null;
        });
        if (answerNow) speech.handle(prompt, true);
    }

    private final class AssistantSpeech implements VoiceInput.Listener {
        final AlertDialog dialog;
        final EditText question;
        final TextView status;
        final Button speak;
        final Button fallback;
        final LinearLayout answer;
        final Button handsFreeButton;
        final Runnable listenAgain = this::listen;
        boolean useSystem;
        boolean handsFree;
        boolean researching;
        String lastText = "";
        String lastWeb = "";
        String lastWebQuestion = "";
        ResearchClient.Answer lastResearch;

        AssistantSpeech(AlertDialog dialog, EditText question, TextView status, Button speak,
                        Button fallback, LinearLayout answer, Button handsFreeButton) {
            this.dialog = dialog;
            this.question = question;
            this.status = status;
            this.speak = speak;
            this.fallback = fallback;
            this.answer = answer;
            this.handsFreeButton = handsFreeButton;
        }

        void reset(String message) {
            status.removeCallbacks(listenAgain);
            microphone.cancel();
            voice.stop();
            speak.setEnabled(true);
            speak.setText(R.string.speak);
            status.setText(message);
        }

        void toggleHandsFree() {
            if (handsFree) {
                stopHandsFree("Hands-free stopped.");
                return;
            }
            handsFree = true;
            handsFreeButton.setText(R.string.stop_hands_free);
            listen();
        }

        void stopHandsFree(String message) {
            handsFree = false;
            handsFreeButton.setText(R.string.start_hands_free);
            reset(message);
        }

        void nextTurn() {
            if (!handsFree || !dialog.isShowing() || researching) return;
            status("Hands-free is active. Listening again shortly…");
            status.postDelayed(listenAgain, 550);
        }

        void listen() {
            if (researching) return;
            status.removeCallbacks(listenAgain);
            if (microphone.isListening()) {
                status("Recognizing your question…");
                speak.setEnabled(false);
                microphone.finish();
                return;
            }
            voice.stop();
            if (!useSystem && microphone.hasLocalRecognizer()) {
                requestMicrophone(true);
            } else if (microphone.hasSystemRecognizer()) {
                consentToPhoneSpeech(() -> requestMicrophone(false), () -> stopHandsFree("Voice session stopped."));
            } else {
                openPhoneSpeech();
            }
        }

        void requestMicrophone(boolean local) {
            if (!dialog.isShowing()) return;
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                speak.setText(R.string.finish_speaking);
                microphone.start(local, this);
            } else if (getPreferences(MODE_PRIVATE).getBoolean("micPermissionAsked", false)
                && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                failed("Microphone access is off. Allow it in Android Settings → Apps → Opportunity Desk → Permissions, or use the phone speech screen.");
            } else {
                status("Allow microphone access to speak here.");
                getPreferences(MODE_PRIVATE).edit().putBoolean("micPermissionAsked", true).apply();
                microphonePermission = granted -> {
                    if (!dialog.isShowing()) return;
                    if (granted) requestMicrophone(local);
                    else failed("Microphone access was declined. Enable it in Settings or use the phone speech screen.");
                };
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 3);
            }
        }

        void openPhoneSpeech() {
            if (handsFree) stopHandsFree("Hands-free requires an in-app speech recognizer. You can speak one question at a time.");
            Intent intent = VoiceInput.request(false)
                .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, getString(R.string.assistant_hint));
            if (intent.resolveActivity(getPackageManager()) == null) {
                failed("No speech screen is installed. Enable a speech recognition service or use your keyboard’s microphone.");
                return;
            }
            consentToPhoneSpeech(() -> {
                if (!dialog.isShowing()) return;
                try {
                    status("Listening through your phone’s speech screen…");
                    phoneSpeechResult = this::result;
                    startActivityForResult(intent, 13);
                } catch (android.content.ActivityNotFoundException | SecurityException error) {
                    phoneSpeechResult = null;
                    failed("Couldn’t open phone speech. Use your keyboard’s microphone or type your question.");
                }
            }, () -> stopHandsFree("Voice session stopped."));
        }

        @Override public void status(String message) { status.setText(message); }

        @Override public void result(String words) {
            if (!dialog.isShowing()) return;
            if (words.isEmpty()) {
                failed("No words came through. Tap Speak to try again.");
                return;
            }
            question.setText(words);
            handle(words, true);
        }

        @Override public void failed(String message) {
            if (!dialog.isShowing()) return;
            stopHandsFree(message);
            fallback.setVisibility(View.VISIBLE);
            if (microphone.hasLocalRecognizer() && microphone.hasSystemRecognizer()
                && message.startsWith("English speech")) useSystem = true;
        }

        void handle(String prompt, boolean spoken) {
            if (researching) return;
            reset(spoken ? "Question recognized." : "");
            if (prompt.trim().toLowerCase(java.util.Locale.ROOT).replaceFirst("[.!?]+$", "")
                .matches("stop hands[ -]free|stop listening|end voice session")) {
                stopHandsFree("Hands-free stopped.");
                respond("I’ve stopped listening.", spoken, null);
                return;
            }
            if (prompt.length() > 6000) {
                failed("Please shorten this request.");
                return;
            }
            boolean previous = AssistantCommand.savePrevious(prompt);
            String note = previous ? lastText : AssistantCommand.noteText(prompt);
            if (!note.isEmpty()) {
                saveAssistantNote(note);
                lastText = note;
                respond("Saved to Voice notes.", spoken, this::openNotes);
            } else if (previous) {
                respond("There’s nothing to save yet. Say “Remember this” followed by a note.", spoken, null);
            } else if (AssistantCommand.research(prompt) || researchFollowUp(prompt)) {
                research(prompt, spoken);
            } else if (prompt.toLowerCase(java.util.Locale.ROOT).matches("(?s)^save (?:this|that) (?:hackathon|opportunity|internship|scholarship).*")) {
                var link = URL.matcher(prompt);
                if (link.find()) {
                    String address = link.group().replaceFirst("[).,;!?]+$", "");
                    showAssistantReply(answer, dialog, new AssistantReply("Review the opportunity details before saving.",
                        "Review opportunity", () -> opportunityForm(null, Uri.parse(address).getHost(), address)), false);
                    announce("I’ve prepared an opportunity draft for you to review.", spoken);
                } else if (lastResearch != null) {
                    showAssistantReply(answer, dialog, new AssistantReply("Choose the organizer’s page for the opportunity draft.",
                        "Choose a source", () -> chooseResearchSource(lastResearch)), false);
                    announce("Choose the organizer’s page for the opportunity draft.", spoken);
                } else {
                    respond("Share or paste the opportunity link, or ask me to research it first.", spoken, null);
                }
            } else {
                var command = AssistantCommand.parse(prompt);
                if (command.kind() == AssistantCommand.Kind.HELP) {
                    lastText = prompt;
                    respond("I can save that as a note or look it up with web research.", spoken, null);
                    addButton(answer, "Research this on the web", true, () -> research(prompt, spoken));
                    addButton(answer, "Save as a note", false, () -> {
                        saveAssistantNote(prompt);
                        respond("Saved to Voice notes.", spoken, this::openNotes);
                    });
                } else {
                    AssistantReply reply = assistantReply(prompt);
                    lastText = reply.answer();
                    showAssistantReply(answer, dialog, reply, false);
                    announce(reply.answer(), spoken);
                }
            }
        }

        boolean researchFollowUp(String prompt) {
            String lower = prompt.toLowerCase(java.util.Locale.ROOT);
            return (!lastWeb.isEmpty() && (lower.startsWith("what about ") || lower.startsWith("can you verify "))) ||
                (lower.matches("(?s)^save (?:this|that) (?:hackathon|opportunity|internship|scholarship).*")
                    && (lower.contains("verify") || lower.contains("eligible") || lower.contains("research")));
        }

        void openNotes() {
            dialog.dismiss();
            showAssistantNotes();
        }

        void respond(String message, boolean spoken, Runnable action) {
            showAssistantReply(answer, dialog, new AssistantReply(message, "Open voice notes", action), false);
            announce(message, spoken);
        }

        void announce(String message, boolean spoken) {
            if (spoken || handsFree) voice.speak(message, this::nextTurn);
        }

        void research(String prompt, boolean spoken) {
            if (researching) return;
            reset("Preparing web research…");
            ResearchClient.Config config;
            try {
                config = ResearchClient.load(MainActivity.this);
            } catch (Exception error) {
                config = null;
            }
            if (config == null) {
                stopHandsFree("Research is not connected.");
                showAssistantReply(answer, dialog, new AssistantReply(
                    "Connect your research server first. Your question will go to that server for web research.",
                    "Open research setup", MainActivity.this::showResearchSetup), false);
                return;
            }
            if (prompt.length() > 2000) {
                failed("Research questions can be up to 2,000 characters.");
                return;
            }
            ResearchClient.Config connection = config;
            // Only prior web questions and answers are supplied as research context.
            String previous = lastWebQuestion.isEmpty() ? "" : lastWebQuestion + "\n" + lastWeb;
            String context = previous.substring(0, Math.min(previous.length(), 3000));
            researching = true;
            speak.setEnabled(false);
            answer.removeAllViews();
            status("Searching the web and checking sources…");
            new Thread(() -> {
                try {
                    ResearchClient.Answer found = ResearchClient.search(connection, prompt, context);
                    runOnUiThread(() -> {
                        researching = false;
                        if (!dialog.isShowing() || isDestroyed()) return;
                        reset("Web research complete.");
                        lastWebQuestion = prompt;
                        lastWeb = found.plainText();
                        lastResearch = found;
                        lastText = notesFromResearch(found);
                        String fit = researchCalendarFit(found);
                        renderResearch(answer, dialog, found, prompt, fit);
                        announce(spokenResearch(found) + (fit.isEmpty() ? "" : " " + fit), spoken);
                    });
                } catch (Exception error) {
                    runOnUiThread(() -> {
                        researching = false;
                        if (!dialog.isShowing() || isDestroyed()) return;
                        failed("Research failed. " + (error instanceof java.io.IOException ? error.getMessage() :
                            "The research server returned an unreadable answer."));
                    });
                }
            }, "desk-research").start();
        }
    }

    private void saveAssistantNote(String text) {
        var note = new JSONObject();
        DeskData.touch(note);
        put(note, "text", text.substring(0, Math.min(text.length(), 16_000)));
        JSONArray current = DeskData.array(this, "assistantNotes");
        var rows = new JSONArray().put(note);
        for (int i = 0; i < current.length(); i++) rows.put(current.optJSONObject(i));
        getPreferences(MODE_PRIVATE).edit().putString("assistantNotes", rows.toString()).apply();
    }

    private void showAssistantNotes() {
        LinearLayout content = dialogBody();
        JSONArray rows = DeskData.array(this, "assistantNotes");
        var dialog = new AlertDialog.Builder(this).setTitle("Voice notes").setView(scroll(content))
            .setNegativeButton("Close", null).create();
        if (rows.length() == 0) addText(content, "Say “Remember this” followed by a note to save it here.", 16, MUTED, false);
        for (int i = 0; i < rows.length(); i++) {
            JSONObject note = rows.optJSONObject(i);
            if (note == null) continue;
            LinearLayout row = card(content, Color.WHITE);
            addText(row, note.optString("text"), 16, INK, false);
            addButton(row, "Edit note", false, () -> {
                dialog.dismiss();
                LinearLayout form = dialogBody();
                EditText field = field(form, "Note", note.optString("text"));
                AlertDialog edit = formDialog("Edit voice note", form);
                edit.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                    if (!required(field)) return;
                    String edited = value(field);
                    put(note, "text", edited.substring(0, Math.min(edited.length(), 16_000)));
                    DeskData.touch(note);
                    getPreferences(MODE_PRIVATE).edit().putString("assistantNotes", rows.toString()).apply();
                    edit.dismiss();
                    showAssistantNotes();
                });
            });
            addButton(row, "Delete note", false, () -> confirmDelete("note", () -> {
                var remaining = new JSONArray();
                for (int j = 0; j < rows.length(); j++) if (rows.optJSONObject(j) != note) remaining.put(rows.optJSONObject(j));
                getPreferences(MODE_PRIVATE).edit().putString("assistantNotes", remaining.toString()).apply();
                dialog.dismiss();
                showAssistantNotes();
            }));
        }
        dialog.show();
    }

    private void showResearchSetup() {
        LinearLayout content = dialogBody();
        addText(content, "Connect a private Opportunity Desk research server. Your research question and recent web context go to that server, which searches through the OpenAI API.", 16, INK, false);
        addText(content, "Your microphone audio, calendar, check-ins, and saved notes stay outside research requests.", 15, MUTED, false);
        EditText endpoint = field(content, "HTTPS endpoint ending in /research",
            getPreferences(MODE_PRIVATE).getString("researchEndpoint", ""));
        endpoint.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        EditText token = field(content, "Research server access token", "");
        token.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        AlertDialog dialog = formDialog("Research setup", content);
        addButton(content, "Open server setup guide", false, () -> launch(new Intent(Intent.ACTION_VIEW,
            Uri.parse("https://github.com/jaitak2121-spec/opportunity-desk#web-research-setup"))));
        if (!value(endpoint).isEmpty()) addButton(content, "Disconnect research", false, () -> {
            ResearchClient.clear(this);
            dialog.dismiss();
        });
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            String address = value(endpoint);
            if (!ResearchClient.validEndpoint(address)) {
                endpoint.setError("Enter the full HTTPS address ending in /research.");
                return;
            }
            String secret = value(token);
            if (!secret.matches("[\\x21-\\x7E]{24,200}") || secret.startsWith("sk-")) {
                token.setError("Enter the server’s access token, at least 24 characters. Use a separate token from your OpenAI key.");
                return;
            }
            try {
                ResearchClient.save(this, new ResearchClient.Config(address, secret));
                dialog.dismiss();
                Toast.makeText(this, "Research connection saved. Try asking a research question.", Toast.LENGTH_LONG).show();
            } catch (Exception error) {
                token.setError("Couldn’t secure the token on this device.");
            }
        });
    }

    private String researchCalendarFit(ResearchClient.Answer found) {
        if (found.prepMinutes() == 0 || found.cutoff() == null) return "";
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return "Allow calendar access to check whether the estimated prep time fits.";
        }
        var now = ZonedDateTime.now();
        var busy = calendarBusy(now);
        if (busy == null) return "";
        var block = Planner.firstSlotBefore(now, found.cutoff(), found.prepMinutes(), busy);
        return block == null ? "No single " + found.prepMinutes() + "-minute calendar block fits in the next seven days before the reported cutoff."
            : "Your calendar has a single " + found.prepMinutes() + "-minute block on " + formatSlot(block)
                + " before the reported cutoff.";
    }

    private void renderResearch(LinearLayout target, AlertDialog dialog, ResearchClient.Answer found, String prompt, String fit) {
        target.removeAllViews();
        if (found.partial()) addText(target, "Partial answer · some details may still need checking.", 15, TEAL, true);
        for (var section : found.sections()) {
            var text = new android.text.SpannableString(section.text());
            for (var citation : section.citations()) text.setSpan(new android.text.style.ClickableSpan() {
                @Override public void onClick(View view) {
                    launch(new Intent(Intent.ACTION_VIEW, Uri.parse(citation.url())));
                }
            }, citation.start(), citation.end(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            TextView body = addText(target, "", 16, INK, false);
            body.setText(text);
            body.setLinkTextColor(TEAL);
            body.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        }
        if (!fit.isEmpty()) addText(target, fit, 16, TEAL, true);
        addButton(target, "Read answer aloud", false, () -> voice.speak(spokenResearch(found)));
        addButton(target, "Save research as a note", false, () -> {
            saveAssistantNote(notesFromResearch(found));
            Toast.makeText(this, "Saved to Voice notes.", Toast.LENGTH_SHORT).show();
        });
        addButton(target, "Save an opportunity from a source", false, () -> {
            dialog.dismiss();
            chooseResearchSource(found);
        });
        int requested = AssistantCommand.parse(prompt).minutes();
        int minutes = requested > 0 ? requested : found.prepMinutes() > 0 ? found.prepMinutes() : freeMinutes;
        addButton(target, "Find " + minutes + " minutes on my calendar", false, () -> {
            dialog.dismiss();
            planBlock("Research follow-up", found.cutoff(), new Planner.Step("Prepare", minutes));
        });
    }

    private void chooseResearchSource(ResearchClient.Answer found) {
        var sources = researchSources(found);
        var urls = new ArrayList<>(sources.keySet());
        new AlertDialog.Builder(this).setTitle("Choose the official opportunity page")
            .setItems(sources.values().toArray(new String[0]), (dialog, index) ->
                opportunityForm(null, sources.get(urls.get(index)), urls.get(index)))
            .setNegativeButton("Cancel", null).show();
    }

    private java.util.Map<String, String> researchSources(ResearchClient.Answer found) {
        var sources = new java.util.LinkedHashMap<String, String>();
        for (var section : found.sections()) for (var citation : section.citations()) {
            sources.putIfAbsent(citation.url(), citation.title());
        }
        return sources;
    }

    private String notesFromResearch(ResearchClient.Answer found) {
        var note = new StringBuilder(scrubMarkdown(found.plainText()));
        researchSources(found).forEach((url, title) -> note.append("\n").append(title).append(" · ").append(url));
        return note.toString();
    }

    private String spokenResearch(ResearchClient.Answer found) {
        String text = scrubMarkdown(found.plainText());
        if (text.length() > 1100) text = text.substring(0, 1100) + ". The full answer and sources are on screen.";
        return text;
    }

    private String scrubMarkdown(String text) {
        return text.replaceAll("\\[([^\\]]+)\\]\\(https?://[^)]+\\)", "$1").replace("**", "").trim();
    }

    private void consentToPhoneSpeech(Runnable confirmed, Runnable cancelled) {
        if (getPreferences(MODE_PRIVATE).getBoolean("voiceExplained", false)) {
            confirmed.run();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Use your phone’s speech recognition?")
            .setMessage("Your phone’s speech service handles the audio and may use the internet. Planner data stays in the app.")
            .setPositiveButton("Continue", (d, which) -> {
                getPreferences(MODE_PRIVATE).edit().putBoolean("voiceExplained", true).apply();
                confirmed.run();
            }).setNegativeButton("Type instead", (d, which) -> cancelled.run())
            .setOnCancelListener(d -> cancelled.run()).show();
    }

    private void showAssistantReply(LinearLayout answer, AlertDialog dialog, AssistantReply reply, boolean readAloud) {
        answer.removeAllViews();
        addText(answer, reply.answer(), 17, INK, false);
        if (reply.action() != null) addButton(answer, reply.actionLabel(), true, () -> {
            dialog.dismiss();
            reply.action().run();
        });
        addButton(answer, "Read aloud", false, () -> voice.speak(reply.answer()));
        if (readAloud) voice.speak(reply.answer());
    }

    private JSONObject suggestedOpportunity() {
        ZonedDateTime now = ZonedDateTime.now();
        return opportunities.stream().filter(this::active)
            .filter(item -> completed(item) < Planner.steps(item.optString("type")).size())
            .filter(item -> Deadlines.all(item).isEmpty() || Deadlines.next(item, now) != null)
            .min(Comparator.comparing((JSONObject item) -> !item.optString("state").equals("Committed"))
                .thenComparing(item -> cutoff(item) == null ? Instant.MAX : cutoff(item))).orElse(null);
    }

    private AssistantReply assistantReply(String prompt) {
        var command = AssistantCommand.parse(prompt);
        ZonedDateTime now = ZonedDateTime.now();
        return switch (command.kind()) {
            case NEXT -> suggestPrep(command);
            case DEADLINES -> deadlineReply(now);
            case WEEK -> weeklyReply(now);
            case REVIEW -> {
                long since = now.minusDays(7).toInstant().toEpochMilli();
                long minutes = Math.round(sessions.stream().filter(s -> s.optLong("endedAt") >= since)
                    .mapToLong(s -> s.optLong("seconds")).sum() / 60.0);
                yield new AssistantReply("You logged " + minutes + " prep minutes in the last seven days.",
                    "Open weekly review", () -> showWeeklyReview(now));
            }
            case RADAR -> {
                long changes = radarSources.stream().filter(source -> RadarJob.result(this, source.optString("id")).optBoolean("changed")).count();
                yield new AssistantReply("You’re following " + radarSources.size() + " sources. " + changes + " watched pages have changes to review.",
                    "Open radar", this::showRadar);
            }
            case CHECK_IN -> new AssistantReply("Your check-in is ready to review. Tap Save when it looks right.",
                "Review check-in", () -> checkInForm(todayCheckIn(), command.mood(), command.energy()));
            case REMOTE -> new AssistantReply("I can open your laptop connection in RustDesk. You’ll authenticate there.",
                "Open Remote Laptop", this::showRemoteLaptop);
            case HELP -> new AssistantReply("Ask me what’s due, how to use your next 20 minutes, or how your week looks.", null, null);
        };
    }

    private void showRemoteLaptop() {
        LinearLayout content = dialogBody();
        addText(content, "Use your phone as a screen, mouse, and keyboard for your laptop through RustDesk.", 16, INK, false);
        addText(content, "Install RustDesk on both devices. On your laptop, open RustDesk and enter the ID it shows.", 15, MUTED, false);
        EditText device = field(content, "Your laptop’s RustDesk ID",
            getPreferences(MODE_PRIVATE).getString("remoteLaptopId", ""));
        device.setSingleLine();
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Remote laptop").setView(scroll(content))
            .setNegativeButton("Close", null).create();
        addButton(content, "Connect in RustDesk", true, () -> {
            String id = configuredLaptopId(device);
            if (id.isEmpty()) return;
            storeLaptopId(id);
            var destination = new Uri.Builder().scheme("rustdesk").authority("connection")
                .appendPath("new").appendPath(id).build();
            var connection = new Intent(Intent.ACTION_VIEW, destination).setPackage("com.carriez.flutter_hbb");
            try {
                startActivity(connection);
                dialog.dismiss();
            } catch (android.content.ActivityNotFoundException | SecurityException error) {
                new AlertDialog.Builder(this).setTitle("RustDesk is needed on this phone")
                    .setMessage("Your laptop ID is saved. Install the official Android client, then return here and tap Connect in RustDesk.")
                    .setPositiveButton("Open official download", (d, which) -> openRustDeskDownload())
                    .setNegativeButton("Close", null).show();
            }
        });
        addButton(content, "Save laptop ID", false, () -> {
            String id = configuredLaptopId(device);
            if (!id.isEmpty()) {
                storeLaptopId(id);
                Toast.makeText(this, "Laptop ID saved.", Toast.LENGTH_SHORT).show();
            }
        });
        addButton(content, "RustDesk download and setup", false, this::openRustDeskDownload);
        if (!value(device).isEmpty()) addButton(content, "Forget laptop ID", false, () -> {
            getPreferences(MODE_PRIVATE).edit().remove("remoteLaptopId").apply();
            dialog.dismiss();
        });
        dialog.show();
        dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    private String configuredLaptopId(EditText device) {
        String id = value(device).replaceAll("\\s+", "");
        if (id.matches("[A-Za-z0-9][A-Za-z0-9_-]{2,31}")) return id;
        device.setError("Enter the device ID shown in RustDesk.");
        return "";
    }

    private void storeLaptopId(String id) {
        getPreferences(MODE_PRIVATE).edit().putString("remoteLaptopId", id).apply();
    }

    private void openRustDeskDownload() {
        launch(new Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/rustdesk/rustdesk/releases/latest")));
    }

    private AssistantReply suggestPrep(AssistantCommand command) {
        int time = command.minutes() > 0 ? command.minutes() : freeMinutes;
        int energy = command.energy() > 0 ? command.energy() : energyToday();
        JSONObject opportunity = suggestedOpportunity();
        boolean goal = opportunity == null;
        JSONObject item = goal ? goals.stream().filter(row -> !row.optBoolean("done")).findFirst().orElse(null) : opportunity;
        if (item == null) return new AssistantReply("Save an opportunity or choose a weekly goal action, and I’ll suggest a prep session.",
            "Save an opportunity", () -> opportunityForm(null, "", ""));
        Planner.Step full = goal ? goalStep(item) : nextStep(item);
        Planner.Step fit = Planner.fit(full, time, energy);
        return new AssistantReply("Spend " + fit.minutes() + " minutes on " + item.optString("title") + ". " + fit.label() + ".",
            "Start prep session", () -> startSession(item, full, fit, goal));
    }

    private AssistantReply deadlineReply(ZonedDateTime now) {
        JSONObject match = null;
        Deadlines.Date nearest = null;
        for (JSONObject entry : opportunities) {
            if (!active(entry)) continue;
            var date = Deadlines.next(entry, now);
            if (date != null && (nearest == null || date.at().isBefore(nearest.at()))) {
                match = entry;
                nearest = date;
            }
        }
        if (nearest == null) return new AssistantReply("You have no upcoming dates on your active opportunities.", "Open saved opportunities",
            () -> { tab = 1; render(); });
        JSONObject entry = match;
        return new AssistantReply(entry.optString("title") + " has the next date. " + nearest.label() + ".",
            "Open prep checklist", () -> opportunityDetails(entry));
    }

    private AssistantReply weeklyReply(ZonedDateTime now) {
        var requests = weeklyRequests(now, selectedWeeklyGoal());
        String answer;
        if (requests.isEmpty()) {
            answer = "Choose a weekly goal action or commit to an opportunity to get a weekly plan.";
        } else {
            int minutes = requests.stream().mapToInt(request -> request.step().minutes()).sum();
            answer = "I found " + minutes + " minutes of prep across " + requests.size() + " actions this week.";
            if (checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
                var busy = calendarBusy(now);
                if (busy != null) {
                    var first = Planner.week(now, requests, busy).stream().filter(block -> block.start() != null).findFirst().orElse(null);
                    answer += first == null ? " I didn’t find a block that fits around your calendar." :
                        " Start with " + first.request().title() + " on " + formatSlot(first.start()) + ".";
                }
            }
        }
        return new AssistantReply(answer, "Open weekly plan", this::showWeek);
    }

    private void applyHandoff(JSONObject file, boolean includeMood) {
        mergeRows(opportunities, file.optJSONArray("opportunities"), "id");
        mergeRows(goals, file.optJSONArray("goals"), "id");
        mergeRows(sessions, file.optJSONArray("sessions"), "id");
        sessions.sort(Comparator.comparingLong((JSONObject row) -> row.optLong("endedAt")).reversed());
        if (includeMood) {
            mergeRows(checkIns, file.optJSONArray("checkIns"), "date");
            checkIns.sort(Comparator.comparing((JSONObject row) -> row.optString("date")).reversed());
        }
        getPreferences(MODE_PRIVATE).edit()
            .putString("opportunities", new JSONArray(opportunities).toString())
            .putString("goals", new JSONArray(goals).toString())
            .putString("sessions", new JSONArray(sessions).toString())
            .putString("checkIns", new JSONArray(checkIns).toString()).apply();
        ReminderReceiver.update(this, false);
        render();
        handoffMessage("Handoff imported.");
    }

    private void mergeRows(List<JSONObject> local, JSONArray incoming, String identity) {
        var merged = Handoff.merge(local, incoming, identity);
        local.clear();
        local.addAll(merged);
    }

    private int energyToday() {
        JSONObject today = todayCheckIn();
        return today == null ? 3 : today.optInt("energy", 3);
    }

    private Planner.Step estimate(String type, Planner.Step step) {
        var samples = new ArrayList<Long>();
        for (JSONObject session : sessions) {
            if (session.optBoolean("completed") && !session.optBoolean("goal") &&
                type.equals(session.optString("type")) && step.label().equals(session.optString("step"))
                && session.optLong("seconds") >= 60) samples.add(session.optLong("seconds"));
        }
        if (samples.isEmpty()) return step;
        samples.sort(Long::compare);
        int minutes = (int) Math.round(samples.get(samples.size() / 2) / 300.0) * 5;
        return new Planner.Step(step.label(), Math.max(5, Math.min(120, minutes)));
    }

    private JSONObject activeSession() {
        try {
            return new JSONObject(getPreferences(MODE_PRIVATE).getString("activeSession", "{}"));
        } catch (JSONException error) {
            return new JSONObject();
        }
    }

    private void startSession(JSONObject item, Planner.Step next, Planner.Step suggested, boolean goal) {
        if (!activeSession().optString("id").isEmpty()) {
            Toast.makeText(this, "You already have a prep session running.", Toast.LENGTH_SHORT).show();
        } else {
            var session = new JSONObject();
            DeskData.touch(session);
            put(session, "itemId", item.optString("id"));
            put(session, "type", item.optString("type"));
            put(session, "title", item.optString("title"));
            put(session, "step", next.label());
            put(session, "suggestion", suggested.label());
            put(session, "goal", goal);
            put(session, "planned", suggested.minutes());
            put(session, "startedAt", System.currentTimeMillis());
            put(session, "elapsedStart", android.os.SystemClock.elapsedRealtime());
            getPreferences(MODE_PRIVATE).edit().putString("activeSession", session.toString()).apply();
        }
        tab = 0;
        render();
    }

    private long elapsedSession(JSONObject session) {
        long elapsed = android.os.SystemClock.elapsedRealtime() - session.optLong("elapsedStart");
        long wall = System.currentTimeMillis() - session.optLong("startedAt");
        return Math.max(0, Math.abs(elapsed - wall) < 60_000 ? elapsed : wall);
    }

    private void showActiveSession() {
        JSONObject session = activeSession();
        if (session.optString("id").isEmpty()) return;
        LinearLayout card = card(page, MINT);
        addText(card, "Prep session · " + session.optInt("planned") + " min planned", 15, TEAL, true);
        addText(card, session.optString("title"), 22, INK, true);
        addText(card, session.optString("suggestion"), 16, INK, false);
        var clock = new android.widget.Chronometer(this);
        clock.setBase(android.os.SystemClock.elapsedRealtime() - elapsedSession(session));
        clock.setTextColor(TEAL);
        clock.setTextSize(26);
        card.addView(clock);
        clock.start();
        clock.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { clock.start(); }
            @Override public void onViewDetachedFromWindow(View view) { clock.stop(); }
        });
        addButton(card, "Finish and log time", true, () -> finishSession(session));
        addButton(card, "Discard session", false, () -> confirmDelete("session", () -> {
            getPreferences(MODE_PRIVATE).edit().remove("activeSession").apply();
            render();
        }));
    }

    private void finishSession(JSONObject session) {
        boolean goal = session.optBoolean("goal");
        JSONObject item = (goal ? goals : opportunities).stream()
            .filter(row -> session.optString("itemId").equals(row.optString("id"))).findFirst().orElse(null);
        boolean same = item != null && (goal ? !item.optBoolean("done") && goalStep(item).label().equals(session.optString("step"))
            : completed(item) < Planner.steps(item.optString("type")).size()
                && nextStep(item).label().equals(session.optString("step")));
        var dialog = new AlertDialog.Builder(this).setTitle("Log this session")
            .setMessage("Save your time. If you finished the whole step, you can mark it done.")
            .setPositiveButton("Save time", (d, which) -> recordSession(session, null))
            .setNegativeButton("Cancel", null);
        if (same) dialog.setNeutralButton("Save and mark done", (d, which) -> recordSession(session, item));
        dialog.show();
    }

    private void recordSession(JSONObject session, JSONObject item) {
        if (!session.optString("id").equals(activeSession().optString("id"))) return;
        long ended = System.currentTimeMillis();
        put(session, "endedAt", ended);
        put(session, "seconds", elapsedSession(session) / 1000L);
        put(session, "completed", item != null);
        session.remove("elapsedStart");
        sessions.add(0, session);
        var storage = getPreferences(MODE_PRIVATE).edit().remove("activeSession")
            .putString("sessions", new JSONArray(sessions).toString());
        if (item != null) {
            DeskData.touch(item);
            if (session.optBoolean("goal")) {
                put(item, "done", true);
                put(item, "completedAt", ended);
                storage.putString("goals", new JSONArray(goals).toString());
            } else {
                setPrepProgress(item, completed(item) + 1);
                storage.putString("opportunities", new JSONArray(opportunities).toString());
            }
        }
        storage.apply();
        render();
    }

    private void showRadar() {
        LinearLayout content = dialogBody();
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Opportunity radar").setView(scroll(content))
            .setNegativeButton("Close", null).create();
        addButton(content, "Follow an RSS or Atom feed", true, () -> { dialog.dismiss(); radarForm("", false); });
        addButton(content, "Watch a page for changes", false, () -> { dialog.dismiss(); radarForm("", true); });
        if (!radarSources.isEmpty()) addButton(content, "Check sources now", false, () -> {
            RadarJob.refresh(this);
            Toast.makeText(this, "Check queued. Reopen Radar in a moment to see updates.", Toast.LENGTH_LONG).show();
            dialog.dismiss();
        });
        var seen = new java.util.HashSet<String>();
        for (JSONObject source : radarSources) {
            String id = source.optString("id");
            JSONObject result = RadarJob.result(this, id);
            LinearLayout row = card(content, Color.WHITE);
            addText(row, source.optString("title"), 20, INK, true);
            if (!source.optString("filter").isEmpty()) addText(row, "Match · " + source.optString("filter"), 15, MUTED, false);
            long checked = result.optLong("checkedAt");
            addText(row, checked == 0 ? "Waiting for first check" : "Checked " + formatSlot(
                Instant.ofEpochMilli(checked).atZone(ZoneId.systemDefault())), 14, MUTED, false);
            if (result.has("error")) addText(row, result.optString("error"), 15, MUTED, false);
            if (source.optBoolean("watch")) {
                if (result.optBoolean("changed")) {
                    addText(row, "Source changed · verify any new date on the official page", 15, TEAL, true);
                    addText(row, "Before: " + excerpt(result.optString("before")), 14, MUTED, false);
                    addButton(row, "Mark reviewed", false, () -> { RadarJob.markRead(this, id); dialog.dismiss(); showRadar(); });
                }
                if (result.has("excerpt")) addText(row, "Latest: " + excerpt(result.optString("excerpt")), 15, INK, false);
            } else {
                JSONArray entries = result.optJSONArray("entries");
                if (entries != null && entries.length() == 0) addText(row, "No matching entries.", 15, MUTED, false);
                for (int i = 0; entries != null && i < entries.length(); i++) {
                    JSONObject entry = entries.optJSONObject(i);
                    if (entry == null || !seen.add(entry.optString("link"))) continue;
                    boolean saved = opportunities.stream().anyMatch(item -> item.optString("link").equals(entry.optString("link")));
                    addText(row, entry.optString("title"), 16, INK, true);
                    if (saved) addText(row, "Saved", 14, MUTED, false);
                    else addButton(row, "Save match", false, () -> {
                        dialog.dismiss();
                        opportunityForm(null, entry.optString("title"), entry.optString("link"));
                    });
                }
            }
            addButton(row, "Open source", false, () -> launch(new Intent(Intent.ACTION_VIEW, Uri.parse(source.optString("url")))));
            addButton(row, "Remove source", false, () -> confirmDelete("source", () -> {
                radarSources.remove(source);
                save("radarSources", radarSources);
                getPreferences(MODE_PRIVATE).edit().remove("radar:" + id).apply();
                RadarJob.schedule(this);
                dialog.dismiss();
                showRadar();
            }));
        }
        dialog.show();
    }

    private String excerpt(String text) {
        return text.isEmpty() ? "Watched text missing" : text;
    }

    private void radarForm(String url, boolean watch) {
        LinearLayout form = dialogBody();
        EditText title = field(form, "Source name", Uri.parse(url).getHost());
        EditText address = field(form, watch ? "Page URL" : "Feed URL", url);
        address.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        EditText filter = field(form, watch ? "Text near the deadline, e.g. registration closes" : "Filter by a word or phrase (optional)", "");
        Spinner format = watch ? null : select(form, "Format", new String[]{"Any format", "Online", "In person"}, 0);
        AlertDialog dialog = formDialog(watch ? "Watch a page" : "Follow a feed", form);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!required(title) || (watch && !required(filter))) return;
            if (!RadarJob.isHttps(value(address))) {
                address.setError("Enter an HTTPS address");
                return;
            }
            if (radarSources.size() >= 12) {
                address.setError("Remove a source before adding another.");
                return;
            }
            var source = new JSONObject();
            put(source, "title", value(title));
            put(source, "url", value(address));
            put(source, "filter", value(filter));
            if (format != null) put(source, "format", format.getSelectedItem().toString());
            put(source, "watch", watch);
            DeskData.touch(source);
            radarSources.add(source);
            save("radarSources", radarSources);
            RadarJob.schedule(this);
            RadarJob.refresh(this);
            dialog.dismiss();
            showRadar();
        });
    }

    private void heading(String title, String subtitle) {
        addText(page, title, 37, INK, true);
        addText(page, subtitle, 16, MUTED, false);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout card(LinearLayout parent, int color) {
        LinearLayout view = column();
        view.setPadding(dp(17), dp(12), dp(17), dp(14));
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(20));
        view.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(14);
        parent.addView(view, params);
        return view;
    }

    private TextView addText(LinearLayout parent, String text, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(null, Typeface.BOLD);
        view.setPadding(0, dp(5), 0, dp(5));
        parent.addView(view, new LinearLayout.LayoutParams(-1, -2));
        return view;
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button button = new Button(this);
        button.setText(label);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setMinHeight(dp(48));
        button.setTextColor(primary ? Color.WHITE : INK);
        GradientDrawable background = new GradientDrawable();
        background.setColor(primary ? TEAL : PAPER);
        background.setCornerRadius(dp(13));
        button.setBackground(new android.graphics.drawable.RippleDrawable(
            ColorStateList.valueOf(0x22000000), background, null));
        button.setOnClickListener(view -> action.run());
        return button;
    }

    private void addButton(LinearLayout parent, String label, boolean primary, Runnable action) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(8);
        parent.addView(button(label, primary, action), params);
    }

    private LinearLayout dialogBody() {
        LinearLayout form = column();
        form.setPadding(dp(22), dp(10), dp(22), dp(10));
        return form;
    }

    private ScrollView scroll(LinearLayout content) {
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        return scroll;
    }

    private AlertDialog formDialog(String title, LinearLayout form) {
        return new AlertDialog.Builder(this).setTitle(title).setView(scroll(form))
            .setPositiveButton("Save", null).setNegativeButton("Cancel", null).show();
    }

    private EditText field(LinearLayout form, String label, String value) {
        TextView caption = addText(form, label, 14, MUTED, true);
        EditText input = new EditText(this);
        input.setId(View.generateViewId());
        caption.setLabelFor(input.getId());
        input.setText(value);
        input.setTextSize(16);
        form.addView(input, new LinearLayout.LayoutParams(-1, -2));
        return input;
    }

    private Spinner select(LinearLayout form, String label, String[] items, int index) {
        TextView caption = addText(form, label, 14, MUTED, true);
        Spinner spinner = new Spinner(this);
        spinner.setId(View.generateViewId());
        caption.setLabelFor(spinner.getId());
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, items);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setMinimumHeight(dp(48));
        spinner.setSelection(index);
        form.addView(spinner, new LinearLayout.LayoutParams(-1, -2));
        return spinner;
    }

    private int index(String[] options, String value) {
        for (int i = 0; i < options.length; i++) if (options[i].equals(value)) return i;
        return 0;
    }

    private String value(EditText input) {
        return input.getText().toString().trim();
    }

    private boolean required(EditText input) {
        if (!value(input).isEmpty()) return true;
        input.setError("Enter a value");
        input.requestFocus();
        return false;
    }
}
