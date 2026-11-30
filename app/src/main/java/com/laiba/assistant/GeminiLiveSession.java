package com.laiba.assistant;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * One independently-owned Gemini Live WebSocket session.
 * Stale and intentionally closed socket callbacks are ignored.
 */
public final class GeminiLiveSession {

    public interface Listener {
        void onLiveConnected();
        void onLiveAudio(short[] pcm);
        void onLiveInterrupted();
        void onLiveTurnComplete();
        void onLiveClosed(int code, String reason);
        void onLiveError(String message);
    }

    private static final String WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=";

    private final String apiKey;
    private final String model;
    private final Listener listener;
    private final OkHttpClient client;

    private volatile WebSocket socket;
    private volatile boolean open;
    private volatile boolean closed;

    public GeminiLiveSession(String apiKey, String model, Listener listener) {
        this.apiKey = apiKey;
        this.model = model;
        this.listener = listener;

        this.client = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build();
    }

    public synchronized void connect() {
        if (closed || socket != null) return;

        Request request = new Request.Builder()
                .url(WS_BASE + apiKey)
                .header("x-goog-api-key", apiKey)
                .build();

        WebSocket created = client.newWebSocket(request, new WebSocketListener() {

            private boolean isCurrent(WebSocket ws) {
                return !closed && socket == ws;
            }

            @Override
            public void onOpen(WebSocket ws, Response response) {
                if (!isCurrent(ws)) {
                    ws.cancel();
                    return;
                }

                open = true;
                sendSetup();

                if (isCurrent(ws)) {
                    listener.onLiveConnected();
                }
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                if (isCurrent(ws)) {
                    handleMessage(text);
                }
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                // Gemini Live JSON messages are handled as text frames.
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                if (isCurrent(ws)) {
                    ws.close(code, reason);
                }
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                if (!isCurrent(ws)) return;

                open = false;
                closed = true;
                listener.onLiveClosed(code, reason);
                shutdownClient();
            }

            @Override
            public void onFailure(
                    WebSocket ws, Throwable error, Response response) {

                if (!isCurrent(ws)) return;

                open = false;
                closed = true;

                String message = error.getMessage() != null
                        ? error.getMessage()
                        : "WebSocket failure";

                listener.onLiveError(message);
                shutdownClient();
            }
        });

        socket = created;
    }

    private void sendSetup() {
        try {
            JSONObject generationConfig = new JSONObject();
            generationConfig.put(
                    "responseModalities",
                    new JSONArray().put("AUDIO"));

            JSONObject voiceConfig = new JSONObject();
            voiceConfig.put(
                    "prebuiltVoiceConfig",
                    new JSONObject().put(
                            "voiceName", GeminiModels.TTS_VOICE));

            JSONObject speechConfig = new JSONObject();
            speechConfig.put("voiceConfig", voiceConfig);

            generationConfig.put("speechConfig", speechConfig);
            generationConfig.put("temperature", 0.7);

            JSONObject setup = new JSONObject();
            setup.put("model", "models/" + model);
            setup.put("generationConfig", generationConfig);

            JSONObject message = new JSONObject();
            message.put("setup", setup);

            send(message.toString());

        } catch (Exception e) {
            notifyError("Setup failed: " + errorMessage(e));
        }
    }

    public void sendAudioFrame(short[] pcm) {
        if (!open || closed || pcm == null || pcm.length == 0) return;

        byte[] raw = new byte[pcm.length * 2];

        for (int i = 0; i < pcm.length; i++) {
            raw[i * 2] = (byte) (pcm[i] & 0xff);
            raw[i * 2 + 1] = (byte) ((pcm[i] >> 8) & 0xff);
        }

        sendAudioFrame(Base64.encodeToString(raw, Base64.NO_WRAP));
    }

    private void sendAudioFrame(String pcmBase64) {
        if (!open || closed) return;

        try {
            JSONObject chunk = new JSONObject();
            chunk.put("mimeType", "audio/pcm");
            chunk.put("data", pcmBase64);

            JSONObject realtimeInput = new JSONObject();
            realtimeInput.put("mediaChunks", new JSONArray().put(chunk));

            JSONObject message = new JSONObject();
            message.put("realtimeInput", realtimeInput);

            send(message.toString());

        } catch (Exception e) {
            Log.w("GeminiLive", "sendAudioFrame failed", e);
        }
    }

    public void interrupt() {
        if (!open || closed) return;

        try {
            JSONObject message = new JSONObject();
            message.put("clientInterruption", new JSONObject());
            send(message.toString());
        } catch (Exception ignored) {}
    }

    private void handleMessage(String text) {
        if (closed) return;

        try {
            JSONObject root = new JSONObject(text);
            if (!root.has("serverContent")) return;

            JSONObject serverContent = root.getJSONObject("serverContent");

            if (serverContent.optBoolean("interrupted", false)) {
                listener.onLiveInterrupted();
            }

            if (serverContent.optBoolean("turnComplete", false)) {
                listener.onLiveTurnComplete();
            }

            JSONObject modelTurn = serverContent.optJSONObject("modelTurn");
            JSONArray parts = modelTurn != null
                    ? modelTurn.optJSONArray("parts")
                    : null;

            if (parts == null) return;

            for (int i = 0; i < parts.length() && !closed; i++) {
                JSONObject part = parts.optJSONObject(i);
                JSONObject inlineData = part != null
                        ? part.optJSONObject("inlineData")
                        : null;

                String encoded = inlineData != null
                        ? inlineData.optString("data", "")
                        : "";

                if (!encoded.isEmpty() && !closed) {
                    byte[] raw = Base64.decode(encoded, Base64.NO_WRAP);
                    listener.onLiveAudio(toShorts(raw));
                }
            }

        } catch (Exception e) {
            Log.w("GeminiLive", "Bad message", e);
        }
    }

    private static short[] toShorts(byte[] raw) {
        short[] output = new short[raw.length / 2];

        for (int i = 0; i < output.length; i++) {
            output[i] = (short) (
                    (raw[i * 2] & 0xff)
                    | (raw[i * 2 + 1] << 8));
        }

        return output;
    }

    private void send(String payload) {
        WebSocket current = socket;

        if (!closed && open && current != null) {
            current.send(payload);
        }
    }

    private void notifyError(String message) {
        if (!closed) {
            listener.onLiveError(message);
        }
    }

    private static String errorMessage(Exception e) {
        return e.getMessage() != null
                ? e.getMessage()
                : e.getClass().getSimpleName();
    }

    public boolean isOpen() {
        return open && !closed;
    }

    private void shutdownClient() {
        try {
            client.dispatcher().executorService().shutdown();
        } catch (Exception ignored) {}

        try {
            client.connectionPool().evictAll();
        } catch (Exception ignored) {}
    }

    public synchronized void close() {
        if (closed) return;

        // Mark closed before touching the socket so callbacks are ignored.
        closed = true;
        open = false;

        WebSocket current = socket;
        socket = null;

        if (current != null) {
            try {
                current.cancel();
            } catch (Exception ignored) {}
        }

        shutdownClient();
    }
}
