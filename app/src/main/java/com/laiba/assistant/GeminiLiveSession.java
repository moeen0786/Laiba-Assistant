package com.laiba.assistant;

import android.util.Base64;

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public final class GeminiLiveSession {

    public interface Listener {
        void onConnected();
        void onError(String message);
        void onDisconnected();
    }

    private static final String MODEL = "models/gemini-3.8-live";

    private static final String ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    private final Listener listener;

    private OkHttpClient client;
    private volatile WebSocket socket;
    private volatile boolean ready;
    private volatile boolean disconnecting;

    public static boolean verifyApiKey(String apiKey)
            throws Exception {

        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("API key is missing");
        }

        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> error = new AtomicReference<>();
        AtomicReference<Boolean> success = new AtomicReference<>(false);

        OkHttpClient testClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();

        Request request = new Request.Builder()
            .url(ENDPOINT)
            .header("x-goog-api-key", apiKey.trim())
            .build();

        WebSocket testSocket = testClient.newWebSocket(
            request, new WebSocketListener() {

                @Override
                public void onOpen(WebSocket ws, Response response) {
                    try {
                        JSONObject config = new JSONObject();
                        config.put("responseModalities",
                            new org.json.JSONArray().put("AUDIO"));

                        JSONObject setup = new JSONObject();
                        setup.put("model", MODEL);
                        setup.put("generationConfig", config);

                        JSONObject message = new JSONObject();
                        message.put("setup", setup);

                        if (!ws.send(message.toString())) {
                            throw new Exception("Setup send failed");
                        }
                    } catch (Exception e) {
                        error.set(e.getMessage());
                        latch.countDown();
                        ws.cancel();
                    }
                }

                @Override
                public void onMessage(WebSocket ws, String message) {
                    try {
                        JSONObject response = new JSONObject(message);

                        if (response.has("setupComplete")) {
                            success.set(true);
                            latch.countDown();
                            return;
                        }

                        if (response.has("error")) {
                            JSONObject detail =
                                response.optJSONObject("error");
                            error.set(detail == null
                                ? "Gemini Live setup rejected"
                                : detail.optString("message",
                                    "Gemini Live setup rejected"));
                            latch.countDown();
                        }
                    } catch (Exception e) {
                        error.set("Invalid Gemini response");
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(
                        WebSocket ws, Throwable e, Response response) {
                    error.set(describeWebSocketFailure(e, response));
                    latch.countDown();
                }

                @Override
                public void onClosed(
                        WebSocket ws, int code, String reason) {
                    if (!success.get()) {
                        error.set("Connection closed before setup completed: "
                            + code + " " + reason);
                        latch.countDown();
                    }
                }
            });

        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new Exception(
                    "Gemini Live verification timed out (20 seconds)");
            }

            if (!success.get()) {
                throw new Exception(error.get() == null
                    ? "Gemini Live verification failed"
                    : error.get());
            }

            return true;

        } finally {
            testSocket.close(1000, "Verification completed");
            testClient.dispatcher().executorService().shutdown();
            testClient.connectionPool().evictAll();
        }
    }

    public GeminiLiveSession(Listener listener) {
        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }
        this.listener = listener;
    }

    public synchronized void connect(String apiKey) {
        if (socket != null || client != null) {
            listener.onError("A Gemini session already exists.");
            return;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            listener.onError("Gemini API key is missing.");
            return;
        }

        disconnecting = false;
        ready = false;

        try {
            client = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build();

            Request request = new Request.Builder()
                .url(ENDPOINT)
                .header("x-goog-api-key", apiKey.trim())
                .build();

            socket = client.newWebSocket(
                request,
                new WebSocketListener() {

                    @Override
                    public void onOpen(
                            WebSocket webSocket,
                            Response response) {
                        sendSetup(webSocket);
                    }

                    @Override
                    public void onMessage(
                            WebSocket webSocket,
                            String text) {
                        handleServerMessage(text);
                    }

                    @Override
                    public void onFailure(
                            WebSocket webSocket,
                            Throwable error,
                            Response response) {
                        ready = false;

                        if (!disconnecting) {
                            listener.onError(
                                "Gemini connection failed: " +
                                describeWebSocketFailure(error, response)
                            );
                        }

                        cleanup();
                    }

                    @Override
                    public void onClosed(
                            WebSocket webSocket,
                            int code,
                            String reason) {
                        ready = false;
                        cleanup();

                        if (!disconnecting) {
                            listener.onDisconnected();
                        }
                    }
                }
            );

        } catch (Exception error) {
            cleanup();
            listener.onError(
                "Unable to start Gemini connection: " +
                safeMessage(error)
            );
        }
    }

    private void sendSetup(WebSocket webSocket) {
        try {
            JSONObject generationConfig = new JSONObject();
            generationConfig.put(
                "responseModalities",
                new org.json.JSONArray().put("AUDIO")
            );

            JSONObject setup = new JSONObject();
            setup.put("model", MODEL);
            setup.put("generationConfig", generationConfig);

            JSONObject message = new JSONObject();
            message.put("setup", setup);

            if (!webSocket.send(message.toString())) {
                throw new IllegalStateException(
                    "Unable to send Gemini setup message"
                );
            }

        } catch (Exception error) {
            listener.onError(
                "Gemini setup failed: " + safeMessage(error)
            );
            disconnect();
        }
    }

    private void handleServerMessage(String message) {
        try {
            JSONObject response = new JSONObject(message);

            if (response.has("error")) {
                JSONObject error = response.optJSONObject("error");
                String detail = error == null
                    ? "Gemini returned an error."
                    : error.optString("message", "Gemini setup failed.");

                listener.onError(detail);
                disconnect();
                return;
            }

            if (response.has("setupComplete")) {
                ready = true;
                listener.onConnected();
            }

            // Audio, text, and transcription responses are
            // deliberately ignored. No playback or transcript.

        } catch (Exception error) {
            if (!disconnecting) {
                listener.onError(
                    "Invalid Gemini server message: " +
                    safeMessage(error)
                );
            }
        }
    }

    public boolean sendAudio(byte[] pcmData) {
        WebSocket current = socket;

        if (!ready || current == null ||
                pcmData == null || pcmData.length == 0) {
            return false;
        }

        try {
            JSONObject audio = new JSONObject();
            audio.put("mimeType", "audio/pcm;rate=16000");
            audio.put(
                "data",
                Base64.encodeToString(pcmData, Base64.NO_WRAP)
            );

            JSONObject realtimeInput = new JSONObject();
            realtimeInput.put("audio", audio);

            JSONObject message = new JSONObject();
            message.put("realtimeInput", realtimeInput);

            return current.send(message.toString());

        } catch (Exception error) {
            listener.onError(
                "Audio transmission failed: " +
                safeMessage(error)
            );
            return false;
        }
    }

    public synchronized void disconnect() {
        if (disconnecting) return;

        disconnecting = true;
        ready = false;

        WebSocket current = socket;

        if (current != null) {
            try {
                JSONObject input = new JSONObject();
                input.put("audioStreamEnd", true);

                JSONObject message = new JSONObject();
                message.put("realtimeInput", input);

                current.send(message.toString());
                current.close(1000, "Listening stopped");

            } catch (Exception ignored) {
                current.cancel();
            }
        } else {
            cleanup();
        }
    }

    private synchronized void cleanup() {
        ready = false;
        socket = null;

        if (client != null) {
            client.dispatcher().cancelAll();
            client.connectionPool().evictAll();
            client = null;
        }
    }

    private static String describeWebSocketFailure(
            Throwable error, Response response) {

        String message = safeMessage(error);

        if (response == null) {
            return message;
        }

        String body = "";
        try {
            if (response.body() != null) {
                body = response.body().string();
            }
        } catch (Exception ignored) {
        }

        String detail = "";
        try {
            JSONObject json = new JSONObject(body);
            JSONObject apiError = json.optJSONObject("error");
            if (apiError != null) {
                detail = apiError.optString("message", "");
            }
        } catch (Exception ignored) {
        }

        if (detail.trim().isEmpty()) {
            detail = body.trim();
        }

        if (detail.length() > 350) {
            detail = detail.substring(0, 350);
        }

        if (detail.isEmpty()) {
            detail = message;
        }

        return "HTTP " + response.code() + ": " + detail;
    }

    private static String safeMessage(Throwable error) {
        if (error == null || error.getMessage() == null) {
            return "Unknown error";
        }

        return error.getMessage();
    }

    public boolean isReady() {
        return ready;
    }
}
