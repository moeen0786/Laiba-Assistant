package com.laiba.assistant;

/**
 * Central constants for the two-way real-time voice pipeline.
 *
 * Gemini Live accepts input PCM at 16 kHz and returns output PCM at 24 kHz,
 * both 16-bit mono.
 */
public final class AudioConfig {
    private AudioConfig() {}

    public static final int INPUT_SAMPLE_RATE = 16000;
    public static final int OUTPUT_SAMPLE_RATE = 24000;
    public static final int CHANNELS = 1;
    public static final int ENCODING = android.media.AudioFormat.ENCODING_PCM_16BIT;

    public static final int FRAME_MS = 20;
    public static final int INPUT_FRAME_SAMPLES = INPUT_SAMPLE_RATE * FRAME_MS / 1000; // 320
    public static final int OUTPUT_FRAME_SAMPLES = OUTPUT_SAMPLE_RATE * FRAME_MS / 1000; // 480

    public static final int INPUT_BUFFER_MS = 120;
    public static final int OUTPUT_BUFFER_MS = 250;
}
