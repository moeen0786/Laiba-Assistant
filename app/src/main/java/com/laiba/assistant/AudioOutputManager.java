package com.laiba.assistant;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.concurrent.LinkedBlockingQueue;

/**
 * Continuous audio playback via AudioTrack (PCM 24 kHz / 16-bit / mono).
 * Supports buffered playback, immediate interruption (barge-in) and
 * speakerphone/earpiece routing.
 */
public final class AudioOutputManager {

    private AudioTrack track;
    private Thread thread;
    private volatile boolean running;
    private volatile boolean playing;

    private final LinkedBlockingQueue<short[]> queue =
            new LinkedBlockingQueue<>(64);

    private final AudioManager audioManager;

    public AudioOutputManager(AudioManager audioManager) {
        this.audioManager = audioManager;
    }

    public boolean start() {
        int minBuf = AudioTrack.getMinBufferSize(
                AudioConfig.OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioConfig.ENCODING);
        if (minBuf <= 0) {
            minBuf = AudioConfig.OUTPUT_SAMPLE_RATE * 2;
        }
        int bufSize = Math.max(minBuf,
                AudioConfig.OUTPUT_SAMPLE_RATE * AudioConfig.OUTPUT_BUFFER_MS / 1000 * 2);

        try {
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(AudioConfig.OUTPUT_SAMPLE_RATE)
                            .setEncoding(AudioConfig.ENCODING)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
        } catch (Exception e) {
            return false;
        }

        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            track.release();
            track = null;
            return false;
        }

        running = true;
        thread = new Thread(this::loop, "Laiba-Speaker");
        thread.start();
        return true;
    }

    private void loop() {
        try {
            track.play();
        } catch (Exception ignored) {
        }

        while (running) {
            try {
                short[] frame = queue.take();
                playing = true;
                track.write(frame, 0, frame.length);
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                // Ignore transient write errors; keep the loop alive.
            }
        }

        try {
            track.stop();
        } catch (Exception ignored) {
        }
    }

    /** Enqueue one PCM chunk (24 kHz mono 16-bit) for playback. */
    public void play(short[] pcm) {
        if (!running || pcm == null || pcm.length == 0) return;
        queue.offer(pcm);
    }

    /** Barge-in: flush all pending playback immediately. */
    public void interrupt() {
        queue.clear();
        if (track != null && playing) {
            try {
                track.pause();
                track.flush();
                track.play();
            } catch (Exception ignored) {
            }
        }
        playing = false;
    }

    public void setSpeakerphone(boolean on) {
        if (audioManager == null) return;
        try {
            if (on) {
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.setSpeakerphoneOn(true);
            } else {
                audioManager.setSpeakerphoneOn(false);
                audioManager.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Exception ignored) {
        }
    }

    public boolean isPlaying() {
        return playing;
    }

    public void stop() {
        running = false;
        queue.clear();
        if (thread != null) {
            thread.interrupt();
            try {
                thread.join(800);
            } catch (InterruptedException ignored) {
            }
            thread = null;
        }
        if (track != null) {
            try {
                track.release();
            } catch (Exception ignored) {
            }
            track = null;
        }
        playing = false;
    }
}
