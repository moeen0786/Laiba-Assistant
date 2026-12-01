package com.laiba.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.util.Arrays;

public final class AudioInputManager {

    public interface Listener {
        void onStarted();
        void onAudioData(byte[] pcmData);
        void onError(String message);
    }

    private static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL =
        AudioFormat.CHANNEL_IN_MONO;
    private static final int ENCODING =
        AudioFormat.ENCODING_PCM_16BIT;

    private volatile boolean running;
    private volatile AudioRecord recorder;
    private Thread recordingThread;

    public synchronized boolean isRunning() {
        return running;
    }

    public synchronized void start(Listener listener) {
        if (running) return;

        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }

        running = true;

        recordingThread = new Thread(
            () -> captureAudio(listener),
            "Laiba-AudioInput"
        );

        recordingThread.start();
    }

    private void captureAudio(Listener listener) {
        AudioRecord localRecorder = null;

        try {
            int minimumBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                CHANNEL,
                ENCODING
            );

            if (minimumBuffer <= 0) {
                throw new IllegalStateException(
                    "Unsupported microphone audio configuration"
                );
            }

            int bufferSize = Math.max(
                minimumBuffer * 2,
                6400
            );

            localRecorder = new AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                bufferSize
            );

            if (localRecorder.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException(
                    "Microphone initialization failed"
                );
            }

            recorder = localRecorder;
            localRecorder.startRecording();

            if (localRecorder.getRecordingState()
                    != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException(
                    "Microphone could not start recording"
                );
            }

            listener.onStarted();

            // Approximately 100 ms of mono PCM16 audio per read.
            byte[] buffer = new byte[3200];

            while (running) {
                int count = localRecorder.read(
                    buffer,
                    0,
                    buffer.length,
                    AudioRecord.READ_BLOCKING
                );

                if (!running) break;

                if (count > 0) {
                    listener.onAudioData(
                        Arrays.copyOf(buffer, count)
                    );
                } else if (count < 0) {
                    throw new IllegalStateException(
                        "Microphone read failed: " + count
                    );
                }
            }

        } catch (SecurityException error) {
            running = false;
            listener.onError(
                "Microphone permission denied."
            );

        } catch (Exception error) {
            if (running) {
                listener.onError(
                    "Audio capture failed: " +
                    safeMessage(error)
                );
            }

        } finally {
            running = false;

            if (localRecorder != null) {
                try {
                    if (localRecorder.getRecordingState()
                            == AudioRecord.RECORDSTATE_RECORDING) {
                        localRecorder.stop();
                    }
                } catch (Exception ignored) {
                }

                try {
                    localRecorder.release();
                } catch (Exception ignored) {
                }
            }

            recorder = null;
        }
    }

    public synchronized void stop() {
        running = false;

        AudioRecord current = recorder;

        if (current != null) {
            try {
                if (current.getRecordingState()
                        == AudioRecord.RECORDSTATE_RECORDING) {
                    current.stop();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private static String safeMessage(Throwable error) {
        if (error == null || error.getMessage() == null) {
            return "Unknown error";
        }

        return error.getMessage();
    }
}
