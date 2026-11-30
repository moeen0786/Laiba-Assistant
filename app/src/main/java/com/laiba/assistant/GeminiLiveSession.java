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
 * Gemini Live Speech-to-Speech session (System 1).
 *
 * Uses the official Gemini Live WebSocket endpoint
 * (BidiGenerateContent). The client streams 16 kHz PCM audio up and receives
 * 24 kHz PCM audio down, with full-duplex support, server-side interruption
 * events and client-initiated interruption.
 *
 * The requested model id "gemini-3.8-live" does not exist in the Gemini
 * Developer API; this session uses the closest officially supported stable
 * model (see {@link GeminiModels#LIVE_MODEL}).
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

    private WebSocket socket;
    private volatile boolean open;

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

    public void connect() {
        Request request = new Request.Builder()
                .url(WS_BASE + apiKey)
                .header("x-goog-api-key", apiKey)
                .build();

        socket = client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket ws, Response response) {
                open = true;
                sendSetup();
                listener.onLiveConnected();
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                handleMessage(text);
            }

            @Override
            public void onMessage(WebSocket ws, ByteString bytes) {
                // Gemini sends text frames; binary frames are ignored.
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(code, reason);
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                open = false;
                listener.onLiveClosed(code, reason);
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                open = false;
                listener.onLiveError(t.getMessage() != null
                        ? t.getMessage() : "WebSocket failure");
            }
        });
    }

    private void sendSetup() {
        try {
            JSONObject generationConfig = new JSONObject();
            generationConfig.put("responseModalities",
                    new JSONArray().put("AUDIO"));

            JSONObject speechConfig = new JSONObject();
            JSONObject voiceConfig = new JSONObject();
            voiceConfig.put("prebuiltVoiceConfig",
                    new JSONObject().put("voiceName", GeminiModels.TTS_VOICE));
            speechConfig.put("voiceConfig", voiceConfig);
            generationConfig.put("speechConfig", speechConfig);
            generationConfig.put("temperature", 0.7);

            JSONObject setup = new JSONObject();
            setup.put("model", "models/" + model);
            setup.put("generationConfig", generationConfig);

            JSONObject msg = new JSONObject();
            msg.put("setup", setup);
            send(msg.toString());
        } catch (Exception e) {
            listener.onLiveError("Setup failed: " + e.getMessage());
        }
    }

    /** Send a microphone frame as base64 PCM. */
    public void sendAudioFrame(short[] pcm) {
        if (!open || pcm == null || pcm.length == 0) return;
        byte[] raw = new byte[pcm.length * 2];
        for (int i = 0; i < pcm.length; i++) {
            raw[i * 2] = (byte) (pcm[i] & 0xff);
            raw[i * 2 + 1] = (byte) ((pcm[i] >> 8) & 0xff);
        }
        sendAudioFrame(Base64.encodeToString(raw, Base64.NO_WRAP));
    }

    private void sendAudioFrame(String pcmBase64) {
        if (!open) return;
        try {
            JSONObject chunk = new JSONObject();
            chunk.put("mimeType", "audio/pcm");
            chunk.put("data", pcmBase64);

            JSONObject realtimeInput = new JSONObject();
            realtimeInput.put("mediaChunks", new JSONArray().put(chunk));

            JSONObject msg = new JSONObject();
            msg.put("realtimeInput", realtimeInput);
            send(msg.toString());
        } catch (Exception e) {
            Log.w("GeminiLive", "sendAudioFrame failed", e);
        }
    }

    /** Ask the server to interrupt its current response (barge-in). */
    public void interrupt() {
        if (!open) return;
        try {
            JSONObject msg = new JSONObject();
            msg.put("clientInterruption", new JSONObject());
            send(msg.toString());
        } catch (Exception ignored) {
        }
    }

    private void handleMessage(String text) {
        try {
            JSONObject root = new JSONObject(text);
            if (!root.has("serverContent")) return;
            JSONObject sc = root.getJSONObject("serverContent");

            if (sc.has("interrupted")) {
                listener.onLiveInterrupted();
            }
            if (sc.has("turnComplete")) {
                listener.onLiveTurnComplete();
            }
            if (sc.has("modelTurn")) {
                JSONObject turn = sc.getJSONObject("modelTurn");
                JSONArray parts = turn.optJSONArray("parts");
                if (parts != null) {
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject part = parts.getJSONObject(i);
                        if (part.has("inlineData")) {
                            JSONObject data = part.getJSONObject("inlineData");
                            String b64 = data.optString("data");
                            if (b64 != null && !b64.isEmpty()) {
                                byte[] raw = Base64.decode(b64, Base64.NO_WRAP);
                                listener.onLiveAudio(toShorts(raw));
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.w("GeminiLive", "Bad message", e);
        }
    }

    private static short[] toShorts(byte[] raw) {
        short[] out = new short[raw.length / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (short) ((raw[i * 2] & 0xff) | (raw[i * 2 + 1] << 8));
        }
        return out;
    }

    private void send(String payload) {
        if (socket != null && open) {
            socket.send(payload);
        }
    }

    public boolean isOpen() {
        return open;
    }

    public void close() {
        open = false;
        if (socket != null) {
            try {
                socket.close(1000, "client closing");
            } catch (Exception ignored) {
            }
            socket = null;
        }
        try {
            client.dispatcher().executorService().shutdown();
        } catch (Exception ignored) {
        }
    }
}
