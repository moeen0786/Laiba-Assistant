package com.laiba.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/**
 * Continuous microphone capture via AudioRecord (PCM 16 kHz / 16-bit / mono).
 * Each frame is passed through the Echo Guard pipeline and then gated by the
 * voice activity detector so only speech is transmitted. Supports mute.
 */
public final class AudioInputManager {

    public interface Listener {
        void onMicFrame(short[] pcm, int length);
        void onInputError(String message);
    }

    private final Listener listener;
    private final EchoGuard echoGuard;

    private AudioRecord record;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean muted;

    public AudioInputManager(Listener listener, EchoGuard echoGuard) {
        this.listener = listener;
        this.echoGuard = echoGuard;
    }

    public int getAudioSessionId() {
        return record != null ? record.getAudioSessionId() : 0;
    }

    public boolean start() {
        int minBuf = AudioRecord.getMinBufferSize(
                AudioConfig.INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioConfig.ENCODING);
        if (minBuf <= 0) {
            minBuf = AudioConfig.INPUT_SAMPLE_RATE * 2;
        }
        int bufSize = Math.max(minBuf,
                AudioConfig.INPUT_SAMPLE_RATE * AudioConfig.INPUT_BUFFER_MS / 1000 * 2);

        try {
            record = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    AudioConfig.INPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioConfig.ENCODING,
                    bufSize);
        } catch (Exception e) {
            if (listener != null) listener.onInputError("AudioRecord init failed");
            return false;
        }

        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            record.release();
            record = null;
            if (listener != null) listener.onInputError("Microphone unavailable");
            return false;
        }

        running = true;
        thread = new Thread(this::loop, "Laiba-Mic");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    private void loop() {
        short[] buf = new short[AudioConfig.INPUT_FRAME_SAMPLES];
        try {
            record.startRecording();
        } catch (Exception e) {
            if (listener != null) listener.onInputError("Recording start failed");
            return;
        }

        while (running) {
            int read = record.read(buf, 0, buf.length);
            if (read > 0 && !muted) {
                short[] processed = echoGuard.processMicFrame(buf, read);
                if (echoGuard.isSpeech(processed, read)) {
                    listener.onMicFrame(processed, read);
                }
            }
        }

        try {
            record.stop();
        } catch (Exception ignored) {
        }
    }

    public void setMuted(boolean m) {
        this.muted = m;
    }

    public boolean isMuted() {
        return muted;
    }

    public void stop() {
        running = false;
        if (thread != null) {
            try {
                thread.join(800);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
        if (record != null) {
            try {
                record.release();
            } catch (Exception ignored) {
            }
            record = null;
        }
    }
}
