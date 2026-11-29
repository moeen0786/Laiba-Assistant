package com.laiba.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Java orchestration layer for Gemini Live.
 *
 * Owns WebSocket lifecycle, audio capture, playback,
 * callbacks and session resource cleanup.
 */
public final class GeminiLiveViewModel {

    public enum SessionState {
        IDLE,
        CONNECTING,
        CONNECTED,
        LISTENING,
        THINKING,
        SPEAKING,
        ERROR
    }

    public enum AiProvider {
        GEMINI,
        GROQ
    }

    public enum TurnRole {
        USER,
        ASSISTANT
    }

    public static final class ConversationTurn {
        private final TurnRole role;
        private final String text;
        private final long timestampMs;

        public ConversationTurn(TurnRole role, String text) {
            if (role == null) {
                throw new IllegalArgumentException("Turn role is required");
            }
            if (text == null || text.trim().isEmpty()) {
                throw new IllegalArgumentException("Turn text is required");
            }

            this.role = role;
            this.text = text.trim();
            this.timestampMs = System.currentTimeMillis();
        }

        public TurnRole getRole() {
            return role;
        }

        public String getText() {
            return text;
        }

        public long getTimestampMs() {
            return timestampMs;
        }
    }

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
    private volatile String lastSessionApiKey = "";
    private volatile String lastErrorMessage = "";
    private final AtomicBoolean reconnecting = new AtomicBoolean(false);

    private volatile SharedPreferences preferences;
    private volatile String apiKey = "";
    private volatile String systemPrompt = "";
    private volatile String modelId = "models/gemini-3.8-live";
    private volatile String voiceName = "Puck";
    private volatile AiProvider provider = AiProvider.GEMINI;
    private volatile String groqApiKey = "";
    private volatile String groqLlmModel = "llama-3.3-70b-versatile";
    private volatile String groqWhisperModel = "whisper-large-v3-turbo";
    private static final String PREFS_NAME = "gemini_prefs";

    private final AtomicBoolean active =
        new AtomicBoolean(false);

    private volatile SessionState sessionState = SessionState.IDLE;
    private volatile boolean muted = false;

    private final Object conversationLock = new Object();
    private final ArrayList<ConversationTurn> conversationHistory =
        new ArrayList<>();

    private final Object transcriptLock = new Object();
    private final StringBuilder userTranscript = new StringBuilder();
    private final StringBuilder assistantTranscript = new StringBuilder();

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

    public SessionState getSessionState() {
        return sessionState;
    }

    public String getApiKey() { return apiKey; }
    public String getSystemPrompt() { return systemPrompt; }
    public String getModelId() { return modelId; }
    public String getVoiceName() { return voiceName; }
    public AiProvider getProvider() { return provider; }
    public String getGroqApiKey() { return groqApiKey; }
    public String getGroqLlmModel() { return groqLlmModel; }
    public String getGroqWhisperModel() { return groqWhisperModel; }

    private String cleanSecret(String value) {
        if (value == null) return "";
        return value.trim()
            .replace("\n", "")
            .replace("\r", "")
            .replace("\"", "");
    }

    private void saveStringPreference(String key, String value) {
        SharedPreferences prefs = preferences;
        if (prefs != null) {
            prefs.edit().putString(key, value == null ? "" : value).apply();
        }
    }

    private void loadPreferences() {
        SharedPreferences prefs = preferences;
        if (prefs == null) return;

        apiKey = prefs.getString("api_key", "");
        systemPrompt = prefs.getString("system_prompt", "");
        String savedModel = prefs.getString("model_id", modelId);
        modelId = (savedModel.contains("2.0") || savedModel.contains("flash-exp"))
            ? "models/gemini-3.8-live" : savedModel;
        voiceName = prefs.getString("voice_name", "Puck");
        try {
            provider = AiProvider.valueOf(
                prefs.getString("ai_provider", AiProvider.GEMINI.name()));
        } catch (Exception ignored) {
            provider = AiProvider.GEMINI;
        }
        groqApiKey = prefs.getString("groq_api_key", "");
        groqLlmModel = prefs.getString(
            "groq_llm_model", "llama-3.3-70b-versatile");
        groqWhisperModel = prefs.getString(
            "groq_whisper_model", "whisper-large-v3-turbo");
    }

    public void saveApiKey(String value) {
        apiKey = cleanSecret(value);
        saveStringPreference("api_key", apiKey);
    }

    public void saveGroqApiKey(String value) {
        groqApiKey = cleanSecret(value);
        saveStringPreference("groq_api_key", groqApiKey);
    }

