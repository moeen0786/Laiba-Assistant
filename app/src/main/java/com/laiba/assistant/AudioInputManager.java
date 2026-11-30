package com.laiba.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

public final class AudioInputManager {

    public interface Listener {
        void onMicFrame(short[] pcm, int length);
        void onInputError(String message);
    }

    private final Listener listener;
    private final EchoGuard echoGuard;

    private volatile AudioRecord record;
    private volatile Thread thread;
    private volatile boolean running;
    private volatile boolean muted;

    public AudioInputManager(Listener listener, EchoGuard echoGuard) {
        this.listener = listener;
        this.echoGuard = echoGuard;
    }

    public int getAudioSessionId() {
        AudioRecord current = record;
        try {
            return current != null ? current.getAudioSessionId() : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    public synchronized boolean start() {
        if (running || record != null || thread != null) return false;

        int minBuffer = AudioRecord.getMinBufferSize(
                AudioConfig.INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioConfig.ENCODING);

        if (minBuffer <= 0) {
            notifyError("Unsupported microphone audio format");
            return false;
        }

        int bufferSize = Math.max(
                minBuffer,
                AudioConfig.INPUT_SAMPLE_RATE
                        * AudioConfig.INPUT_BUFFER_MS / 1000 * 2);

        AudioRecord created = null;

        try {
            created = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    AudioConfig.INPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioConfig.ENCODING,
                    bufferSize);

            if (created.getState() != AudioRecord.STATE_INITIALIZED) {
                created.release();
                notifyError("Microphone unavailable");
                return false;
            }

            // Start synchronously: report failure before claiming success.
            created.startRecording();

            if (created.getRecordingState()
                    != AudioRecord.RECORDSTATE_RECORDING) {
                try { created.stop(); } catch (Exception ignored) {}
                created.release();
                notifyError("Microphone failed to start");
                return false;
            }

            record = created;
            running = true;

            final AudioRecord ownedRecord = created;
            thread = new Thread(
                    () -> captureLoop(ownedRecord),
                    "Laiba-Mic");

            thread.setDaemon(true);
            thread.start();
            return true;

        } catch (Exception e) {
            if (created != null) {
                try { created.release(); } catch (Exception ignored) {}
            }

            record = null;
            running = false;
            thread = null;

            notifyError("Microphone start failed: " + errorMessage(e));
            return false;
        }
    }

    private void captureLoop(AudioRecord ownedRecord) {
        short[] buffer = new short[AudioConfig.INPUT_FRAME_SAMPLES];
        int readErrors = 0;

        try {
            while (running && record == ownedRecord) {
                int count = ownedRecord.read(buffer, 0, buffer.length);

                if (count > 0) {
                    readErrors = 0;

                    if (!muted && running && record == ownedRecord) {
                        short[] processed =
                                echoGuard.processMicFrame(buffer, count);

                        if (echoGuard.isSpeech(processed, count)
                                && running) {
                            listener.onMicFrame(processed, count);
                        }
                    }

                } else if (count == AudioRecord.ERROR_DEAD_OBJECT
                        || count == AudioRecord.ERROR_INVALID_OPERATION
                        || count == AudioRecord.ERROR_BAD_VALUE) {

                    if (running) {
                        notifyError("Microphone recording stopped");
                    }
                    break;

                } else if (++readErrors >= 10) {
                    if (running) {
                        notifyError("Microphone read repeatedly failed");
                    }
                    break;
                }
            }

        } catch (Exception e) {
            if (running) {
                notifyError("Microphone capture failed: " + errorMessage(e));
            }
        } finally {
            running = false;
        }
    }

    private void notifyError(String message) {
        if (listener != null) {
            try {
                listener.onInputError(message);
            } catch (Exception ignored) {}
        }
    }

    private static String errorMessage(Exception e) {
        return e.getMessage() != null
                ? e.getMessage()
                : e.getClass().getSimpleName();
    }

    public void setMuted(boolean value) {
        muted = value;
    }

    public boolean isMuted() {
        return muted;
    }

    public synchronized void stop() {
        running = false;

        AudioRecord ownedRecord = record;
        Thread worker = thread;

        // Stop first to unblock a thread waiting inside AudioRecord.read().
        if (ownedRecord != null) {
            try {
                if (ownedRecord.getRecordingState()
                        == AudioRecord.RECORDSTATE_RECORDING) {
                    ownedRecord.stop();
                }
            } catch (Exception ignored) {}
        }

        if (worker != null && worker != Thread.currentThread()) {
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

        if (ownedRecord != null) {
            try { ownedRecord.release(); } catch (Exception ignored) {}
        }

        if (record == ownedRecord) record = null;
        if (thread == worker) thread = null;
    }
}
