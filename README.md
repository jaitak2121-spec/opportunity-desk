# Opportunity Desk

A native Android planner for finding time to pursue hackathons, internships, scholarships, and personal goals.

## Download

- [Android APK](https://github.com/jaitak2121-spec/opportunity-desk/releases/latest/download/Opportunity-Desk-Android.apk) · Android 8.0 or later
- [Desktop companion ZIP](https://github.com/jaitak2121-spec/opportunity-desk/releases/latest/download/Opportunity-Desk-Desktop.zip) · Python 3.9+ with Tkinter. On macOS, extract the ZIP and open **Open Opportunity Desk.command**. You can also run `python3 opportunity_desk.py` from the extracted folder.

## Use it

- Share a link to **Opportunity Desk** from Android's Share menu. Save separate registration, event, and submission dates, with optional times and time zones.
- Open **Today** for a prep step sized to your available time and energy. Run a timer, log the time, and mark a step complete. Completed sessions refine future estimates for the same task type.
- Use **Plan the next 7 days** to see deadlines and suggested prep blocks for up to two committed opportunities and one weekly goal. Review and save calendar events in your calendar app. The weekly review shows completed actions and logged sessions.
- In **Saved**, enable deadline notifications for committed opportunities. The app schedules reminders around 24 and 3 hours before a date and opens the item's prep checklist when tapped. Android battery settings can delay delivery.
- In **Opportunity radar**, follow chosen RSS or Atom feeds, filter by topic or format, or watch a short excerpt of an HTTPS page. Review a flagged change against the source page. Dates are saved from your own confirmation.
- In **Goals**, define a long-term outcome, a monthly milestone, and a weekly action. Start with a template for a hackathon, portfolio, or learning goal, or write your own.
- In **Check-in**, optionally record mood, energy, and a note. You can review, edit, or delete past entries.
- In **Today → Talk to Desk Assistant**, tap **Speak**, allow microphone access if prompted, and wait for **Listening… speak now**. Try “What’s due?”, “Plan my week”, or “I have twenty minutes and low energy.” The assistant reads from your local planner. Voice input uses on-device recognition when available. If you choose your phone’s speech service, it may use the internet. Spoken replies use an installed offline English voice. If speech recognition is unavailable, use your keyboard’s microphone or type in the same panel.

The app stores entries on your device and requires no account or model API. Calendar blocks use your phone's local time and use the day before a cutoff when its exact time is unknown. Radar requests the source URLs you add and checks them approximately every six hours, subject to Android scheduling. It compares text around a phrase on static pages. Feed format filters use words in the title or description.

## Phone and laptop

1. In Android, go to **Goals → Phone / laptop handoff → Export handoff file**. Optional mood and energy notes are excluded by default.
2. Transfer the exported JSON file or save it to a shared location you control. On your laptop, run `python3 desktop/opportunity_desk.py` with Python 3.9+ and Tkinter installed, then choose **Open handoff**.
3. Edit prep progress, status, notes, or goal actions and select **Save handoff as…**. On Android, choose **Import edits** and pick the updated file.

Handoff is an explicit file transfer. Imports keep the newer version of each item and preserve local items absent from the file. Deletions are local and may reappear if imported from an older file. A handoff file is readable JSON, so keep it private and enable mood export only when you want those notes in the file.

## Control your laptop from Android

1. Install [RustDesk](https://github.com/rustdesk/rustdesk/releases/latest) on the laptop and your phone. The desktop companion's **Remote access setup** button opens the setup guide.
2. Open RustDesk on your laptop. Follow the [macOS setup guide](https://rustdesk.com/docs/en/client/mac/) if you need to grant screen recording and keyboard or mouse access.
3. On Android, open **Today → Remote laptop**, enter the laptop's RustDesk ID, and tap **Connect in RustDesk**. You can also ask Desk Assistant “Connect to my laptop.”
4. Approve the connection or authenticate in RustDesk. Opportunity Desk only stores the laptop ID locally. RustDesk handles authentication and the remote session.

## Build

Use JDK 17 and the Android 35 SDK. Open this directory in Android Studio, or use the included Gradle wrapper:

```sh
./gradlew :app:assembleDebug :app:lintDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`. Install it on an Android 8.0 or later device with `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
