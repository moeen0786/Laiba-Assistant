package com.laiba.assistant;

/**
 * Gemini model identifiers used by the app.
 *
 * The requested model ids "gemini-3.8-live" and "gemini-3.8-flash-tts" do not
 * exist in the Gemini Developer API. These constants hold the closest
 * officially supported models. They are centralized here so they can be
 * updated to newer preview models without touching the audio pipeline.
 */
public final class GeminiModels {
    private GeminiModels() {}

    /** Stable Gemini Live model (bidirectional audio). */
    public static final String LIVE_MODEL = "gemini-2.0-flash-live-001";

    /** Gemini Flash TTS model. */
    public static final String TTS_MODEL = "gemini-2.5-flash-tts";

    /** Requested voice. */
    public static final String TTS_VOICE = "Aoede";

    /** Requested language. */
    public static final String TTS_LANGUAGE = "ur-PK";
}
