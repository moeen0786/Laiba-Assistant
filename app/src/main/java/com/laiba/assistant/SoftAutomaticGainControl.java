package com.laiba.assistant;

/**
 * Software automatic gain control fallback. Drives the frame RMS toward a
 * target level with a smoothed, bounded gain and a soft limiter to avoid
 * clipping and excessive amplification.
 */
public final class SoftAutomaticGainControl {

    private static final float TARGET_RMS = 1800f;
    private static final float MAX_GAIN = 12f;
    private static final float SMOOTHING = 0.10f;

    private float gain = 1f;

    public short[] process(short[] in, int length) {
        float rms = rms(in, length);
        if (rms > 1f) {
            float desired = TARGET_RMS / rms;
            gain += (desired - gain) * SMOOTHING;
            gain = Math.min(gain, MAX_GAIN);
        }

        short[] out = new short[length];
        for (int i = 0; i < length; i++) {
            float s = in[i] * gain;
            if (s > 32767f) s = 32767f;
            else if (s < -32768f) s = -32768f;
            out[i] = (short) s;
        }
        return out;
    }

    public void reset() {
        gain = 1f;
    }

    private static float rms(short[] s, int n) {
        long sum = 0;
        for (int i = 0; i < n; i++) {
            sum += (long) s[i] * s[i];
        }
        return (float) Math.sqrt(sum / (double) Math.max(n, 1));
    }
}
