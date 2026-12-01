package com.laiba.assistant;

import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import android.os.Handler;
import android.os.Looper;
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
    private final Handler setupHandler = new Handler(Looper.getMainLooper());
    private volatile Runnable setupTimeoutTask;

    public static boolean verifyApiKey(String apiKey)
            throws Exception {

        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("API key is missing");
        }

        OkHttpClient testClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();

        Request request = new Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models")
            .header("x-goog-api-key", apiKey.trim())
            .get()
            .build();

        try (Response response =
                testClient.newCall(request).execute()) {

            String body = response.body() == null
                ? "" : response.body().string();

            if (!response.isSuccessful()) {
                String detail = body;

                try {
                    JSONObject json = new JSONObject(body);
                    JSONObject apiError = json.optJSONObject("error");
                    if (apiError != null) {
                        detail = apiError.optString(
                            "message", body);
                    }
                } catch (Exception ignored) {
                }

                if (detail.length() > 250) {
                    detail = detail.substring(0, 250);
                }

                throw new Exception(
                    "Google API verification failed (HTTP "
                    + response.code() + "): " + detail);
            }

            return true;

        } finally {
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

            String authenticatedEndpoint = ENDPOINT + "?key=" +
                java.net.URLEncoder.encode(apiKey.trim(), "UTF-8");

            Request request = new Request.Builder()
                .url(authenticatedEndpoint)
                .build();

            socket = client.newWebSocket(
                request,
                new WebSocketListener() {

                    @Override
                    public void onOpen(
                            WebSocket webSocket,
                            Response response) {

                        Log.i("LAIBA_LIVE", "WS_OPEN http=" + response.code());

                        Runnable timeoutTask = () -> {
                            if (!ready && !disconnecting &&
                                    socket == webSocket) {
                                disconnecting = true;
                                ready = false;
                                webSocket.cancel();
                                cleanup();
                                listener.onError(
                                    "Gemini Live setup timed out after 15 seconds."
                                );
                            }
                        };

                        setupTimeoutTask = timeoutTask;
                        setupHandler.postDelayed(timeoutTask, 15000);

                        sendSetup(webSocket);
                    }

                    @Override
                    public void onMessage(
                            WebSocket webSocket,
                            String text) {
                        Log.i("LAIBA_LIVE", "SERVER_TEXT_RECEIVED chars=" + text.length());
                        handleServerMessage(text);
                    }

                    @Override
                    public void onMessage(
                            WebSocket webSocket,
                            okio.ByteString bytes) {
                        Log.i("LAIBA_LIVE", "SERVER_BINARY_RECEIVED bytes=" + bytes.size());
                    }

                    @Override
                    public void onFailure(
                            WebSocket webSocket,
                            Throwable error,
                            Response response) {
                        Log.e("LAIBA_LIVE", "WS_FAILURE http=" +
                            (response == null ? "none" : response.code()) +
                            " error=" + safeMessage(error));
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
                        Log.w("LAIBA_LIVE", "WS_CLOSED code=" + code + " reason=" + reason);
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
            JSONObject setup = new JSONObject();
            setup.put("model", MODEL);
            JSONObject generationConfig = new JSONObject();
            generationConfig.put(
                "responseModalities",
                new org.json.JSONArray().put("AUDIO")
            );
            setup.put("generationConfig", generationConfig);

            JSONObject message = new JSONObject();
            message.put("setup", setup);

            boolean queued = webSocket.send(message.toString());
            Log.i("LAIBA_LIVE", "SETUP_SEND_QUEUED=" + queued);
            if (!queued) {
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
            java.util.Iterator<String> keys = response.keys();
            StringBuilder keyList = new StringBuilder();
            while (keys.hasNext()) {
                if (keyList.length() > 0) keyList.append(",");
                keyList.append(keys.next());
            }
            Log.i("LAIBA_LIVE", "SERVER_JSON_KEYS=" + keyList);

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

                Runnable timeoutTask = setupTimeoutTask;
                if (timeoutTask != null) {
                    setupHandler.removeCallbacks(timeoutTask);
                    setupTimeoutTask = null;
                }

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

        Runnable timeoutTask = setupTimeoutTask;
        if (timeoutTask != null) {
            setupHandler.removeCallbacks(timeoutTask);
            setupTimeoutTask = null;
        }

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