    public void saveGroqLlmModel(String value) {
        if (value == null || value.trim().isEmpty()) return;
        groqLlmModel = value.trim();
        saveStringPreference("groq_llm_model", groqLlmModel);
    }

    public void saveGroqWhisperModel(String value) {
        if (value == null || value.trim().isEmpty()) return;
        groqWhisperModel = value.trim();
        saveStringPreference("groq_whisper_model", groqWhisperModel);
    }

    public void saveSystemPrompt(String value) {
        systemPrompt = value == null ? "" : value;
        saveStringPreference("system_prompt", systemPrompt);
    }

    public void saveModelId(String value) {
        if (value == null || value.trim().isEmpty()) return;
        modelId = value.trim();
        saveStringPreference("model_id", modelId);
    }

    public void saveVoiceName(String value) {
        if (value == null || value.trim().isEmpty()) return;
        voiceName = value.trim();
        saveStringPreference("voice_name", voiceName);
    }

    public void saveProvider(AiProvider value) {
        if (value == null) return;
        provider = value;
        saveStringPreference("ai_provider", value.name());
    }

    public void commitUserTurn(String text) {
        addConversationTurn(TurnRole.USER, text);
    }

    public void commitAssistantTurn(String text) {
        addConversationTurn(TurnRole.ASSISTANT, text);
    }

    private void addConversationTurn(TurnRole role, String text) {
        if (text == null || text.trim().isEmpty()) return;

        ConversationTurn turn;
        try {
            turn = new ConversationTurn(role, text);
        } catch (IllegalArgumentException e) {
            Log.w(TAG, "Ignored invalid conversation turn", e);
            return;
        }

        synchronized (conversationLock) {
            conversationHistory.add(turn);
        }

        Log.d(TAG, "Conversation turn committed: " + role
            + ", length=" + turn.getText().length());
    }

    public List<ConversationTurn> getConversationHistory() {
        synchronized (conversationLock) {
            return Collections.unmodifiableList(
                new ArrayList<>(conversationHistory));
        }
    }

    public int getConversationTurnCount() {
        synchronized (conversationLock) {
            return conversationHistory.size();
        }
    }

    public void clearConversationHistory() {
        synchronized (conversationLock) {
            conversationHistory.clear();
        }
    }

    public String getCurrentUserTranscript() {
        synchronized (transcriptLock) {
            return userTranscript.toString();
        }
    }

    public String getCurrentAssistantTranscript() {
        synchronized (transcriptLock) {
            return assistantTranscript.toString();
        }
    }

    private void updateUserTranscript(String text) {
        if (text == null || text.trim().isEmpty()) return;

        synchronized (transcriptLock) {
            userTranscript.setLength(0);
            userTranscript.append(text);
        }
    }

    private void appendAssistantTranscript(String text) {
        if (text == null || text.isEmpty()) return;

        synchronized (transcriptLock) {
            assistantTranscript.append(text);
        }
    }

    private void commitPendingUserTranscript() {
        String text;

        synchronized (transcriptLock) {
            text = userTranscript.toString().trim();
            userTranscript.setLength(0);
        }

        if (!text.isEmpty()) {
            commitUserTurn(text);
            Log.d(TAG, "User transcript committed, length=" + text.length());
        }
    }

    private void commitPendingAssistantTranscript() {
        String text;

        synchronized (transcriptLock) {
            text = assistantTranscript.toString().trim();
            assistantTranscript.setLength(0);
        }

        if (!text.isEmpty()) {
            commitAssistantTurn(text);
            Log.d(TAG, "Assistant transcript committed, length=" + text.length());
        }
    }

    private void commitPendingTranscripts() {
        commitPendingUserTranscript();
        commitPendingAssistantTranscript();
    }

    private synchronized void transitionTo(SessionState next) {
        if (next == null || sessionState == next) return;

        SessionState current = sessionState;
        boolean allowed;

        switch (current) {
            case IDLE:
                allowed = next == SessionState.CONNECTING
                    || next == SessionState.ERROR;
                break;

            case CONNECTING:
                allowed = next == SessionState.CONNECTED
                    || next == SessionState.LISTENING
                    || next == SessionState.IDLE
                    || next == SessionState.ERROR;
                break;

            case CONNECTED:
                allowed = next == SessionState.LISTENING
                    || next == SessionState.IDLE
                    || next == SessionState.ERROR;
                break;

            case LISTENING:
                allowed = next == SessionState.THINKING
                    || next == SessionState.SPEAKING
                    || next == SessionState.IDLE
                    || next == SessionState.ERROR;
                break;

            case THINKING:
                allowed = next == SessionState.LISTENING
                    || next == SessionState.SPEAKING
                    || next == SessionState.IDLE
                    || next == SessionState.ERROR;
                break;

            case SPEAKING:
                allowed = next == SessionState.LISTENING
                    || next == SessionState.THINKING
                    || next == SessionState.IDLE
                    || next == SessionState.ERROR;
                break;

            case ERROR:
                allowed = next == SessionState.IDLE
                    || next == SessionState.CONNECTING;
                break;

            default:
                allowed = false;
                break;
        }

        if (!allowed) {
            Log.w(TAG, "Rejected session transition: "
                + current + " -> " + next);
            return;
        }

        sessionState = next;
        Log.d(TAG, "Session state: " + current + " -> " + next);
    }

