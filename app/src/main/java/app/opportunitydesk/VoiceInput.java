package app.opportunitydesk;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import java.util.List;
import java.util.Locale;

final class VoiceInput {
    interface Listener {
        void status(String message);
        void result(String words);
        void failed(String message);
    }

    private final Context context;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private SpeechRecognizer current;

    VoiceInput(Context context) { this.context = context; }

    boolean hasLocalRecognizer() {
        return Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context);
    }

    boolean hasSystemRecognizer() {
        return SpeechRecognizer.isRecognitionAvailable(context);
    }

    Intent request(boolean offline) {
        Locale language = Locale.getDefault();
        var prefs = DeskData.prefs(context);
        String preferred = prefs.getString("speechLanguage", "");
        var intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, !preferred.isEmpty() ? preferred :
                "en".equals(language.getLanguage()) ? language.toLanguageTag() : Locale.US.toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline);
        if (Build.VERSION.SDK_INT >= 33) {
            var vocabulary = new java.util.ArrayList<String>();
            for (String term : prefs.getString("speechVocabulary", "").split("[,\\n]")) {
                if (!term.trim().isEmpty()) vocabulary.add(term.trim());
            }
            if (!vocabulary.isEmpty()) intent.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, vocabulary);
        }
        return intent;
    }

    void start(boolean local, Listener listener) {
        cancel();
        try {
            SpeechRecognizer engine;
            if (local && Build.VERSION.SDK_INT >= 31) {
                engine = SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
            } else if (!local) {
                engine = SpeechRecognizer.createSpeechRecognizer(context);
            } else {
                listener.failed("On-device speech recognition is unavailable.");
                return;
            }
            current = engine;
            engine.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) {
                    if (current == engine) listener.status("Listening… speak now.");
                }
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float rms) {}
                @Override public void onBufferReceived(byte[] buffer) {}
                @Override public void onEndOfSpeech() {
                    if (current == engine) listener.status("Recognizing your question…");
                }
                @Override public void onError(int error) {
                    if (current != engine) return;
                    cancel();
                    listener.failed(errorMessage(error));
                }
                @Override public void onResults(Bundle results) {
                    if (current != engine) return;
                    String words = firstWords(results == null ? null :
                        results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION));
                    cancel();
                    if (words.isEmpty()) listener.failed("I didn’t catch that. Tap Speak and try again.");
                    else listener.result(words);
                }
                @Override public void onPartialResults(Bundle results) {}
                @Override public void onEvent(int type, Bundle params) {}
            });
            listener.status("Starting microphone…");
            engine.startListening(request(local));
            timer.postDelayed(() -> {
                if (current != engine) return;
                cancel();
                listener.failed("Speech recognition timed out. Try speaking again.");
            }, 20_000);
        } catch (RuntimeException error) {
            cancel();
            listener.failed("Couldn’t start speech recognition. Check microphone access or try phone speech.");
        }
    }

    boolean isListening() { return current != null; }

    void finish() {
        if (current != null) current.stopListening();
    }

    void cancel() {
        timer.removeCallbacksAndMessages(null);
        var engine = current;
        current = null;
        if (engine != null) engine.destroy();
    }

    static String firstWords(List<String> options) {
        if (options == null) return "";
        for (String option : options) if (option != null && !option.trim().isEmpty()) return option.trim();
        return "";
    }

    private static String errorMessage(int error) {
        return switch (error) {
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Allow microphone access in Android settings to speak.";
            case SpeechRecognizer.ERROR_AUDIO -> "Couldn’t record audio. Check that your microphone is on.";
            case SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "I didn’t catch that. Tap Speak and try again.";
            case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                "English speech isn’t available in this recognizer. Try phone speech or install English speech data.";
            case SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                "Your phone’s speech service couldn’t connect. Try again when you’re online.";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The microphone is busy. Close other voice apps and try again.";
            default -> "Speech recognition stopped. Try again or use your phone’s speech screen.";
        };
    }
}
