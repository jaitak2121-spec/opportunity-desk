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
    private LinearLayout page;
    private int tab;
    private int freeMinutes = 30;
    private Runnable afterCalendarPermission;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        load("opportunities", opportunities);
        load("goals", goals);
        load("checkIns", checkIns);
        tab = state == null ? 0 : state.getInt("tab");
        freeMinutes = state == null ? 30 : state.getInt("minutes", 30);
        render();
        if (state == null) openShare(getIntent());
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt("tab", tab);
        state.putInt("minutes", freeMinutes);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openShare(intent);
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
        JSONObject choice = opportunities.stream().filter(this::active)
            .filter(item -> completed(item) < Planner.steps(item.optString("type")).size())
            .filter(item -> deadline(item) == null || !deadline(item).isBefore(LocalDate.now()))
            .min(Comparator.comparing((JSONObject item) -> !item.optString("state").equals("Committed"))
                .thenComparing(item -> deadline(item) == null ? LocalDate.MAX : deadline(item))).orElse(null);
        if (choice == null) {
            LinearLayout card = card(page, MINT);
            addText(card, "Make room for an opportunity", 23, INK, true);
            addText(card, "Share a link from another app or save one here to get a prep checklist.", 16, MUTED, false);
            addButton(card, "Save an opportunity", true, () -> opportunityForm(null, "", ""));
        } else {
            Planner.Step next = Planner.steps(choice.optString("type")).get(completed(choice));
            Planner.Step recommendation = Planner.fit(next, freeMinutes, energy);
            LinearLayout card = card(page, MINT);
            addText(card, choice.optString("title"), 24, INK, true);
            addText(card, recommendation.label() + " · " + recommendation.minutes() + " min", 17, INK, false);
            addText(card, deadlineLabel(choice), 14, MUTED, false);
            addButton(card, "Find calendar time", true, () -> planBlock(choice.optString("title"), deadline(choice), recommendation));
            addButton(card, "Open prep checklist", false, () -> opportunityDetails(choice));
        }
        if (!goals.isEmpty()) {
            addText(page, "This week", 23, INK, true);
            for (JSONObject goal : goals) {
                if (goal.optBoolean("done")) continue;
                LinearLayout card = card(page, Color.WHITE);
                addText(card, goal.optString("title"), 19, INK, true);
                addText(card, goal.optString("week"), 16, MUTED, false);
                addButton(card, "Plan a work session", false, () -> {
                    Planner.Step step = Planner.fit(new Planner.Step(goal.optString("week"), 25), freeMinutes, energy);
                    planBlock(goal.optString("title"), null, step);
                });
                break;
            }
        }
    }

    private void showSaved() {
        heading("Opportunities", "Keep deadlines and your next prep step together.");
        addButton(page, "Save an opportunity", true, () -> opportunityForm(null, "", ""));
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
        LocalDate[] selected = {deadline(entry)};
        Button date = button(deadlineLabel(entry), false, () -> {});
        date.setOnClickListener(view -> {
            LocalDate initial = selected[0] == null ? LocalDate.now() : selected[0];
            new DatePickerDialog(this, (picker, year, month, day) -> {
                selected[0] = LocalDate.of(year, month + 1, day);
                date.setText(getString(R.string.deadline_value, formatDate(selected[0])));
            }, initial.getYear(), initial.getMonthValue() - 1, initial.getDayOfMonth()).show();
        });
        form.addView(date);
        addButton(form, "Clear deadline", false, () -> { selected[0] = null; date.setText(R.string.deadline_empty); });
        EditText notes = field(form, "Notes or exact cutoff time", entry.optString("notes"));
        AlertDialog dialog = formDialog(existing == null ? "Save an opportunity" : "Edit opportunity", form);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (!required(name)) return;
            String url = value(source);
            if (!url.isEmpty() && (!URL.matcher(url).matches() || Uri.parse(url).getHost() == null)) {
                source.setError("Enter an http or https link");
                return;
            }
            String type = kind.getSelectedItem().toString();
            if (!type.equals(entry.optString("type"))) put(entry, "completed", 0);
            put(entry, "title", value(name));
            put(entry, "link", url);
            put(entry, "type", type);
            put(entry, "state", state.getSelectedItem().toString());
            put(entry, "deadline", selected[0] == null ? "" : selected[0].toString());
            put(entry, "notes", value(notes));
            if (existing == null) opportunities.add(0, entry);
            save("opportunities", opportunities);
            dialog.dismiss();
            tab = 1;
            render();
        });
    }

    private void opportunityDetails(JSONObject entry) {
        LinearLayout content = dialogBody();
        addText(content, deadlineLabel(entry), 15, MUTED, false);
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
            addButton(content, "Complete next step", true, () -> {
                put(entry, "completed", done + 1);
                save("opportunities", opportunities);
                dialog.dismiss();
                render();
                opportunityDetails(entry);
            });
        }
        if (done > 0) addButton(content, "Undo last step", false, () -> {
            put(entry, "completed", done - 1);
            save("opportunities", opportunities);
            dialog.dismiss();
            render();
            opportunityDetails(entry);
        });
        if (!entry.optString("link").isEmpty()) addButton(content, "Open source link", false,
            () -> launch(new Intent(Intent.ACTION_VIEW, Uri.parse(entry.optString("link")))));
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
        JSONObject entry = existing == null ? new JSONObject() : existing;
        LinearLayout form = dialogBody();
        String[] levels = {"1 · Very low", "2 · Low", "3 · Medium", "4 · Good", "5 · High"};
        Spinner mood = select(form, "Mood", levels, entry.optInt("mood", 3) - 1);
        Spinner energy = select(form, "Energy", levels, entry.optInt("energy", 3) - 1);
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
            save("checkIns", checkIns);
            dialog.dismiss();
            render();
        });
    }

    private void planBlock(String title, LocalDate deadline, Planner.Step step) {
        if (checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            new AlertDialog.Builder(this).setTitle("Find time in your calendar")
                .setMessage("Allow calendar access to check for conflicts, or open your calendar to pick a time yourself.")
                .setPositiveButton("Allow access", (dialog, which) -> {
                    afterCalendarPermission = () -> planBlock(title, deadline, step);
                    requestPermissions(new String[]{Manifest.permission.READ_CALENDAR}, 1);
                })
                .setNeutralButton("Pick a time myself", (dialog, which) -> insertBlock(title, step, null))
                .setNegativeButton("Cancel", null).show();
            return;
        }
        ZonedDateTime now = ZonedDateTime.now();
        List<Planner.Busy> busy = new ArrayList<>();
        Uri.Builder range = CalendarContract.Instances.CONTENT_URI.buildUpon();
        range.appendPath(Long.toString(now.toInstant().toEpochMilli()));
        range.appendPath(Long.toString(now.plusDays(7).toInstant().toEpochMilli()));
        try (var events = getContentResolver().query(range.build(), new String[]{
            CalendarContract.Instances.BEGIN, CalendarContract.Instances.END
        }, CalendarContract.Events.AVAILABILITY + " != ? AND " + CalendarContract.Calendars.VISIBLE + " = 1",
            new String[]{Integer.toString(CalendarContract.Events.AVAILABILITY_FREE)}, null)) {
            if (events == null) throw new IllegalStateException("Calendar provider unavailable");
            while (events.moveToNext()) busy.add(new Planner.Busy(
                java.time.Instant.ofEpochMilli(events.getLong(0)), java.time.Instant.ofEpochMilli(events.getLong(1))));
        } catch (RuntimeException error) {
            new AlertDialog.Builder(this).setMessage("Calendar availability is unavailable. Choose a time in your calendar.")
                .setPositiveButton("Open calendar", (dialog, which) -> insertBlock(title, step, null))
                .setNegativeButton("Cancel", null).show();
            return;
        }
        ZonedDateTime start = Planner.firstSlot(now, deadline == null ? null : deadline.minusDays(1), step.minutes(), busy);
        String message = start == null ? "No free block found in the next seven days before the deadline day."
            : start.format(DateTimeFormatter.ofPattern("EEE, d MMM · h:mm a")) + " · " + step.minutes() + " min\n" + step.label();
        new AlertDialog.Builder(this).setTitle(start == null ? "Find another time" : "Suggested prep block").setMessage(message)
            .setPositiveButton("Open calendar", (dialog, which) -> insertBlock(title, step, start))
            .setNegativeButton("Cancel", null).show();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(requestCode, permissions, result);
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

    private LocalDate deadline(JSONObject item) {
        String date = item.optString("deadline");
        return date.isEmpty() ? null : LocalDate.parse(date);
    }

    private String formatDate(LocalDate date) {
        return date.format(DateTimeFormatter.ofPattern("EEE, d MMM uuuu"));
    }

    private String deadlineLabel(JSONObject entry) {
        LocalDate date = deadline(entry);
        return date == null ? "Set a deadline" : (date.isBefore(LocalDate.now()) ? "Deadline passed · " : "Deadline · ") + formatDate(date);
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
