package com.laiba.assistant;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.util.concurrent.LinkedBlockingQueue;

public final class AudioOutputManager {

    private volatile AudioTrack track;
    private volatile Thread thread;
    private volatile boolean running;
    private volatile boolean playing;

    private final LinkedBlockingQueue<short[]> queue =
            new LinkedBlockingQueue<>(64);

    private final AudioManager audioManager;

    public AudioOutputManager(AudioManager audioManager) {
        this.audioManager = audioManager;
    }

    public synchronized boolean start() {
        if (running || track != null || thread != null) return false;

        int minBuffer = AudioTrack.getMinBufferSize(
                AudioConfig.OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioConfig.ENCODING);

        if (minBuffer <= 0) {
            minBuffer = AudioConfig.OUTPUT_SAMPLE_RATE * 2;
        }

        int bufferSize = Math.max(
                minBuffer,
                AudioConfig.OUTPUT_SAMPLE_RATE
                        * AudioConfig.OUTPUT_BUFFER_MS / 1000 * 2);

        AudioTrack created = null;

        try {
            created = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(AudioConfig.OUTPUT_SAMPLE_RATE)
                            .setEncoding(AudioConfig.ENCODING)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();

            if (created.getState() != AudioTrack.STATE_INITIALIZED) {
                created.release();
                return false;
            }

            track = created;
            running = true;

            final AudioTrack ownedTrack = created;
            thread = new Thread(
                    () -> playbackLoop(ownedTrack),
                    "Laiba-Speaker");

            thread.setDaemon(true);
            thread.start();
            return true;

        } catch (Exception e) {
            if (created != null) {
                try { created.release(); } catch (Exception ignored) {}
            }

            track = null;
            running = false;
            thread = null;
            return false;
        }
    }

    private void playbackLoop(AudioTrack ownedTrack) {
        try {
            ownedTrack.play();

            while (running && track == ownedTrack) {
                short[] frame = queue.take();

                if (!running || track != ownedTrack) break;

                playing = true;
                int offset = 0;

                while (running && track == ownedTrack
                        && offset < frame.length) {

                    int written = ownedTrack.write(
                            frame, offset, frame.length - offset);

                    if (written <= 0) break;
                    offset += written;
                }

                playing = false;
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // stop() owns the final AudioTrack release.
        } finally {
            playing = false;
        }
    }

    /** Queue one PCM 24 kHz mono audio chunk. */
    public void play(short[] pcm) {
        if (!running || pcm == null || pcm.length == 0) return;

        if (!queue.offer(pcm)) {
            queue.poll();
            queue.offer(pcm);
        }
    }

    /** Immediately discard queued playback during barge-in. */
    public void interrupt() {
        queue.clear();

        AudioTrack current = track;
        if (current != null && playing) {
            try {
                current.pause();
                current.flush();

                if (running) current.play();
            } catch (Exception ignored) {}
        }

        playing = false;
    }

    public void setSpeakerphone(boolean on) {
        if (audioManager == null) return;

        try {
            // Do not end communication mode when switching to earpiece.
            // ConversationEngine restores the previous mode after the call.
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audioManager.setSpeakerphoneOn(on);
        } catch (Exception ignored) {}
    }

    public boolean isPlaying() {
        return playing;
    }

    public synchronized void stop() {
        running = false;
        queue.clear();

        AudioTrack ownedTrack = track;
        Thread worker = thread;

        // Stop the track first so a blocked write can return.
        if (ownedTrack != null) {
            try {
                ownedTrack.pause();
                ownedTrack.flush();
                ownedTrack.stop();
            } catch (Exception ignored) {}
        }

        if (worker != null) {
            worker.interrupt();

            if (worker != Thread.currentThread()) {
                try {
                    worker.join(2500);

                    if (worker.isAlive()) {
                        worker.interrupt();
                        worker.join(500);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        if (ownedTrack != null) {
            try { ownedTrack.release(); } catch (Exception ignored) {}
        }

        if (track == ownedTrack) track = null;
        if (thread == worker) thread = null;

        playing = false;
    }
}
