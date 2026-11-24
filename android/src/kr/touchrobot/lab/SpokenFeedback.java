package kr.touchrobot.lab;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.util.Locale;

final class SpokenFeedback {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable resumeListening;
    private final Runnable resume = this::resume;
    private final TextToSpeech speaker;
    private boolean ready;
    private boolean closed;
    private String pending;
    private int sequence;

    SpokenFeedback(Context context, Runnable resumeListening) {
        this.resumeListening = resumeListening;
        speaker = new TextToSpeech(context, status -> main.post(() -> initialize(status)));
    }

    private void initialize(int status) {
        if (closed || status != TextToSpeech.SUCCESS) return;
        ready = speaker.setLanguage(Locale.KOREA) >= TextToSpeech.LANG_AVAILABLE;
        if (!ready) return;
        speaker.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
        speaker.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) {}
            @Override public void onDone(String id) { postCompletion(id); }
            @Override public void onError(String id) { postCompletion(id); }
        });
    }

    boolean busy() {
        return pending != null;
    }

    void speak(String message, Runnable pauseListening) {
        if (!ready) return;
        main.removeCallbacks(resume);
        String id = Integer.toString(++sequence);
        pending = id;
        pauseListening.run();
        if (speaker.speak(message, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.SUCCESS) {
            main.postDelayed(resume, 10_000);
        } else {
            complete(id);
        }
    }

    private void postCompletion(String id) {
        main.post(() -> complete(id));
    }

    private void complete(String id) {
        if (!id.equals(pending)) return;
        main.removeCallbacks(resume);
        main.postDelayed(resume, 250);
    }

    private void resume() {
        if (pending == null) return;
        pending = null;
        speaker.stop();
        resumeListening.run();
    }

    void cancel() {
        main.removeCallbacks(resume);
        if (pending == null) return;
        pending = null;
        speaker.stop();
    }

    void close() {
        closed = true;
        ready = false;
        cancel();
        speaker.shutdown();
    }
}
