package com.laiba.assistant;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Java orchestration layer for Gemini Live.
 *
 * Owns WebSocket lifecycle, audio capture, playback,
 * callbacks and session resource cleanup.
 */
public final class GeminiLiveViewModel {

    private static final String TAG = "LaibaLiveViewModel";

    public interface Listener {
        void onStatusChanged(String status);
        void onInputTranscript(String text);
        void onOutputTranscript(String text);
        void onDisconnected(String reason);
        void onError(String message);
    }

    private final Handler mainHandler =
        new Handler(Looper.getMainLooper());

    private volatile Context applicationContext;

    private final AtomicBoolean active =
        new AtomicBoolean(false);

    private volatile boolean muted = false;

    private volatile GeminiAudioEngine audioEngine;
    private volatile GeminiLiveWebSocketClient wsClient;
    private volatile Listener listener;

    public GeminiLiveViewModel(Context context, Listener listener) {
        this.listener = listener;
    }

    private void dispatch(Consumer<Listener> action) {
        mainHandler.post(() -> {
            Listener current = listener;
            if (current != null) {
                action.accept(current);
            }
        });
    }

    private void status(String value) {
        dispatch(l -> l.onStatusChanged(value));
    }

    public synchronized boolean start(String apiKey) {

        if (active.get()) {
            return false;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            dispatch(l -> l.onError("Gemini API key is missing."));
            return false;
        }

        active.set(true);
        muted = false;

        try {
            GeminiAudioEngine engine =
                new GeminiAudioEngine(
                    getApplicationContext(),
                    new GeminiAudioEngine.Listener() {

                @Override
                public void onPcmCaptured(short[] samples) {
                    GeminiLiveWebSocketClient client = wsClient;

                    if (active.get() &&
                        !muted &&
                        client != null &&
                        client.isSetupComplete()) {

                        client.sendAudioChunk(samples);
                    }
                }

                @Override
                public void onSpeechFinished() {
                    GeminiLiveWebSocketClient client = wsClient;

                    if (active.get() &&
                        client != null &&
                        client.isSetupComplete()) {

                        if (client.sendTurnComplete()) {
                            status("Laiba is thinking...");
                        }
                    }
                }

                @Override
                public void onUserSpeechStarted() {
                    if (active.get()) {
                        status("Listening to you...");
                    }
                }

                @Override
                public void onBargeInDetected() {
                    GeminiLiveWebSocketClient client = wsClient;

                    if (active.get() &&
                        client != null &&
                        client.isSetupComplete()) {

                        client.sendInterrupt();
                        status("Listening...");
                    }
                }

                @Override
                public void onPlaybackFinished() {
                    if (active.get()) {
                        status("Listening...");
                    }
                }

                @Override
                public void onAudioLevel(float level) { }

                @Override
                public void onSpectrumData(float[] bands, float rms) { }

                @Override
                public void onError(String message) {
                    failSession("Audio error: " + message);
                }
            });

            audioEngine = engine;

            GeminiLiveWebSocketClient client =
                new GeminiLiveWebSocketClient();

            wsClient = client;

            client.setListener(
                new GeminiLiveWebSocketClient.Listener() {

                @Override
                public void onConnected() {
                    if (active.get()) {
                        status("Connected — setting up...");
                    }
                }

                @Override
                public void onSetupComplete() {
                    if (!active.get()) return;

                    GeminiAudioEngine current = audioEngine;

                    if (current == null || !current.start()) {
                        failSession(
                            "Microphone initialization failed.");
                        return;
                    }

                    status("Listening...");
                }

                @Override
                public void onDisconnected(String reason) {
                    if (!active.compareAndSet(true, false)) {
                        return;
                    }

                    releaseResources();

                    dispatch(l ->
                        l.onDisconnected(reason));
                }

                @Override
                public void onError(String message) {
                    failSession("Gemini error: " + message);
                }

                @Override
                public void onAudioResponse(short[] pcm) {
                    if (!active.get()) return;

                    GeminiAudioEngine current = audioEngine;

                    if (current != null) {
                        current.enqueuePcm(pcm);
                        status("Laiba is speaking...");
                    }
                }

                @Override
                public void onInputTranscript(String text) {
                    if (active.get()) {
                        dispatch(l ->
                            l.onInputTranscript(text));
                    }
                }

                @Override
                public void onOutputTranscript(String text) {
                    if (active.get()) {
                        dispatch(l ->
                            l.onOutputTranscript(text));
                    }
                }

                @Override
                public void onTurnComplete() {
                    if (!active.get()) return;

                    GeminiAudioEngine current = audioEngine;

                    if (current != null) {
                        current.markStreamEnd();
                    }
                }

                @Override
                public void onInterrupted() {
                    if (!active.get()) return;

                    GeminiAudioEngine current = audioEngine;

                    if (current != null) {
                        current.interruptPlayback();
                    }

                    status("Listening...");
                }
            });

            client.connect(apiKey.trim());

            return true;

        } catch (Exception e) {
            Log.e(TAG, "Session start failed", e);
            failSession("Session initialization failed: " +
                e.getMessage());
            return false;
        }
    }

    private Context getApplicationContext() {
        return applicationContext;
    }

    public synchronized void initializeContext(Context context) {
        if (context != null) {
            applicationContext = context.getApplicationContext();
        }
    }

    public void setMuted(boolean value) {
        muted = value;

        GeminiAudioEngine current = audioEngine;

        if (current != null) {
            current.setMuted(value);
        }
    }

    public boolean isMuted() {
        return muted;
    }

    public boolean isRunning() {
        return active.get();
    }

    public synchronized void stop() {
        active.set(false);
        muted = false;
        releaseResources();
    }

    private void failSession(String message) {
        if (!active.compareAndSet(true, false)) {
            return;
        }

        Log.e(TAG, message);

        releaseResources();

        dispatch(l -> l.onError(message));
    }

    private synchronized void releaseResources() {

        GeminiAudioEngine engine = audioEngine;
        audioEngine = null;

        if (engine != null) {
            try {
                engine.stop();
            } catch (Exception e) {
                Log.w(TAG, "Audio cleanup failed", e);
            }
        }

        GeminiLiveWebSocketClient client = wsClient;
        wsClient = null;

        if (client != null) {
            try {
                client.setListener(null);
                client.close();
            } catch (Exception e) {
                Log.w(TAG, "WebSocket cleanup failed", e);
            }
        }
    }
}
