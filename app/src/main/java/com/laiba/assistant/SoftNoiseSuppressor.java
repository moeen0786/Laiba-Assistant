package com.laiba.assistant;

/**
 * Lightweight software noise reduction:
 *  1. A gentle high-pass filter removes DC offset and low-frequency rumble.
 *  2. An adaptive noise gate attenuates frames that sit near the estimated
 *     noise floor.
 * The processing is deliberately gentle to avoid distorting the voice.
 */
public final class SoftNoiseSuppressor {

    private float x1, x2, y1, y2;
    private float noiseEstimate = 0f;
    private boolean init = false;

    public short[] process(short[] in, int length) {
        short[] out = new short[length];

        // High-pass (~80 Hz @ 16 kHz), second-order biquad.
        for (int i = 0; i < length; i++) {
            float x = in[i];
            float y = 0.97f * (x - x1) + 0.97f * y1 - 0.94f * y2;
            x2 = x1;
            x1 = x;
            y2 = y1;
            y1 = y;
            out[i] = (short) clamp(y);
        }

        // Adaptive noise gate.
        float rms = rms(out, length);
        if (!init) {
            noiseEstimate = rms;
            init = true;
        } else {
            noiseEstimate += (rms - noiseEstimate) * 0.02f;
        }

        float gate = Math.max(noiseEstimate * 1.8f, 40f);
        if (rms < gate) {
            float gain = 0.5f + 0.5f * (rms / Math.max(gate, 1f));
            for (int i = 0; i < length; i++) {
                out[i] = (short) (out[i] * gain);
            }
        }

        return out;
    }

    public void reset() {
        x1 = x2 = y1 = y2 = 0f;
        noiseEstimate = 0f;
        init = false;
    }

    private static float rms(short[] s, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            sum += (long) s[i] * s[i];
        }
        return (float) Math.sqrt(sum / (double) Math.max(n, 1));
    }

    private static float clamp(float v) {
        if (v > 32767f) return 32767f;
        if (v < -32768f) return -32768f;
        return v;
    }
}
