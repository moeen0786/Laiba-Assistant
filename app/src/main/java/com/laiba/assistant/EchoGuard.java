package com.laiba.assistant;

import java.util.ArrayDeque;

/**
 * Three selectable Echo Guard strategies.
 *
 * HARDWARE — uses the Android AcousticEchoCanceler (plus hardware noise
 *   suppression and AGC only when they are available).
 * SOFTWARE — performs playback-reference adaptive echo reduction with an NLMS
 *   adaptive filter, followed by software noise suppression and AGC.
 * ADVANCED — combines hardware AEC (when available) with the software
 *   reference canceller, noise suppression, AGC, VAD and double-talk
 *   detection. Adapts to device capabilities.
 *
 * Perfect echo cancellation cannot be guaranteed on every device; this class
 * implements the closest technically feasible pipeline and degrades safely.
 */
public final class EchoGuard {

    public enum Mode { HARDWARE, SOFTWARE, ADVANCED }

    private Mode mode = Mode.HARDWARE;

    private final AudioEffectsManager effects = new AudioEffectsManager();
    private final SoftNoiseSuppressor noise = new SoftNoiseSuppressor();
    private final SoftAutomaticGainControl agc = new SoftAutomaticGainControl();
    private final VoiceActivityDetector vad = new VoiceActivityDetector();

    // NLMS adaptive echo-cancellation state.
    private static final int FILTER_TAPS = 256;
    private final float[] w = new float[FILTER_TAPS];
    private final float[] refDelay = new float[FILTER_TAPS];
    private final ArrayDeque<Short> refBuffer = new ArrayDeque<>();
    // Resampler: the 24 kHz playback reference is decimated to 16 kHz so it
    // aligns sample-for-sample with the microphone capture rate before the
    // adaptive echo canceller runs. Step = 16000/24000 = 2/3.
    private static final float REF_DOWNSAMPLE_STEP = 16000f / 24000f;
    private long refInCount = 0;
    private float lastRefSample = 0f;
    private float nextOutPos = 0f;
    private static final float NLMS_MU = 0.005f;
    private static final float DOUBLE_TALK_MU_SCALE = 0.05f;

    public void setMode(Mode mode) {
        this.mode = mode != null ? mode : Mode.HARDWARE;
        applyHardware();
    }

    public Mode getMode() {
        return mode;
    }

    /** Attach hardware effects to the microphone audio session. */
    public void attachHardware(int audioSessionId) {
        effects.attach(audioSessionId);
        applyHardware();
    }

    private void applyHardware() {
        boolean hwAec = (mode == Mode.HARDWARE || mode == Mode.ADVANCED);
        boolean hwNs = (mode == Mode.ADVANCED);
        boolean hwAgc = (mode == Mode.ADVANCED);
        effects.setAecEnabled(hwAec);
        effects.setNsEnabled(hwNs);
        effects.setAgcEnabled(hwAgc);
    }

    /**
     * Feed the most recent playback samples as the echo reference. The 24 kHz
     * reference is decimated to 16 kHz (linear interpolation) so it stays in
     * sync with the microphone stream.
     */
    public void feedPlaybackReference(short[] pcm, int length) {
        if (mode == Mode.HARDWARE || pcm == null) return;
        for (int i = 0; i < length; i++) {
            long n = refInCount++;
            float cur = pcm[i];
            float prev = lastRefSample;
            // Emit every 16 kHz output sample whose position falls inside the
            // current 24 kHz input interval, interpolating linearly.
            while (nextOutPos <= n) {
                long i0 = (long) Math.floor(nextOutPos);
                long i1 = i0 + 1;
                float frac = (float) (nextOutPos - i0);
                float s0 = (i0 == n) ? cur : ((i0 == n - 1) ? prev : 0f);
                float s1 = (i1 == n) ? cur : ((i1 == n - 1) ? prev : 0f);
                float out = s0 + (s1 - s0) * frac;
                refBuffer.addLast((short) out);
                if (refBuffer.size() > 8192) {
                    refBuffer.removeFirst();
                }
                nextOutPos += REF_DOWNSAMPLE_STEP;
            }
            lastRefSample = cur;
        }
    }

    /**
     * Process a microphone frame. Returns a cleaned frame (may be the same
     * array or a new one).
     */
    public short[] processMicFrame(short[] in, int length) {
        short[] out = in;
        if (mode == Mode.SOFTWARE || mode == Mode.ADVANCED) {
            out = cancelEcho(out, length);
            out = noise.process(out, length);
            out = agc.process(out, length);
        }
        return out;
    }

    /** Voice activity detection on a processed frame. */
    public boolean isSpeech(short[] frame, int length) {
        return vad.process(frame, length);
    }

    /**
     * Playback-reference adaptive echo reduction (NLMS). Reduces the speaker's
     * output that is captured again by the microphone. Double-talk detection
     * slows adaptation while both parties are speaking to avoid divergence.
     */
    private short[] cancelEcho(short[] in, int length) {
        short[] out = new short[length];
        for (int i = 0; i < length; i++) {
            Short r = refBuffer.poll();
            float x = r != null ? r : 0f;

            // Shift the reference delay line.
            for (int t = FILTER_TAPS - 1; t > 0; t--) {
                refDelay[t] = refDelay[t - 1];
            }
            refDelay[0] = x;

            float y = 0f;
            float norm = 0f;
            for (int t = 0; t < FILTER_TAPS; t++) {
                y += w[t] * refDelay[t];
                norm += refDelay[t] * refDelay[t];
            }

            float err = in[i] - y;

            // Double-talk detection: if both near-end and reference are strong,
            // reduce adaptation to avoid the filter diverging on the voice.
            float micLevel = Math.abs(in[i]);
            float refLevel = Math.abs(x);
            float muScale = (micLevel > 6000f && refLevel > 6000f)
                    ? DOUBLE_TALK_MU_SCALE : 1f;
            float mu = NLMS_MU * muScale / (norm + 1e-3f);
            for (int t = 0; t < FILTER_TAPS; t++) {
                w[t] += mu * err * refDelay[t];
            }

            float s = in[i] - y;
            if (s > 32767f) s = 32767f;
            else if (s < -32768f) s = -32768f;
            out[i] = (short) s;
        }
        return out;
    }

    public void release() {
        effects.release();
        refBuffer.clear();
        refInCount = 0;
        nextOutPos = 0f;
        lastRefSample = 0f;
        vad.reset();
        noise.reset();
        agc.reset();
        for (int i = 0; i < w.length; i++) {
            w[i] = 0f;
            refDelay[i] = 0f;
        }
    }
}
