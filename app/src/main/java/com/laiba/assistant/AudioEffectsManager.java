package com.laiba.assistant;

import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;

/**
 * Wraps the Android hardware audio effects: AcousticEchoCanceler,
 * NoiseSuppressor and AutomaticGainControl. Each effect is attached to the
 * microphone's audio session id and enabled only when the hardware reports it
 * is available. Unsupported devices are handled safely (no-op).
 */
public final class AudioEffectsManager {

    private AcousticEchoCanceler aec;
    private NoiseSuppressor ns;
    private AutomaticGainControl agc;

    public static boolean isAecAvailable() {
        return AcousticEchoCanceler.isAvailable();
    }

    public static boolean isNsAvailable() {
        return NoiseSuppressor.isAvailable();
    }

    public static boolean isAgcAvailable() {
        return AutomaticGainControl.isAvailable();
    }

    /** Attach all effects to the given audio session id (from AudioRecord). */
    public void attach(int audioSessionId) {
        release();
        if (audioSessionId <= 0) return;

        if (isAecAvailable()) {
            try {
                aec = AcousticEchoCanceler.create(audioSessionId);
                enable(aec);
            } catch (Exception ignored) {
            }
        }
        if (isNsAvailable()) {
            try {
                ns = NoiseSuppressor.create(audioSessionId);
                enable(ns);
            } catch (Exception ignored) {
            }
        }
        if (isAgcAvailable()) {
            try {
                agc = AutomaticGainControl.create(audioSessionId);
                enable(agc);
            } catch (Exception ignored) {
            }
        }
    }

    public void setAecEnabled(boolean on) {
        if (aec != null) {
            try { aec.setEnabled(on); } catch (Exception ignored) { }
        }
    }

    public void setNsEnabled(boolean on) {
        if (ns != null) {
            try { ns.setEnabled(on); } catch (Exception ignored) { }
        }
    }

    public void setAgcEnabled(boolean on) {
        if (agc != null) {
            try { agc.setEnabled(on); } catch (Exception ignored) { }
        }
    }

    private static void enable(android.media.audiofx.AudioEffect effect) {
        try {
            effect.setEnabled(true);
        } catch (Exception ignored) {
        }
    }

    public void release() {
        if (aec != null) {
            try { aec.release(); } catch (Exception ignored) { }
            aec = null;
        }
        if (ns != null) {
            try { ns.release(); } catch (Exception ignored) { }
            ns = null;
        }
        if (agc != null) {
            try { agc.release(); } catch (Exception ignored) { }
            agc = null;
        }
    }
}