    public synchronized boolean start(String apiKey) {

        if (active.get()) {
            return false;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            lastErrorMessage = "Gemini API key is missing.";
            transitionTo(SessionState.ERROR);
            dispatch(l -> l.onError("Gemini API key is missing."));
            return false;
        }

        lastSessionApiKey = cleanSecret(apiKey);
        lastErrorMessage = "";
        active.set(true);
        muted = false;
        transitionTo(SessionState.CONNECTING);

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
                            transitionTo(SessionState.THINKING);
                            status("Laiba is thinking...");
                        }
                    }
                }

                @Override
                public void onUserSpeechStarted() {
                    if (active.get()) {
                        transitionTo(SessionState.LISTENING);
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
                        transitionTo(SessionState.LISTENING);
                        status("Listening...");
                    }
                }

                @Override
                public void onPlaybackFinished() {
                    if (active.get()) {
                        commitPendingAssistantTranscript();
                        transitionTo(SessionState.LISTENING);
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
                        transitionTo(SessionState.CONNECTED);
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

                    transitionTo(SessionState.LISTENING);
                    status("Listening...");
                }

                @Override
                public void onDisconnected(String reason) {
                    if (!active.compareAndSet(true, false)) {
                        return;
                    }

                    releaseResources();
                    commitPendingTranscripts();
                    transitionTo(SessionState.IDLE);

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
                        transitionTo(SessionState.SPEAKING);
                        status("Laiba is speaking...");
                    }
                }

                @Override
                public void onInputTranscript(String text) {
                    if (active.get()) {
                        updateUserTranscript(text);
                        dispatch(l ->
                            l.onInputTranscript(text));
                    }
                }

                @Override
                public void onOutputTranscript(String text) {
                    if (active.get()) {
                        appendAssistantTranscript(text);
                        dispatch(l ->
                            l.onOutputTranscript(text));
                    }
                }

                @Override
                public void onTurnComplete() {
                    if (!active.get()) return;

                    commitPendingUserTranscript();

                    GeminiAudioEngine current = audioEngine;

                    if (current != null) {
                        current.markStreamEnd();
                    } else {
                        commitPendingAssistantTranscript();
                    }
                }

                @Override
                public void onInterrupted() {
                    if (!active.get()) return;

                    GeminiAudioEngine current = audioEngine;

                    if (current != null) {
                        current.interruptPlayback();
                    }

                    commitPendingAssistantTranscript();
                    transitionTo(SessionState.LISTENING);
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
            preferences = applicationContext.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE);
            loadPreferences();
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

    public String getLastErrorMessage() {
        return lastErrorMessage;
    }

    public boolean isReconnecting() {
        return reconnecting.get();
    }

    public synchronized boolean reconnect() {
        if (active.get() || reconnecting.get()) {
            return false;
        }

        if (lastSessionApiKey == null || lastSessionApiKey.trim().isEmpty()) {
            lastErrorMessage = "Cannot reconnect: Gemini API key is unavailable.";
            dispatch(l -> l.onError(lastErrorMessage));
            return false;
        }

        reconnecting.set(true);
        status("Reconnecting to Gemini...");

        boolean started;
        try {
            started = start(lastSessionApiKey);
        } finally {
            reconnecting.set(false);
        }

        if (!started && lastErrorMessage.isEmpty()) {
            lastErrorMessage = "Gemini reconnection could not be started.";
        }
        return started;
    }

    public synchronized void stop() {
        active.set(false);
        muted = false;
        releaseResources();
        commitPendingTranscripts();
        transitionTo(SessionState.IDLE);
    }

    private void failSession(String message) {
        if (!active.compareAndSet(true, false)) {
            return;
        }

        lastErrorMessage = message == null ? "Unknown session error." : message;
        Log.e(TAG, message);

        releaseResources();
        commitPendingTranscripts();
        transitionTo(SessionState.ERROR);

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
