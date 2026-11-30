package com.laiba.assistant;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Gemini Flash TTS (System 2).
 *
 * Calls the Gemini text-to-speech REST endpoint using the requested Aoede
 * voice and Urdu (ur-PK) language. Returns 24 kHz mono 16-bit PCM.
 *
 * The requested model id "gemini-3.8-flash-tts" does not exist in the Gemini
 * Developer API; this engine uses the closest officially supported TTS model
 * (see {@link GeminiModels#TTS_MODEL}).
 */
public final class GeminiTtsEngine {

    public interface Callback {
        void onTtsResult(short[] pcm);
        void onTtsError(String message);
    }

    private static final String ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/"
                    + GeminiModels.TTS_MODEL + ":generateContent";

    private final String apiKey;
    private final String voice;
    private final String languageCode;

    public GeminiTtsEngine(String apiKey) {
        this(apiKey, GeminiModels.TTS_VOICE, GeminiModels.TTS_LANGUAGE);
    }

    public GeminiTtsEngine(String apiKey, String voice, String languageCode) {
        this.apiKey = apiKey;
        this.voice = voice;
        this.languageCode = languageCode;
    }

    public void synthesize(final String text, final Callback callback) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                JSONObject content = new JSONObject();
                content.put("parts", new JSONArray().put(
                        new JSONObject().put("text", text)));

                JSONObject generationConfig = new JSONObject();
                generationConfig.put("responseModalities",
                        new JSONArray().put("AUDIO"));

                JSONObject speechConfig = new JSONObject();
                speechConfig.put("voiceConfig", new JSONObject()
                        .put("prebuiltVoiceConfig", new JSONObject()
                                .put("voiceName", voice)));
                generationConfig.put("speechConfig", speechConfig);

                JSONObject responseAudioConfig = new JSONObject();
                responseAudioConfig.put("audioEncoding", "LINEAR16");
                responseAudioConfig.put("sampleRateHertz", 24000);
                responseAudioConfig.put("languageCode", languageCode);
                generationConfig.put("responseAudioConfig", responseAudioConfig);

                JSONObject body = new JSONObject();
                body.put("contents", new JSONArray().put(content));
                body.put("generationConfig", generationConfig);

                URL url = new URL(ENDPOINT);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("x-goog-api-key", apiKey);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(30000);
                conn.setDoOutput(true);

                OutputStream os = conn.getOutputStream();
                os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.close();

                int code = conn.getResponseCode();
                InputStream in = (code >= 200 && code < 300)
                        ? conn.getInputStream() : conn.getErrorStream();
                String resp = readAll(in);

                if (code < 200 || code >= 300) {
                    callback.onTtsError("TTS HTTP " + code + ": " + truncate(resp));
                    return;
                }

                JSONObject root = new JSONObject(resp);
                JSONArray candidates = root.optJSONArray("candidates");
                if (candidates == null || candidates.length() == 0) {
                    callback.onTtsError("TTS returned no candidates");
                    return;
                }

                JSONArray parts = candidates.getJSONObject(0)
                        .getJSONObject("content").optJSONArray("parts");
                if (parts == null || parts.length() == 0) {
                    callback.onTtsError("TTS returned no audio parts");
                    return;
                }

                JSONObject inlineData = parts.getJSONObject(0)
                        .optJSONObject("inlineData");
                String b64 = inlineData != null ? inlineData.optString("data") : null;
                if (b64 == null || b64.isEmpty()) {
                    callback.onTtsError("TTS returned no audio data");
                    return;
                }

                byte[] raw = Base64.decode(b64, Base64.NO_WRAP);
                callback.onTtsResult(toShorts(raw));
            } catch (Exception e) {
                callback.onTtsError(e.getMessage() != null
                        ? e.getMessage() : "TTS error");
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "Laiba-TTS").start();
    }

    private static short[] toShorts(byte[] raw) {
        short[] out = new short[raw.length / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (short) ((raw[i * 2] & 0xff) | (raw[i * 2 + 1] << 8));
        }
        return out;
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        StringBuilder sb = new StringBuilder();
        BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = r.readLine()) != null) {
            sb.append(line);
        }
        return sb.toString();
    }

    private static String truncate(String s) {
        return (s != null && s.length() > 300) ? s.substring(0, 300) : s;
    }
}
