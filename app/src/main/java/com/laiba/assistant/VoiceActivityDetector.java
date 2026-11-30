package com.laiba.assistant;

/**
 * Lightweight energy-based voice activity detector with an adaptive noise
 * floor and a short hangover so speech isn't chopped into fragments.
 */
public final class VoiceActivityDetector {

    private float noiseFloor = 0.0f;
    private float speechThreshold = 0.0f;
    private boolean initialized = false;
    private int hangoverFrames = 0;

    private static final int HANGOVER = 6;
    private static final float NOISE_ADAPT = 0.05f;
    private static final float THRESHOLD_DB = 8.0f;

    /**
     * Feed one PCM frame (16-bit samples). Returns true when the frame is
     * considered speech.
     */
    public boolean process(short[] frame, int length) {
        float rms = rms(frame, length);

        if (!initialized) {
            noiseFloor = Math.max(rms, 1e-4f);
            speechThreshold = dbToAmp(ampToDb(noiseFloor) + THRESHOLD_DB);
            initialized = true;
            return false;
        }

        boolean speech = rms >= speechThreshold;

        if (speech) {
            hangoverFrames = HANGOVER;
        } else if (hangoverFrames > 0) {
            hangoverFrames--;
            speech = true;
        } else {
            // Slowly follow the noise floor so thresholds stay adaptive.
            noiseFloor += (rms - noiseFloor) * NOISE_ADAPT;
            noiseFloor = Math.max(noiseFloor, 1e-4f);
            speechThreshold = dbToAmp(ampToDb(noiseFloor) + THRESHOLD_DB);
        }

        return speech;
    }

    public void reset() {
        initialized = false;
        noiseFloor = 0f;
        speechThreshold = 0f;
        hangoverFrames = 0;
    }

    private static float rms(short[] s, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            sum += (long) s[i] * s[i];
        }
        return (float) Math.sqrt(sum / (double) Math.max(n, 1));
    }

    private static float ampToDb(float a) {
        return 20f * (float) Math.log10(Math.max(a, 1e-6f));
    }

    private static float dbToAmp(float db) {
        return (float) Math.pow(10.0, db / 20.0);
    }
}
