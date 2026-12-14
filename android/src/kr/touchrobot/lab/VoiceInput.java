package kr.touchrobot.lab;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;

import java.util.ArrayList;
import java.util.List;

final class VoiceInput {
    interface Callbacks {
        void ready();
        void heard(VoiceCommand.Match match);
        void failed(String message);
    }

    interface Transcript {
        void heard(String text);
    }

    private final Transcript transcript;
    private final Context context;
    private final Callbacks callbacks;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Intent request = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5);
    private final Runnable startNext = this::listen;
    private final Runnable timeout = () -> retry("음성 인식 응답을 기다리는 중");
    private SpeechRecognizer recognizer;
    private Session session;
    private boolean running;
    private boolean onDevice;
    private int errors;

    VoiceInput(Context context, Callbacks callbacks) {
        this(context, callbacks, null);
    }

    VoiceInput(Context context, Callbacks callbacks, Transcript transcript) {
        this.context = context;
        this.transcript = transcript;
        this.callbacks = callbacks;
        if (Build.VERSION.SDK_INT >= 33) {
            request.putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS,
                    new ArrayList<>(List.of("파란 버튼 눌러 줘", "빨간 버튼 눌러 줘",
                            "초록색 버튼 눌러 줘", "원점 복귀시켜 줘", "처음 위치로 돌아가 줘",
                            "혁아", "탭핀아", "마이크 꺼 줘")));
        }
    }

    void start() {
        if (running) return;
        running = true;
        onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context);
        errors = 0;
        listen();
    }

    void stop() {
        running = false;
        handler.removeCallbacks(startNext);
        releaseRecognizer();
    }

    private void listen() {
        if (!running) return;
        try {
            if (recognizer == null && !openRecognizer()) {
                stopWithMessage("한국어 음성 인식 서비스를 확인해 주세요");
                return;
            }
            handler.postDelayed(timeout, 25_000);
            session.speechStarted = false;
            recognizer.startListening(request);
        } catch (SecurityException error) {
            stopWithMessage("마이크 권한을 허용해 주세요");
        } catch (ActivityNotFoundException | IllegalStateException error) {
            retry("음성 인식 서비스에 연결하는 중");
        }
    }

    private boolean openRecognizer() {
        if (onDevice) {
            recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context);
        } else if (SpeechRecognizer.isRecognitionAvailable(context)) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(context);
        } else {
            return false;
        }
        session = new Session();
        recognizer.setRecognitionListener(session);
        return true;
    }

    private void releaseRecognizer() {
        handler.removeCallbacks(timeout);
        session = null;
        if (recognizer != null) {
            recognizer.destroy();
            recognizer = null;
        }
    }

    private void next(long delay) {
        handler.removeCallbacks(timeout);
        if (running) handler.postDelayed(startNext, delay);
    }

    private void stopWithMessage(String message) {
        stop();
        callbacks.failed(message);
    }

    private void retry(String message) {
        releaseRecognizer();
        errors = Math.min(errors + 1, 5);
        if (onDevice && errors >= 2) {
            onDevice = false;
            errors = 1;
        }
        callbacks.failed(message);
        next(Math.min(12_000L, 1_000L << (errors - 1)));
    }

    private final class Session implements RecognitionListener {
        private boolean speechStarted;

        @Override public void onResults(Bundle results) {
            if (session != this || !running) return;
            errors = 0;
            ArrayList<String> phrases = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (phrases != null && !phrases.isEmpty()) {
                if (transcript == null) {
                    callbacks.heard(VoiceCommand.choose(phrases,
                            results.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)));
                } else {
                    transcript.heard(phrases.get(0));
                }
            } else if (speechStarted) {
                callbacks.heard(VoiceCommand.choose(null, null));
            }
            next(300);
        }

        @Override public void onError(int error) {
            if (session != this || !running) return;
            switch (error) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                    if (speechStarted) callbacks.heard(VoiceCommand.choose(null, null));
                    errors = 0;
                    next(600);
                    break;
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    errors = 0;
                    next(600);
                    break;
                case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
                case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                    if (onDevice) {
                        onDevice = false;
                        releaseRecognizer();
                        next(300);
                    } else {
                        stopWithMessage("기기 음성 인식에서 한국어를 설정해 주세요");
                    }
                    break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    stopWithMessage("마이크 권한과 접근 설정을 확인해 주세요");
                    break;
                default:
                    retry("음성 인식 연결 재시도 중");
            }
        }

        @Override public void onReadyForSpeech(Bundle params) {
            if (session == this && running) callbacks.ready();
        }
        @Override public void onBeginningOfSpeech() {
            speechStarted = true;
        }
        @Override public void onRmsChanged(float rms) {}
        @Override public void onBufferReceived(byte[] bytes) {}
        @Override public void onEndOfSpeech() {}
        @Override public void onPartialResults(Bundle results) {}
        @Override public void onEvent(int type, Bundle params) {}
    }
}
