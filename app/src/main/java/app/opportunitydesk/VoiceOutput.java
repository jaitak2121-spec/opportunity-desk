package app.opportunitydesk;

import android.app.Activity;
import android.speech.tts.TextToSpeech;
import android.widget.Toast;
import java.util.Comparator;
import java.util.Locale;

final class VoiceOutput {
    private final Activity activity;
    private TextToSpeech engine;
    private boolean initialized;
    private boolean ready;
    private String waiting;

    VoiceOutput(Activity activity) {
        this.activity = activity;
    }

    void speak(String text) {
        if (ready) {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "desk-answer");
        } else if (initialized) {
            Toast.makeText(activity, "Install an offline English voice in your phone’s text-to-speech settings.",
                Toast.LENGTH_LONG).show();
        } else {
            waiting = text;
            if (engine == null) engine = new TextToSpeech(activity, status ->
                new android.os.Handler(activity.getMainLooper()).post(() -> onReady(status)));
        }
    }

    private void onReady(int status) {
        if (activity.isDestroyed() || engine == null) return;
        initialized = true;
        if (status == TextToSpeech.SUCCESS && engine.getVoices() != null) {
            var voice = engine.getVoices().stream()
                .filter(candidate -> !candidate.isNetworkConnectionRequired() && "en".equals(candidate.getLocale().getLanguage())
                    && (candidate.getFeatures() == null || !candidate.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)))
                .max(Comparator.comparingInt(candidate -> candidate.getLocale().equals(Locale.getDefault()) ? 1 : 0))
                .orElse(null);
            ready = voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS;
        }
        String reply = waiting;
        waiting = null;
        if (reply != null) speak(reply);
    }

    void stop() {
        waiting = null;
        if (engine != null) engine.stop();
    }

    void close() {
        stop();
        if (engine != null) engine.shutdown();
        engine = null;
    }
}
