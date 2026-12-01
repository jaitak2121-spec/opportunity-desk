package app.opportunitydesk;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;

final class OwnerVoice {
    static final String PROFILE = "androidOwnerVoiceV1";
    private static final int RATE = 16_000;
    private static final int FRAME = RATE / 20;
    private static final double THRESHOLD = 0.53;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor();
    private Capture current;

    private static final class Capture {
        volatile boolean finish;
        volatile boolean cancel;
    }

    OwnerVoice(Context context) { this.context = context; }

    boolean enrolled() { return DeskData.prefs(context).contains(PROFILE); }
    boolean busy() { return current != null; }
    void finish() { if (current != null) current.finish = true; }
    void cancel() {
        if (current != null) current.cancel = true;
        current = null;
    }
    void close() { cancel(); worker.shutdownNow(); }

    void enrollSample(Consumer<float[]> done, Consumer<String> error) {
        capture(false, this::embedding, done, error);
    }

    void recognize(Consumer<String> done, Consumer<String> error) {
        capture(true, audio -> {
            float[] match = embedding(audio);
            var profile = new JSONArray(DeskData.prefs(context).getString(PROFILE, "[]"));
            int matched = 0;
            for (int i = 0; i < profile.length(); i++) {
                var row = profile.getJSONArray(i);
                float[] vector = new float[row.length()];
                for (int j = 0; j < vector.length; j++) vector[j] = (float) row.getDouble(j);
                if (similarity(vector, match) >= THRESHOLD) matched++;
            }
            if (profile.length() != 3 || matched < 2) throw new IllegalArgumentException("Voice didn’t match. Try a longer phrase.");
            return transcribe(audio);
        }, done, error);
    }

    boolean consistent(List<float[]> samples, float[] sample) {
        return samples.stream().allMatch(previous -> similarity(previous, sample) >= THRESHOLD);
    }

    void save(List<float[]> samples) throws JSONException {
        var profile = new JSONArray();
        for (float[] sample : samples) {
            var row = new JSONArray();
            for (float value : sample) row.put((double) value);
            profile.put(row);
        }
        DeskData.prefs(context).edit().putString(PROFILE, profile.toString()).apply();
    }

    private interface Work<T> { T run(float[] audio) throws JSONException; }

    private <T> void capture(boolean untilPause, Work<T> work, Consumer<T> done, Consumer<String> error) {
        cancel();
        var task = new Capture();
        current = task;
        worker.execute(() -> {
            T result = null;
            String failure = null;
            try {
                float[] audio = record(task, untilPause);
                if (task.cancel) return;
                result = work.run(audio);
            } catch (IllegalArgumentException problem) {
                failure = problem.getMessage();
            } catch (RuntimeException | JSONException | LinkageError problem) {
                failure = "Local voice processing failed. Try again or use typed input.";
            }
            T value = result;
            String message = failure;
            main.post(() -> {
                if (current != task) return;
                current = null;
                if (message == null) done.accept(value);
                else error.accept(message);
            });
        });
    }

    @SuppressLint("MissingPermission")
    private float[] record(Capture task, boolean untilPause) {
        if (task.cancel) return new float[0];
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalArgumentException("Allow microphone access to record your voice.");
        }
        int minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum < 0) throw new IllegalArgumentException("This microphone doesn’t support local voice capture.");
        var recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, FRAME * 8));
        var frame = new short[FRAME];
        var audio = new float[RATE * (untilPause ? 9 : 5)];
        int offset = 0, start = -1, last = 0, voiced = 0;
        try {
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalArgumentException("Couldn’t open the microphone.");
            recorder.startRecording();
            while (!task.cancel && !task.finish && offset + FRAME <= audio.length) {
                int count = recorder.read(frame, 0, frame.length, AudioRecord.READ_BLOCKING);
                if (count <= 0) throw new IllegalArgumentException("Couldn’t read microphone audio.");
                double sum = 0;
                int frameStart = offset;
                for (int i = 0; i < count; i++) {
                    float sample = frame[i] / 32768f;
                    audio[offset++] = sample;
                    sum += sample * sample;
                }
                if (sum / count >= 0.000025) {
                    if (start < 0) start = frameStart;
                    last = offset;
                    voiced += count;
                }
                if (untilPause && start >= 0 && offset - last >= RATE) break;
            }
        } finally {
            recorder.release();
        }
        if (task.cancel) return new float[0];
        if (voiced < RATE * 3 / 5) throw new IllegalArgumentException("I need a little more speech. Try a full sentence.");
        return Arrays.copyOfRange(audio, Math.max(0, start - RATE / 5), Math.min(offset, last + RATE / 5));
    }

    private float[] embedding(float[] audio) {
        var configuration = new SpeakerEmbeddingExtractorConfig("speaker.onnx", 2, false, "cpu");
        var extractor = new SpeakerEmbeddingExtractor(context.getAssets(), configuration);
        try {
            var stream = extractor.createStream();
            try {
                stream.acceptWaveform(audio, RATE);
                stream.inputFinished();
                if (!extractor.isReady(stream)) throw new IllegalArgumentException("Speak a little longer and try again.");
                float[] result = extractor.compute(stream);
                if (result == null || similarity(result, result) < 0.99) throw new IllegalArgumentException("Couldn’t use that sample.");
                return result;
            } finally { stream.release(); }
        } finally { extractor.release(); }
    }

    private String transcribe(float[] audio) {
        var configuration = new OfflineRecognizerConfig();
        var model = configuration.getModelConfig();
        model.getMoonshine().setEncoder("moonshine/encoder_model.ort");
        model.getMoonshine().setMergedDecoder("moonshine/decoder_model_merged.ort");
        model.setTokens("moonshine/tokens.txt");
        model.setModelType("moonshine");
        model.setNumThreads(2);
        var recognizer = new OfflineRecognizer(context.getAssets(), configuration);
        try {
            var stream = recognizer.createStream();
            try {
                stream.acceptWaveform(audio, RATE);
                recognizer.decode(stream);
                return recognizer.getResult(stream).getText().trim();
            } finally { stream.release(); }
        } finally { recognizer.release(); }
    }

    private static double similarity(float[] left, float[] right) {
        if (left.length != right.length) return 0;
        double product = 0, leftNorm = 0, rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            product += (double) left[i] * right[i];
            leftNorm += (double) left[i] * left[i];
            rightNorm += (double) right[i] * right[i];
        }
        double norm = Math.sqrt(leftNorm * rightNorm);
        return norm > 0 && Double.isFinite(norm) ? product / norm : 0;
    }
}
