package com.laiba.assistant;

import android.content.Context;
import android.media.AudioManager;

/**
 * The two-way real-time conversation engine. Orchestrates all five systems:
 *   System 1 — Gemini Live speech-to-speech
 *   System 2 — Gemini Flash TTS (fallback)
 *   System 3 — Acoustic echo cancellation (hardware + software)
 *   System 4 — Noise suppression
 *   System 5 — Automatic gain control
 *
 * Provides full-duplex operation, continuous listening, voice-activity
 * gating, barge-in, mute, speakerphone routing and clean lifecycle handling.
 */
public final class ConversationEngine implements
        GeminiLiveSession.Listener,
        AudioInputManager.Listener {

    public enum State { IDLE, CONNECTING, ACTIVE, ENDING }

    public interface UiListener {
        void onStateChanged(State state);
        void onSpeakingChanged(boolean speaking);
        void onStatusMessage(String message);
    }

    private final Context context;
    private final String apiKey;
    private final UiListener ui;
    private final AudioManager audioManager;

    private EchoGuard echoGuard;
    private AudioInputManager mic;
    private AudioOutputManager speaker;
    private GeminiLiveSession live;
    private GeminiTtsEngine tts;

    private State state = State.IDLE;
    private boolean muted;
    private boolean speakerphone = true;
    private EchoGuard.Mode echoMode = EchoGuard.Mode.ADVANCED;
    private volatile boolean laibaSpeaking;
    private int reconnectAttempts = 0;

    public ConversationEngine(Context context, String apiKey, UiListener ui) {
        this.context = context.getApplicationContext();
        this.apiKey = apiKey;
        this.ui = ui;
        this.audioManager = (AudioManager) this.context
                .getSystemService(Context.AUDIO_SERVICE);
    }

    public synchronized void startCall() {
        if (state != State.IDLE) return;
        setState(State.CONNECTING);

        echoGuard = new EchoGuard();
        echoGuard.setMode(echoMode);

        mic = new AudioInputManager(this, echoGuard);
        speaker = new AudioOutputManager(audioManager);

        if (!mic.start()) {
            ui.onStatusMessage("Microphone unavailable");
            cleanupInternal();
            setState(State.IDLE);
            return;
        }
        echoGuard.attachHardware(mic.getAudioSessionId());

        if (!speaker.start()) {
            ui.onStatusMessage("Speaker unavailable");
            cleanupInternal();
            setState(State.IDLE);
            return;
        }
        speaker.setSpeakerphone(speakerphone);

        live = new GeminiLiveSession(apiKey, GeminiModels.LIVE_MODEL, this);
        tts = new GeminiTtsEngine(apiKey);
        live.connect();
        // State becomes ACTIVE in onLiveConnected().
    }

    public synchronized void stopCall() {
        if (state == State.IDLE) return;
        setState(State.ENDING);
        cleanupInternal();
        setState(State.IDLE);
    }

    private void cleanupInternal() {
        if (live != null) {
            live.close();
            live = null;
        }
        if (mic != null) {
            mic.stop();
            mic = null;
        }
        if (speaker != null) {
            speaker.stop();
            speaker = null;
        }
        if (echoGuard != null) {
            echoGuard.release();
            echoGuard = null;
        }
        laibaSpeaking = false;
        try {
            audioManager.setSpeakerphoneOn(false);
            audioManager.setMode(AudioManager.MODE_NORMAL);
        } catch (Exception ignored) {
        }
    }

    public void setMuted(boolean m) {
        muted = m;
        if (mic != null) mic.setMuted(m);
    }

    public boolean isMuted() {
        return muted;
    }

    public void setSpeakerphone(boolean on) {
        speakerphone = on;
        if (speaker != null) speaker.setSpeakerphone(on);
    }

    public boolean isSpeakerphone() {
        return speakerphone;
    }

    public void setEchoGuardMode(EchoGuard.Mode mode) {
        echoMode = mode;
        if (echoGuard != null) {
            echoGuard.setMode(mode);
            if (mic != null) echoGuard.attachHardware(mic.getAudioSessionId());
        }
    }

    public State getState() {
        return state;
    }

    private void setState(State s) {
        state = s;
        if (ui != null) ui.onStateChanged(s);
    }

    // --- AudioInputManager.Listener ---

    @Override
    public void onMicFrame(short[] pcm, int length) {
        // Barge-in: if Laiba is speaking and the user starts speaking,
        // interrupt playback and notify the Live session immediately.
        if (laibaSpeaking && live != null && live.isOpen()) {
            laibaSpeaking = false;
            speaker.interrupt();
            live.interrupt();
            if (ui != null) ui.onSpeakingChanged(false);
        }
        if (live != null) {
            live.sendAudioFrame(pcm);
        }
    }

    @Override
    public void onInputError(String message) {
        if (ui != null) ui.onStatusMessage(message);
    }

    // --- GeminiLiveSession.Listener ---

    @Override
    public void onLiveConnected() {
        reconnectAttempts = 0;
        setState(State.ACTIVE);
        if (ui != null) ui.onStatusMessage("Connected — talk to Laiba");
    }

    @Override
    public void onLiveAudio(short[] pcm) {
        laibaSpeaking = true;
        if (ui != null) ui.onSpeakingChanged(true);
        if (speaker != null) {
            if (echoGuard != null) echoGuard.feedPlaybackReference(pcm, pcm.length);
            speaker.play(pcm);
        }
    }

    @Override
    public void onLiveInterrupted() {
        laibaSpeaking = false;
        if (speaker != null) speaker.interrupt();
        if (ui != null) ui.onSpeakingChanged(false);
    }

    @Override
    public void onLiveTurnComplete() {
        laibaSpeaking = false;
        if (ui != null) ui.onSpeakingChanged(false);
    }

    @Override
    public void onLiveClosed(int code, String reason) {
        if (state == State.ACTIVE) {
            if (ui != null) ui.onStatusMessage("Disconnected — reconnecting…");
            reconnect();
        }
    }

    @Override
    public void onLiveError(String message) {
        if (ui != null) ui.onStatusMessage("Connection error: " + message);
        if (state == State.CONNECTING) {
            setState(State.IDLE);
        } else if (state == State.ACTIVE) {
            reconnect();
        }
    }

    /** Bounded auto-reconnect after an unexpected disconnect. */
    private void reconnect() {
        if (reconnectAttempts >= 3) {
            reconnectAttempts = 0;
            setState(State.IDLE);
            return;
        }
        reconnectAttempts++;
        new Thread(() -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
            }
            if (state != State.ACTIVE) return;
            GeminiLiveSession old = live;
            if (old != null) old.close();
            live = new GeminiLiveSession(apiKey, GeminiModels.LIVE_MODEL, this);
            live.connect();
        }, "Laiba-Reconnect").start();
    }

    /**
     * Optional TTS fallback for speaking a text string. Used only when Live
     * audio is not available; Live responses are played directly and are not
     * routed through TTS.
     */
    public void speakText(final String text) {
        if (tts == null) return;
        tts.synthesize(text, new GeminiTtsEngine.Callback() {
            @Override
            public void onTtsResult(short[] pcm) {
                if (speaker != null) {
                    laibaSpeaking = true;
                    if (ui != null) ui.onSpeakingChanged(true);
                    if (echoGuard != null) echoGuard.feedPlaybackReference(pcm, pcm.length);
                    speaker.play(pcm);
                }
            }

            @Override
            public void onTtsError(String message) {
                if (ui != null) ui.onStatusMessage("TTS: " + message);
            }
        });
    }
}
