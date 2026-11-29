# Opportunity Desk

A native Android planner for finding time to pursue hackathons, internships, scholarships, and personal goals.

## Use it

- Share a link to **Opportunity Desk** from Android's Share menu. Save the deadline and track whether you're considering, committed to, or finished with it.
- Open **Today** to get a prep step sized to your available time and energy. Mark steps complete as you go.
- Tap **Find calendar time** to check visible Android calendars for a free block. Review and save the event in your calendar app.
- In **Goals**, define a long-term outcome, a monthly milestone, and a weekly action. Start with a template for a hackathon, portfolio, or learning goal, or write your own.
- In **Check-in**, optionally record mood, energy, and a note. You can review, edit, or delete past entries.

Suggestions use built-in checklists. Enter opportunity deadlines yourself and use the notes field for the exact cutoff time and time zone. Calendar suggestions use your phone's local time and look for space before the deadline day. The app stores your entries on the device and requires no account or model API.

## Build

Use JDK 17 and the Android 35 SDK. Open this directory in Android Studio, or use the included Gradle wrapper:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Install it on an Android 8.0 or later device with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
