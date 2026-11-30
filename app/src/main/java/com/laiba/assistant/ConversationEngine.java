package com.laiba.assistant;

import android.content.Context;
import android.media.AudioManager;

import java.util.concurrent.atomic.AtomicBoolean;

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

    private volatile State state = State.IDLE;
    private volatile boolean muted;
    private volatile boolean speakerphone = true;
    private EchoGuard.Mode echoMode = EchoGuard.Mode.ADVANCED;
    private volatile boolean laibaSpeaking;

    private final AtomicBoolean reconnecting = new AtomicBoolean(false);
    private volatile Thread reconnectThread;
    private int reconnectAttempts;
    private volatile int callGeneration;

    private boolean audioStateSaved;
    private int previousAudioMode;
    private boolean previousSpeakerphone;

    private final AudioManager.OnAudioFocusChangeListener focusListener =
            focusChange -> {
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                    if (state != State.IDLE) {
                        stopCall();
                    }
                }
            };

    public ConversationEngine(Context context, String apiKey, UiListener ui) {
        this.context = context.getApplicationContext();
        this.apiKey = apiKey;
        this.ui = ui;
        this.audioManager = (AudioManager) this.context
                .getSystemService(Context.AUDIO_SERVICE);
    }

    public synchronized void startCall() {
        if (state != State.IDLE) return;

        callGeneration++;
        reconnectAttempts = 0;
        reconnecting.set(false);
        setState(State.CONNECTING);

        try {
            saveAndConfigureAudio();

            echoGuard = new EchoGuard();
            echoGuard.setMode(echoMode);

            mic = new AudioInputManager(this, echoGuard);
            speaker = new AudioOutputManager(audioManager);

            if (!mic.start()) {
                failCall("Microphone unavailable");
                return;
            }

            echoGuard.attachHardware(mic.getAudioSessionId());

            if (!speaker.start()) {
                failCall("Speaker unavailable");
                return;
            }

            speaker.setSpeakerphone(speakerphone);

            tts = new GeminiTtsEngine(apiKey);
            live = new GeminiLiveSession(
                    apiKey, GeminiModels.LIVE_MODEL, this);
            live.connect();

        } catch (Exception e) {
            failCall("Call startup failed: " + errorMessage(e));
        }
    }

    private void saveAndConfigureAudio() {
        if (audioStateSaved) return;

        previousAudioMode = audioManager.getMode();
        previousSpeakerphone = audioManager.isSpeakerphoneOn();
        audioStateSaved = true;

        audioManager.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_VOICE_CALL,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);

        audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        audioManager.setSpeakerphoneOn(speakerphone);
    }

    public synchronized void stopCall() {
        if (state == State.IDLE) return;

        setState(State.ENDING);
        callGeneration++;
        cleanupInternal();
        setState(State.IDLE);
    }

    private synchronized void failCall(String message) {
        if (state == State.IDLE || state == State.ENDING) return;

        if (ui != null) ui.onStatusMessage(message);

        setState(State.ENDING);
        callGeneration++;
        cleanupInternal();
        setState(State.IDLE);
    }

    private void cleanupInternal() {
        Thread worker = reconnectThread;
        reconnectThread = null;

        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
        }

        reconnecting.set(false);

        GeminiLiveSession oldLive = live;
        live = null;
        if (oldLive != null) {
            oldLive.close();
        }

        AudioInputManager oldMic = mic;
        mic = null;
        if (oldMic != null) {
            oldMic.stop();
        }

        AudioOutputManager oldSpeaker = speaker;
        speaker = null;
        if (oldSpeaker != null) {
            oldSpeaker.stop();
        }

        EchoGuard oldGuard = echoGuard;
        echoGuard = null;
        if (oldGuard != null) {
            oldGuard.release();
        }

        tts = null;
        laibaSpeaking = false;

        if (ui != null) ui.onSpeakingChanged(false);

        restoreAudioState();
    }

    private void restoreAudioState() {
        if (!audioStateSaved) return;

        audioStateSaved = false;

        try {
            audioManager.setSpeakerphoneOn(previousSpeakerphone);
            audioManager.setMode(previousAudioMode);
        } catch (Exception ignored) {
        }

        try {
            audioManager.abandonAudioFocus(focusListener);
        } catch (Exception ignored) {
        }
    }

    public void setMuted(boolean m) {
        muted = m;
        AudioInputManager current = mic;
        if (current != null) current.setMuted(m);
    }

    public boolean isMuted() {
        return muted;
    }

    public void setSpeakerphone(boolean on) {
        speakerphone = on;
        AudioOutputManager current = speaker;
        if (current != null) current.setSpeakerphone(on);
    }

    public boolean isSpeakerphone() {
        return speakerphone;
    }

    public void setEchoGuardMode(EchoGuard.Mode mode) {
        if (mode == null) return;

        echoMode = mode;

        EchoGuard current = echoGuard;
        AudioInputManager currentMic = mic;

        if (current != null) {
            current.setMode(mode);
            if (currentMic != null) {
                current.attachHardware(currentMic.getAudioSessionId());
            }
        }
    }

    public State getState() {
        return state;
    }

    private void setState(State newState) {
        state = newState;
        if (ui != null) ui.onStateChanged(newState);
    }

    @Override
    public void onMicFrame(short[] pcm, int length) {
        if (state != State.ACTIVE || pcm == null || length <= 0) return;

        GeminiLiveSession currentLive = live;
        AudioOutputManager currentSpeaker = speaker;

        if (laibaSpeaking && currentLive != null && currentLive.isOpen()) {
            laibaSpeaking = false;

            if (currentSpeaker != null) currentSpeaker.interrupt();
            currentLive.interrupt();

            if (ui != null) ui.onSpeakingChanged(false);
        }

        if (currentLive != null) {
            currentLive.sendAudioFrame(pcm);
        }
    }

    @Override
    public void onInputError(String message) {
        if (state == State.ACTIVE || state == State.CONNECTING) {
            failCall("Microphone error: " + message);
        }
    }

    @Override
    public void onLiveConnected() {
        if (state != State.CONNECTING && state != State.ACTIVE) return;

        reconnectAttempts = 0;
        reconnecting.set(false);

        setState(State.ACTIVE);

        if (ui != null) {
            ui.onStatusMessage("Connected — talk to Laiba");
        }
    }

    @Override
    public void onLiveAudio(short[] pcm) {
        if (state != State.ACTIVE || pcm == null) return;

        AudioOutputManager currentSpeaker = speaker;
        EchoGuard currentGuard = echoGuard;

        if (currentSpeaker == null) return;

        laibaSpeaking = true;
        if (ui != null) ui.onSpeakingChanged(true);

        if (currentGuard != null) {
            currentGuard.feedPlaybackReference(pcm, pcm.length);
        }

        currentSpeaker.play(pcm);
    }

    @Override
    public void onLiveInterrupted() {
        if (state != State.ACTIVE) return;

        laibaSpeaking = false;

        AudioOutputManager currentSpeaker = speaker;
        if (currentSpeaker != null) currentSpeaker.interrupt();

        if (ui != null) ui.onSpeakingChanged(false);
    }

    @Override
    public void onLiveTurnComplete() {
        laibaSpeaking = false;
        if (ui != null) ui.onSpeakingChanged(false);
    }

    @Override
    public void onLiveClosed(int code, String reason) {
        if (state == State.ACTIVE || state == State.CONNECTING) {
            reconnect();
        }
    }

    @Override
    public void onLiveError(String message) {
        if (state == State.ACTIVE || state == State.CONNECTING) {
            if (ui != null) {
                ui.onStatusMessage("Connection error: " + message);
            }
            reconnect();
        }
    }

    private void reconnect() {
        if (state != State.ACTIVE && state != State.CONNECTING) return;

        if (!reconnecting.compareAndSet(false, true)) return;

        if (reconnectAttempts >= 3) {
            reconnecting.set(false);
            failCall("Unable to reconnect. Call ended.");
            return;
        }

        reconnectAttempts++;

        Thread worker = new Thread(() -> {
            try {
                if (ui != null) {
                    ui.onStatusMessage(
                            "Disconnected — reconnecting ("
                                    + reconnectAttempts + "/3)…");
                }

                Thread.sleep(1500);

                synchronized (ConversationEngine.this) {
                    if (state != State.ACTIVE
                            && state != State.CONNECTING) {
                        reconnecting.set(false);
                        return;
                    }

                    GeminiLiveSession old = live;
                    live = null;

                    if (old != null) old.close();

                    GeminiLiveSession replacement =
                            new GeminiLiveSession(
                                    apiKey, GeminiModels.LIVE_MODEL,
                                    ConversationEngine.this);

                    live = replacement;
                    reconnecting.set(false);
                    replacement.connect();
                }

            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                reconnecting.set(false);
            } catch (Exception e) {
                reconnecting.set(false);
                if (state == State.ACTIVE || state == State.CONNECTING) {
                    reconnect();
                }
            }
        }, "Laiba-Reconnect");

        reconnectThread = worker;
        worker.start();
    }

    public void speakText(final String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (state != State.ACTIVE) return;

        final int generation = callGeneration;
        GeminiTtsEngine currentTts = tts;
        if (currentTts == null) return;

        currentTts.synthesize(text, new GeminiTtsEngine.Callback() {
            @Override
            public void onTtsResult(short[] pcm) {
                if (generation != callGeneration || state != State.ACTIVE) {
                    return;
                }

                AudioOutputManager currentSpeaker = speaker;
                EchoGuard currentGuard = echoGuard;

                if (currentSpeaker == null) return;

                laibaSpeaking = true;
                if (ui != null) ui.onSpeakingChanged(true);

                if (currentGuard != null) {
                    currentGuard.feedPlaybackReference(pcm, pcm.length);
                }

                currentSpeaker.play(pcm);
            }

            @Override
            public void onTtsError(String message) {
                if (generation == callGeneration && state == State.ACTIVE
                        && ui != null) {
                    ui.onStatusMessage("TTS: " + message);
                }
            }
        });
    }

    private static String errorMessage(Exception e) {
        return e.getMessage() != null
                ? e.getMessage()
                : e.getClass().getSimpleName();
    }
}
