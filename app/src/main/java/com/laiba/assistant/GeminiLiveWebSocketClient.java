package com.laiba.assistant;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * Gemini Live WebSocket transport.
 * Sends 16 kHz mono PCM and receives 24 kHz mono PCM.
 * Audio capture/playback is owned by GeminiAudioEngine.
 */
public final class GeminiLiveWebSocketClient implements Closeable {
    private static final String TAG = "LaibaGeminiLive";
    private static final String ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    private final OkHttpClient http;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicBoolean setupComplete = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);

    private volatile WebSocket socket;
    private volatile String model = "models/gemini-3.8-live";
    private volatile String apiKey;
    private volatile String systemPrompt = "";
    private volatile String voiceName = "Puck";
    private volatile boolean hasRetriedWithFallback = false;
    private static final String FALLBACK_MODEL =
        "models/gemini-3.8-live-extended-thinking";

    public interface Listener {
        void onConnected();
        void onSetupComplete();
        void onDisconnected(String reason);
        void onError(String message);
        void onAudioResponse(short[] pcm);
        void onInputTranscript(String text);
        void onOutputTranscript(String text);
        void onTurnComplete();
        void onInterrupted();
    }

    private volatile Listener listener;

    public GeminiLiveWebSocketClient() {
        http = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isConnected() {
        return connected.get();
    }

    public boolean isSetupComplete() {
        return setupComplete.get();
    }

    public synchronized void connect(String apiKey) {
        hasRetriedWithFallback = false;
        connect(apiKey, model);
    }

    public synchronized void connect(String apiKey, String modelName) {
        connect(apiKey, systemPrompt, modelName, voiceName);
    }

    public synchronized void connect(String apiKey, String prompt,
                                      String modelName, String voice) {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            notifyError("Gemini API key is missing.");
            return;
        }
        if (connected.get() || socket != null) {
            notifyError("Gemini session is already connecting or connected.");
            return;
        }

        closing.set(false);
        setupComplete.set(false);
        this.apiKey = apiKey.trim();
        this.systemPrompt = prompt == null ? "" : prompt;
        this.voiceName = voice == null || voice.trim().isEmpty()
            ? "Puck" : voice.trim();
        model = resolveModel(modelName);

        Request request = new Request.Builder()
            .url(ENDPOINT + "?key=" + apiKey.trim())
            .build();

        socket = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                connected.set(true);
                Listener l = listener;
                if (l != null) l.onConnected();
                sendSetup();
            }

            @Override public void onMessage(WebSocket webSocket, String text) {
                handleMessage(text);
            }

            @Override public void onMessage(WebSocket webSocket, ByteString bytes) {
                try {
                    handleMessage(bytes.utf8());
                } catch (Exception e) {
                    Log.e(TAG, "Error parsing binary WebSocket message", e);
                    notifyError("Could not parse binary Gemini response: " + e.getMessage());
                }
            }

            @Override public void onClosing(WebSocket webSocket, int code, String reason) {
                webSocket.close(code, reason);
            }

            @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                connected.set(false);
                setupComplete.set(false);
                socket = null;
                if (closing.get()) {
                    Listener l = listener;
                    if (l != null) l.onDisconnected("Session ended");
                    return;
                }
                if (code == 1000) {
                    Listener l = listener;
                    if (l != null) l.onDisconnected(
                        reason == null || reason.trim().isEmpty()
                            ? "Session completed" : reason);
                    return;
                }
                if (indicatesModelRejected(code, reason) && retryWithFallback()) return;
                notifyError(formatClosureError(code, reason));
            }

            @Override public void onFailure(WebSocket webSocket, Throwable error,
                                            Response response) {
                connected.set(false);
                setupComplete.set(false);
                socket = null;

                String body = null;
                try {
                    if (response != null && response.body() != null) {
                        body = response.body().string();
                    }
                } catch (Exception ignored) { }

                Integer code = response == null ? null : response.code();
                String detail;

                if (code != null) {
                    String message;
                    switch (code) {
                        case 400:
                            message = "Bad Request — Check API key & permissions";
                            break;
                        case 403:
                            message = "Forbidden — Gemini Live API may not be enabled for this key";
                            break;
                        case 404:
                            message = "Endpoint/Model not found (" + model + ")";
                            break;
                        case 429:
                            message = "Rate limit exceeded — Please wait and retry";
                            break;
                        default:
                            message = response.message();
                            break;
                    }
                    detail = "HTTP " + code + ": " + message;
                } else {
                    detail = "Network connection failed: " +
                        (error == null ? "Unknown error" : error.getMessage());
                }

                if (body != null && !body.trim().isEmpty()) {
                    detail += " (" + body + ")";
                }

                Log.e(TAG, "WebSocket failure: " + detail, error);

                if (code != null &&
                        indicatesModelRejected(code, body) &&
                        retryWithFallback()) {
                    return;
                }

                notifyError(detail);
            }
        });
    }

    private boolean indicatesModelRejected(int code, String reason) {
        if (reason == null || reason.trim().isEmpty()) return false;

        String value = reason.toLowerCase(java.util.Locale.US);

        boolean mentionsModel =
            value.contains("model") || value.contains("models/");

        boolean rejected =
            value.contains("not found") ||
            value.contains("not supported") ||
            value.contains("invalid") ||
            value.contains("not available") ||
            value.contains("unsupported") ||
            value.contains("does not exist") ||
            value.contains("unknown model");

        boolean relevantErrorCode =
            code == 400 || code == 404 || code == 1008;

        return mentionsModel && rejected && relevantErrorCode;
    }

    private synchronized boolean retryWithFallback() {
        if (closing.get() || hasRetriedWithFallback
                || FALLBACK_MODEL.equals(model)
                || apiKey == null || apiKey.isEmpty()) {
            return false;
        }

        hasRetriedWithFallback = true;
        connected.set(false);
        setupComplete.set(false);
        socket = null;

        android.util.Log.w(TAG,
            "Requested model rejected; retrying once with fallback model.");

        connect(apiKey, FALLBACK_MODEL);
        return true;
    }

    private static final String DEFAULT_MODEL =
        "models/gemini-3.8-live";

    private String resolveModel(String name) {
        if (name == null) return DEFAULT_MODEL;

        String value = name.trim();
        if (DEFAULT_MODEL.equals(value) ||
                FALLBACK_MODEL.equals(value)) {
            return value;
        }

        return DEFAULT_MODEL;
    }

    private String formatClosureError(int code, String reason) {
        String detail = reason == null ? "" : reason.trim();

        switch (code) {
            case 1000:
                return detail.isEmpty()
                    ? "Session completed"
                    : "Server closed normally: " + detail;

            case 1007:
                return "Invalid WebSocket payload (code 1007)" +
                    (detail.isEmpty() ? "" : ": " + detail);

            case 1008:
                return "WebSocket policy violation (code 1008)" +
                    (detail.isEmpty() ? "" : ": " + detail);

            case 1006:
                return "Connection interrupted unexpectedly (code 1006)" +
                    (detail.isEmpty() ? "" : ": " + detail);

            default:
                return "Connection closed (" + code + "): " +
                    (detail.isEmpty() ? "Unknown reason" : detail);
        }
    }

    private void sendSetup() {
        try {
            JSONObject setup = new JSONObject();
            JSONObject setupMessage = new JSONObject();

            setupMessage.put("model", model);

            JSONObject generation = new JSONObject();
            generation.put("responseModalities", new JSONArray().put("AUDIO"));

            JSONObject speech = new JSONObject();
            JSONObject voice = new JSONObject();
            voice.put("voiceName", voiceName);
            speech.put("voiceConfig", new JSONObject().put("prebuiltVoiceConfig", voice));
            generation.put("speechConfig", speech);

            setup.put("generationConfig", generation);
            setup.put("systemInstruction", new JSONObject().put(
                "parts", new JSONArray().put(new JSONObject().put(
                    "text", systemPrompt
                ))
            ));

            setup.put("inputAudioTranscription", new JSONObject());
            setup.put("outputAudioTranscription", new JSONObject());

            setupMessage.put("setup", setup);

            if (!sendJson(setupMessage)) {
                failSetup("Could not send Gemini setup message.");
            }
        } catch (Exception e) {
            String detail = e.getMessage();
            failSetup("Could not prepare Gemini setup" +
                (detail == null || detail.trim().isEmpty()
                    ? "." : ": " + detail));
        }
    }

    private void failSetup(String message) {
        setupComplete.set(false);
        connected.set(false);
        closing.set(true);

        WebSocket current = socket;
        socket = null;

        if (current != null) {
            current.close(1000, "Gemini setup failed");
        }

        notifyError(message);
    }

    public boolean sendAudioChunk(short[] samples) {
        if (samples == null || samples.length == 0 ||
            !connected.get() || !setupComplete.get()) return false;

        try {
            ByteBuffer bytes = ByteBuffer.allocate(samples.length * 2)
                .order(ByteOrder.LITTLE_ENDIAN);
            for (short sample : samples) bytes.putShort(sample);

            JSONObject blob = new JSONObject();
            blob.put("mimeType", "audio/pcm;rate=16000");
            blob.put("data", Base64.encodeToString(
                bytes.array(), Base64.NO_WRAP));

            JSONObject realtime = new JSONObject();
            realtime.put("mediaChunks", new JSONArray().put(blob));

            JSONObject message = new JSONObject();
            message.put("realtimeInput", realtime);
            return sendJson(message);
        } catch (Exception e) {
            notifyError("Audio send failed: " + e.getMessage());
            return false;
        }
    }


    public boolean sendText(String text) {
        if (text == null || text.trim().isEmpty() ||
                !connected.get() || !setupComplete.get()) return false;
        try {
            JSONObject part = new JSONObject();
            part.put("text", text);

            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", new JSONArray().put(part));

            JSONObject clientContent = new JSONObject();
            clientContent.put("turns", new JSONArray().put(content));
            clientContent.put("turnComplete", true);

            return sendJson(new JSONObject().put("clientContent", clientContent));
        } catch (Exception e) {
            notifyError("Text send failed: " + e.getMessage());
            return false;
        }
    }

    public boolean finishAudioInput() {
        try {
            JSONObject end = new JSONObject();
            end.put("audioStreamEnd", true);
            return sendJson(new JSONObject().put("realtimeInput", end));
        } catch (Exception e) {
            notifyError("Audio stream end failed: " + e.getMessage());
            return false;
        }
    }


    public boolean sendAudioStreamEnd() {
        if (!connected.get() || !setupComplete.get()) return false;
        try {
            JSONObject end = new JSONObject();
            end.put("audioStreamEnd", true);
            JSONObject message = new JSONObject();
            message.put("realtimeInput", end);
            return sendJson(message);
        } catch (Exception e) {
            notifyError("Audio stream end failed: " + e.getMessage());
            return false;
        }
    }

    public boolean sendActivityStart() {
        try {
            JSONObject activity = new JSONObject();
            activity.put("activityStart", new JSONObject());
            return sendJson(new JSONObject().put("realtimeInput", activity));
        } catch (Exception e) {
            notifyError("Activity start failed: " + e.getMessage());
            return false;
        }
    }

    public boolean sendActivityEnd() {
        try {
            JSONObject activity = new JSONObject();
            activity.put("activityEnd", new JSONObject());
            return sendJson(new JSONObject().put("realtimeInput", activity));
        } catch (Exception e) {
            notifyError("Activity end failed: " + e.getMessage());
            return false;
        }
    }

    public boolean sendTurnComplete() {
        try {
            JSONObject message = new JSONObject();
            message.put("clientContent", new JSONObject()
                .put("turnComplete", true));
            return sendJson(message);
        } catch (Exception e) {
            notifyError("Turn completion failed: " + e.getMessage());
            return false;
        }
    }

    public boolean sendInterrupt() {
        try {
            JSONObject message = new JSONObject();
            message.put("clientContent", new JSONObject()
                .put("turns", new JSONArray())
                .put("turnComplete", true));
            boolean sent = sendJson(message);
            Listener l = listener;
            if (l != null) l.onInterrupted();
            return sent;
        } catch (Exception e) {
            notifyError("Interrupt failed: " + e.getMessage());
            return false;
        }
    }

    private boolean sendJson(JSONObject message) {
        WebSocket current = socket;
        return current != null && connected.get() &&
            current.send(message.toString());
    }


    public boolean sendAudioBatch(short[] samples) {
        if (samples == null || samples.length == 0) return false;
        return sendAudioChunk(samples);
    }

    public boolean sendAudioSilence() {
        if (!connected.get() || !setupComplete.get()) return false;
        try {
            JSONObject blob = new JSONObject();
            blob.put("mimeType", "audio/pcm;rate=16000");
            blob.put("data", "");

            JSONObject realtime = new JSONObject();
            realtime.put("audio", blob);
            return sendJson(new JSONObject().put("realtimeInput", realtime));
        } catch (Exception e) {
            notifyError("Silence packet failed: " + e.getMessage());
            return false;
        }
    }

    public void clearListener() {
        listener = null;
    }

    private void handleMessage(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return;
        }

        try {
            JSONObject root = new JSONObject(raw);

            if (root.has("setupComplete")) {
                setupComplete.set(true);
                Listener l = listener;
                if (l != null) l.onSetupComplete();
                return;
            }

            if (root.has("sessionResumptionUpdate")) {
                Log.d(TAG, "Gemini session resumption handle updated");
                return;
            }

            if (root.has("error")) {
                notifyError(root.optJSONObject("error") == null
                    ? root.optString("error")
                    : root.optJSONObject("error").optString("message"));
                return;
            }

            JSONObject rootInput = root.optJSONObject("inputTranscription");
            if (rootInput != null) {
                String transcript = rootInput.optString("text", "");
                Listener l = listener;
                if (l != null && !transcript.isEmpty()) l.onInputTranscript(transcript);
            }

            JSONObject rootOutput = root.optJSONObject("outputTranscription");
            if (rootOutput != null) {
                String transcript = rootOutput.optString("text", "");
                Listener l = listener;
                if (l != null && !transcript.isEmpty()) l.onOutputTranscript(transcript);
            }

            JSONObject server = root.optJSONObject("serverContent");
            if (server == null) return;

            JSONObject input = server.optJSONObject("inputTranscription");
            if (input != null) {
                String text = input.optString("text", "");
                Listener l = listener;
                if (l != null && !text.isEmpty()) l.onInputTranscript(text);
            }

            JSONObject output = server.optJSONObject("outputTranscription");
            if (output != null) {
                String text = output.optString("text", "");
                Listener l = listener;
                if (l != null && !text.isEmpty()) l.onOutputTranscript(text);
            }

            JSONObject modelTurn = server.optJSONObject("modelTurn");
            if (modelTurn != null) {
                JSONArray parts = modelTurn.optJSONArray("parts");
                if (parts != null) {
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject part = parts.optJSONObject(i);
                        if (part == null) continue;
                        String modelText = part.optString("text", "");
                        if (!modelText.isEmpty()) {
                            Listener textListener = listener;
                            if (textListener != null) {
                                textListener.onOutputTranscript(modelText);
                            }
                        }

                        JSONObject inline = part.optJSONObject("inlineData");
                        if (inline == null) inline = part.optJSONObject("inline_data");
                        if (inline != null) {
                            String encoded = inline.optString("data", "");
                            if (!encoded.isEmpty()) {
                                byte[] pcmBytes = Base64.decode(encoded, Base64.DEFAULT);
                                short[] pcm = bytesToShorts(pcmBytes);
                                Listener l = listener;
                                if (l != null && pcm.length > 0) l.onAudioResponse(pcm);
                            }
                        }
                    }
                }
            }

            if (server.optBoolean("interrupted", false)) {
                Listener l = listener;
                if (l != null) l.onInterrupted();
            }

            if (server.optBoolean("turnComplete", false)) {
                Listener l = listener;
                if (l != null) l.onTurnComplete();
            }
        } catch (Exception e) {
            Log.e(TAG, "Invalid Gemini message", e);
            notifyError("Could not parse Gemini response: " + e.getMessage());
        }
    }

    private short[] bytesToShorts(byte[] bytes) {
        int count = bytes.length / 2;
        short[] samples = new short[count];
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < count; i++) samples[i] = buffer.getShort();
        return samples;
    }

    private void notifyError(String message) {
        Listener l = listener;
        if (l != null) l.onError(
            message == null || message.trim().isEmpty()
                ? "Unknown Gemini Live error." : message);
    }

    public synchronized void disconnect() {
        closing.set(true);
        setupComplete.set(false);
        connected.set(false);
        WebSocket current = socket;
        socket = null;
        if (current != null) current.close(1000, "Laiba call ended");
    }

    @Override public void close() {
        disconnect();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }
}
