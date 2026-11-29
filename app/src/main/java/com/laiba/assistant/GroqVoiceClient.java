package com.laiba.assistant;

import android.util.Log;

import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class GroqVoiceClient implements AutoCloseable {

    private static final String TAG = "LaibaGroq";
    public static final String DEFAULT_LLM_MODEL =
        "llama-3.3-70b-versatile";
    public static final String DEFAULT_WHISPER_MODEL =
        "whisper-large-v3-turbo";

    private static final String BASE =
        "https://api.groq.com/openai/v1";

    private final OkHttpClient client = new OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build();

    public byte[] pcmToWav(short[] samples, int sampleRate) {
        int dataSize = samples.length * 2;
        ByteBuffer b = ByteBuffer.allocate(44 + dataSize)
            .order(ByteOrder.LITTLE_ENDIAN);

        b.put("RIFF".getBytes());
        b.putInt(36 + dataSize);
        b.put("WAVE".getBytes());
        b.put("fmt ".getBytes());
        b.putInt(16);
        b.putShort((short) 1);
        b.putShort((short) 1);
        b.putInt(sampleRate);
        b.putInt(sampleRate * 2);
        b.putShort((short) 2);
        b.putShort((short) 16);
        b.put("data".getBytes());
        b.putInt(dataSize);

        for (short sample : samples) b.putShort(sample);
        return b.array();
    }

    public String transcribeAudio(
            String apiKey, short[] samples, String model)
            throws IOException {

        requireKey(apiKey);
        if (samples == null || samples.length == 0) return "";

        RequestBody wav = RequestBody.create(
            MediaType.parse("audio/wav"),
            pcmToWav(samples, 16000)
        );

        RequestBody body = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", validModel(
                model, DEFAULT_WHISPER_MODEL))
            .addFormDataPart("temperature", "0")
            .addFormDataPart("response_format", "json")
            .addFormDataPart("file", "speech.wav", wav)
            .build();

        Request request = new Request.Builder()
            .url(BASE + "/audio/transcriptions")
            .header("Authorization", "Bearer " + apiKey.trim())
            .post(body)
            .build();

        try (Response response = client.newCall(request).execute()) {
            String result = response.body() == null
                ? "" : response.body().string();

            if (!response.isSuccessful()) {
                throw new IOException(
                    "Groq Whisper HTTP " + response.code() + ": "
                    + errorMessage(result));
            }

            try {
                return new JSONObject(result)
                    .optString("text", "").trim();
            } catch (org.json.JSONException e) {
                throw new IOException("Invalid Groq transcription JSON", e);
            }
        }
    }

    public String generateResponse(
            String apiKey,
            String systemPrompt,
            String userMessage,
            List<GeminiLiveViewModel.ConversationTurn> history,
            String model) throws IOException {

        requireKey(apiKey);

        try {
        JSONArray messages = new JSONArray();

        String prompt = systemPrompt == null ||
            systemPrompt.trim().isEmpty()
            ? "You are Laiba, a helpful voice assistant."
            : systemPrompt.trim();

        prompt += "\nKeep answers natural, friendly and concise. " +
            "Use spoken language without Markdown.";

        messages.put(new JSONObject()
            .put("role", "system").put("content", prompt));

        if (history != null) {
            int start = Math.max(0, history.size() - 7);
            for (int i = start; i < history.size(); i++) {
                GeminiLiveViewModel.ConversationTurn turn =
                    history.get(i);

                if (turn.getText().equals(userMessage) &&
                        turn.getRole() ==
                        GeminiLiveViewModel.TurnRole.USER &&
                        i == history.size() - 1) {
                    continue;
                }

                messages.put(new JSONObject()
                    .put("role",
                        turn.getRole() ==
                        GeminiLiveViewModel.TurnRole.USER
                            ? "user" : "assistant")
                    .put("content", turn.getText()));
            }
        }

        messages.put(new JSONObject()
            .put("role", "user").put("content", userMessage));

        JSONObject payload = new JSONObject()
            .put("model", validModel(model, DEFAULT_LLM_MODEL))
            .put("messages", messages)
            .put("temperature", 0.7)
            .put("max_tokens", 512);

        RequestBody body = RequestBody.create(
            MediaType.parse("application/json; charset=utf-8"),
            payload.toString()
        );

        Request request = new Request.Builder()
            .url(BASE + "/chat/completions")
            .header("Authorization", "Bearer " + apiKey.trim())
            .post(body)
            .build();

        try (Response response = client.newCall(request).execute()) {
            String result = response.body() == null
                ? "" : response.body().string();

            if (!response.isSuccessful()) {
                throw new IOException(
                    "Groq LLM HTTP " + response.code() + ": "
                    + errorMessage(result));
            }

            return new JSONObject(result)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .optString("content", "").trim();
        }
        } catch (org.json.JSONException e) {
            throw new IOException("Invalid Groq chat JSON", e);
        }
    }

    private static String validModel(String value, String fallback) {
        return value == null || value.trim().isEmpty()
            ? fallback : value.trim();
    }

    private static void requireKey(String key) throws IOException {
        if (key == null || key.trim().isEmpty()) {
            throw new IOException("Groq API key is missing.");
        }
    }

    private static String errorMessage(String body) {
        try {
            return new JSONObject(body)
                .getJSONObject("error").optString("message", body);
        } catch (Exception ignored) {
            return body;
        }
    }

    @Override
    public void close() {
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }
}
