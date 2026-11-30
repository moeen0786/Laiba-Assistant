package com.laiba.assistant;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Process;
import android.util.Log;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class GeminiAudioEngine {
    private static final String TAG = "LaibaAudioEngine";

    public static final int CAPTURE_SAMPLE_RATE = 16000;
    public static final int CAPTURE_CHUNK_MS = 10;
    public static final int CAPTURE_CHUNK_SAMPLES = 160;
    public static final int PLAYBACK_SAMPLE_RATE = 24000;
    private static final int PCM = AudioFormat.ENCODING_PCM_16BIT;
    private static final int INPUT_CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int OUTPUT_CHANNEL = AudioFormat.CHANNEL_OUT_MONO;

    private static final int BATCH_SAMPLES = 640;
    public static final int SPECTRUM_BANDS = 64;

    private static final int PREROLL_FRAMES = 10;
    private static final float SPEECH_THRESHOLD = 0.025f;
    private static final int MIN_SPEECH_FRAMES = 15;
    private static final int SILENCE_FRAMES = 75;
    private static final float BARGE_THRESHOLD = 0.15f;
    private static final int BARGE_FRAMES = 5;
    private static final long BARGE_WARMUP_MS = 400;
    private static final long ECHO_COOLDOWN_MS = 400;

    public interface Listener {
        void onPcmCaptured(short[] samples);
        void onSpeechFinished();
        void onBargeInDetected();
        void onUserSpeechStarted();
        void onPlaybackFinished();
        void onAudioLevel(float level);
        default void onPlaybackLevel(float level) { }
        void onSpectrumData(float[] bands, float rms);

        void onError(String message);
    }

    private final Context context;
    private final Listener listener;
    private final AtomicBoolean capturing = new AtomicBoolean(false);
    private final AtomicBoolean muted = new AtomicBoolean(false);
    private final AtomicBoolean playbackActive = new AtomicBoolean(false);
    private final AtomicBoolean streamEnded = new AtomicBoolean(false);
    private final LinkedBlockingQueue<short[]> playbackQueue =
        new LinkedBlockingQueue<>(1024);

    private volatile AudioRecord recorder;
    private volatile AudioTrack player;
    private volatile Thread captureThread;
    private volatile Thread playbackThread;
    private volatile AcousticEchoCanceler aec;
    private volatile NoiseSuppressor ns;
    private volatile AutomaticGainControl agc;

    private AudioManager audioManager;
    private int previousMode = AudioManager.MODE_NORMAL;
    private boolean previousSpeaker;
    private boolean audioModeChanged;
    private volatile long playbackStartTime;
    private volatile long playbackEndTime;

    public GeminiAudioEngine(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    @SuppressLint("MissingPermission")
    public synchronized boolean start() {
        if (capturing.get()) return true;

        try {
            int minIn = AudioRecord.getMinBufferSize(
                CAPTURE_SAMPLE_RATE, INPUT_CHANNEL, PCM);
            int minOut = AudioTrack.getMinBufferSize(
                PLAYBACK_SAMPLE_RATE, OUTPUT_CHANNEL, PCM);

            if (minIn <= 0 || minOut <= 0) {
                fail("Required PCM audio format is unavailable.");
                return false;
            }

            audioManager = (AudioManager)
                context.getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                previousMode = audioManager.getMode();
                previousSpeaker = audioManager.isSpeakerphoneOn();

                // Mark the audio route as changed before applying it,
                // so releaseAudio() can restore it if setup partially fails.
                audioModeChanged = true;
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.setSpeakerphoneOn(true);
            }

            int inputBuffer = Math.max(minIn * 2, 4096);
            AudioRecord input = null;
            try {
                input = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    CAPTURE_SAMPLE_RATE, INPUT_CHANNEL, PCM, inputBuffer);
            } catch (Exception e) {
                Log.w(TAG, "VOICE_COMMUNICATION source unavailable", e);
            }

            if (input == null ||
                    input.getState() != AudioRecord.STATE_INITIALIZED) {
                if (input != null) input.release();
                input = new AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    CAPTURE_SAMPLE_RATE, INPUT_CHANNEL, PCM, inputBuffer);
            }

            if (input.getState() != AudioRecord.STATE_INITIALIZED) {
                input.release();
                fail("Microphone initialization failed.");
                releaseAudio();
                return false;
            }
            recorder = input;

            AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();

            AudioFormat format = new AudioFormat.Builder()
                .setEncoding(PCM)
                .setSampleRate(PLAYBACK_SAMPLE_RATE)
                .setChannelMask(OUTPUT_CHANNEL)
                .build();

            AudioTrack.Builder trackBuilder = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(Math.max(minOut * 2, 9600))
                .setTransferMode(AudioTrack.MODE_STREAM);

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                trackBuilder.setPerformanceMode(
                    AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }

            player = trackBuilder.build();
            if (player.getState() != AudioTrack.STATE_INITIALIZED) {
                fail("Speaker initialization failed.");
                releaseAudio();
                return false;
            }

            enableEffects(input.getAudioSessionId());

            input.startRecording();
            player.play();

            capturing.set(true);
            playbackActive.set(true);
            muted.set(false);
            playbackQueue.clear();
            streamEnded.set(false);
            playbackStartTime = 0;
            playbackEndTime = 0;


            captureThread = new Thread(this::captureLoop, "Laiba-Mic");
            playbackThread = new Thread(this::playbackLoop, "Laiba-Speaker");
            captureThread.start();
            playbackThread.start();
            return true;

        } catch (SecurityException e) {
            fail("Microphone permission is required.");
            releaseAudio();
            return false;
        } catch (Exception e) {
            fail("Audio initialization failed: " + e.getMessage());
            releaseAudio();
            return false;
        }
    }

    private void enableEffects(int sessionId) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId);
                if (aec != null) aec.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "AEC unavailable", e);
        }
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId);
                if (ns != null) ns.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "Noise suppression unavailable", e);
        }
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId);
                if (agc != null) agc.setEnabled(true);
            }
        } catch (Exception e) {
            Log.w(TAG, "AGC unavailable", e);
        }
    }

    private void captureLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        short[] chunk = new short[CAPTURE_CHUNK_SAMPLES];
        short[] batch = new short[BATCH_SAMPLES];
        int batchPosition = 0;

        int prerollCapacity = PREROLL_FRAMES * CAPTURE_CHUNK_SAMPLES;
        short[] preroll = new short[prerollCapacity];
        int prerollHead = 0;

        int voiceFrames = 0;
        int silenceFrames = 0;
        int bargeFrames = 0;
        boolean userSpeaking = false;
        float noiseFloor = 0.006f;
        int frameCount = 0;

        while (capturing.get()) {
            try {
                AudioRecord input = recorder;
                if (input == null) break;

                int read = input.read(chunk, 0, chunk.length);
                if (read <= 0) continue;

                float rms = calculateRms(chunk, read);
                if (listener != null) listener.onAudioLevel(rms);
                if (listener != null) {
                    listener.onSpectrumData(
                        computeEnergyBands(chunk, read), rms);
                }

                frameCount++;

                if (muted.get()) {
                    voiceFrames = 0;
                    silenceFrames = 0;
                    userSpeaking = false;
                    batchPosition = 0;
                    continue;
                }

                long now = System.currentTimeMillis();

                // Local barge-in while Gemini audio is playing.
                if (isPlayingBack() &&
                        now - playbackStartTime > BARGE_WARMUP_MS &&
                        rms > BARGE_THRESHOLD) {
                    bargeFrames++;
                    if (bargeFrames >= BARGE_FRAMES) {
                        interruptPlayback();
                        bargeFrames = 0;
                        if (listener != null) listener.onBargeInDetected();
                    }
                } else {
                    bargeFrames = 0;
                }

                boolean echoCooldown = now - playbackEndTime < ECHO_COOLDOWN_MS;

                if (!userSpeaking && !isPlayingBack() &&
                        rms < SPEECH_THRESHOLD) {
                    noiseFloor = noiseFloor * 0.99f + rms * 0.01f;
                }

                float threshold = Math.max(
                    SPEECH_THRESHOLD, noiseFloor * 2.5f);

                // Circular pre-roll stores the most recent 100ms.
                if (!userSpeaking) {
                    for (int i = 0; i < read; i++) {
                        preroll[(prerollHead + i) % prerollCapacity] = chunk[i];
                    }
                    prerollHead = (prerollHead + read) % prerollCapacity;
                }

                boolean speechStartedThisFrame = false;
                if (!isPlayingBack() && !echoCooldown) {
                    if (rms > threshold) {
                        voiceFrames++;
                        silenceFrames = 0;

                        if (voiceFrames >= MIN_SPEECH_FRAMES &&
                                !userSpeaking) {
                            userSpeaking = true;
                            speechStartedThisFrame = true;
                            batchPosition = 0;

                            if (listener != null) {
                                listener.onUserSpeechStarted();
                            }

                            short[] initial = new short[prerollCapacity];
                            for (int i = 0; i < prerollCapacity; i++) {
                                initial[i] =
                                    preroll[(prerollHead + i) % prerollCapacity];
                            }
                            emitAudio(initial);
                        }
                    } else if (userSpeaking) {
                        silenceFrames++;
                        if (silenceFrames >= SILENCE_FRAMES) {
                            userSpeaking = false;
                            voiceFrames = 0;
                            silenceFrames = 0;

                            if (batchPosition > 0) {
                                short[] remaining =
                                    new short[batchPosition];
                                System.arraycopy(batch, 0, remaining,
                                    0, batchPosition);
                                batchPosition = 0;
                                emitAudio(remaining);
                            }
                            if (listener != null) {
                                listener.onSpeechFinished();
                            }
                        }
                    } else {
                        // Match reference VAD: decay false triggers by 2 frames.
                        if (voiceFrames > 0) {
                            voiceFrames = Math.max(0, voiceFrames - 2);
                        }
                    }
                }

                if (userSpeaking && !isPlayingBack() &&
                        !speechStartedThisFrame) {
                    int copied = Math.min(read,
                        batch.length - batchPosition);
                    System.arraycopy(chunk, 0, batch,
                        batchPosition, copied);
                    batchPosition += copied;

                    if (batchPosition == batch.length) {
                        emitAudio(batch.clone());
                        batchPosition = 0;
                    }
                }

                if (frameCount % 50 == 0) {
                    Log.d(TAG, "Mic RMS=" + rms +
                        ", speaking=" + userSpeaking +
                        ", noiseFloor=" + noiseFloor);
                }

            } catch (Exception e) {
                if (capturing.get()) fail("Microphone capture failed: " +
                    e.getMessage());
                break;
            }
        }
    }

    private void emitAudio(short[] samples) {
        if (listener != null && samples.length > 0) {
            listener.onPcmCaptured(samples);
        }
    }


    private float[] computeEnergyBands(short[] pcm, int length) {
        float[] bands = new float[SPECTRUM_BANDS];
        if (length <= 0) return bands;

        int samplesPerBand = Math.max(1, length / SPECTRUM_BANDS);

        for (int b = 0; b < SPECTRUM_BANDS; b++) {
            int start = Math.min(b * samplesPerBand, length - 1);
            int end = Math.min((b + 1) * samplesPerBand, length);

            double sumSquare = 0;
            int zeroCrossings = 0;

            for (int i = start; i < end; i++) {
                double sample = pcm[i] / 32768.0;
                sumSquare += sample * sample;

                if (i > start &&
                    ((pcm[i] >= 0 && pcm[i - 1] < 0) ||
                     (pcm[i] < 0 && pcm[i - 1] >= 0))) {
                    zeroCrossings++;
                }
            }

            int count = Math.max(1, end - start);
            float rms = (float) Math.sqrt(sumSquare / count);
            float frequencyWeight =
                1.0f + ((float) zeroCrossings / count) * 2.0f;

            bands[b] = Math.max(0f,
                Math.min(1f, rms * frequencyWeight * 4.0f));
        }
        return bands;
    }

    private float calculateRms(short[] samples, int count) {
        if (count <= 0) return 0;
        double sum = 0;
        for (int i = 0; i < count; i++) {
            double value = samples[i] / 32768.0;
            sum += value * value;
        }
        return (float) Math.sqrt(sum / count);
    }

    public void enqueuePcm(short[] samples) {
        if (samples == null || samples.length == 0 ||
                !playbackActive.get()) return;
        streamEnded.set(false);
        if (!playbackQueue.offer(samples.clone())) {
            Log.w(TAG, "Playback queue full; dropping audio chunk");
        }
    }


    public void resetPlayback() {
        playbackQueue.clear();
        streamEnded.set(false);
        interruptPlayback();
    }

    public int getQueuedAudioChunks() {
        return playbackQueue.size();
    }

    public boolean isPlaybackActive() {
        return isPlayingBack() || !playbackQueue.isEmpty();
    }

    public void markStreamEnd() {
        streamEnded.set(true);
    }

    private boolean isPlayingBack() {
        return playbackStartTime > playbackEndTime;
    }

    private void playbackLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        long totalSamplesWritten = 0;
        long playbackStartHead = 0;
        long queueDryStart = 0;

        while (playbackActive.get()) {
            try {
                short[] samples = playbackQueue.poll(5, TimeUnit.MILLISECONDS);
                if (samples != null) {
                    queueDryStart = 0;
                    if (listener != null) {
                        listener.onPlaybackLevel(calculateRms(samples, samples.length));
                    }
                    AudioTrack output = player;
                    if (output == null) break;

                    // Start timing on the first actual AudioTrack write.
                    if (playbackStartTime <= playbackEndTime) {
                        playbackStartHead = output.getPlaybackHeadPosition()
                            & 0xffffffffL;
                        totalSamplesWritten = 0;
                        playbackStartTime = System.currentTimeMillis();
                    }
                    int offset = 0;
                    int zeroWriteCount = 0;
                    while (offset < samples.length &&
                            playbackActive.get()) {
                            int written = output.write(samples, offset,
                                samples.length - offset,
                                AudioTrack.WRITE_BLOCKING);

                            if (written < 0) {
                                Log.e(TAG, "AudioTrack write failed: " + written);
                                playbackActive.set(false);
                                fail("Speaker playback write failed: " + written);
                                break;
                            }

                            if (written == 0) {
                                zeroWriteCount++;
                                if (zeroWriteCount >= 3) {
                                    Log.e(TAG, "AudioTrack repeatedly returned zero");
                                    playbackActive.set(false);
                                    fail("Speaker playback stalled: AudioTrack returned zero.");
                                    break;
                                }
                                Thread.yield();
                                continue;
                            }

                            zeroWriteCount = 0;
                            offset += written;
                            totalSamplesWritten += written;
                        }
                    continue;
                }
                if (listener != null) {
                    listener.onPlaybackLevel(0f);
                }

                if (streamEnded.get() && playbackQueue.isEmpty()) {
                    if (queueDryStart == 0) {
                        queueDryStart = System.currentTimeMillis();
                    }

                    AudioTrack output = player;
                    long head = output == null ? 0L :
                        (output.getPlaybackHeadPosition() & 0xffffffffL);
                    long playedSamples = (head - playbackStartHead) & 0xffffffffL;
                    long remainingSamples = Math.max(
                        0L, totalSamplesWritten - playedSamples);
                    long remainingMs = (remainingSamples * 1000L)
                        / PLAYBACK_SAMPLE_RATE;
                    long waitMs = Math.max(20L,
                        Math.min(600L, remainingMs));

                    if (remainingSamples > 0L &&
                            System.currentTimeMillis() - queueDryStart < 1800L) {
                        Thread.sleep(waitMs);
                        continue;
                    }

                    if (remainingSamples == 0L ||
                            System.currentTimeMillis() - queueDryStart >= 1800L) {
                        if (!playbackQueue.isEmpty() || !streamEnded.get()) {
                            continue;
                        }
                        streamEnded.set(false);
                        playbackEndTime = System.currentTimeMillis();
                        if (listener != null) listener.onPlaybackFinished();
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (playbackActive.get()) {
                    fail("Speaker playback failed: " + e.getMessage());
                }
                break;
            }
        }
    }

    public void interruptPlayback() {
        playbackQueue.clear();
        streamEnded.set(false);
        if (listener != null) listener.onPlaybackLevel(0f);

        AudioTrack output = player;
        if (output != null) {
            try {
                output.pause();
                output.flush();
                output.play();
            } catch (Exception e) {
                Log.w(TAG, "Playback interrupt failed", e);
            }
        }
        playbackEndTime = System.currentTimeMillis();
    }

    public void setMuted(boolean value) {
        muted.set(value);
    }

    public boolean isMuted() {
        return muted.get();
    }

    public boolean isRunning() {
        return capturing.get();
    }

    public synchronized void stop() {
        capturing.set(false);
        playbackActive.set(false);
        playbackQueue.clear();
        streamEnded.set(false);

        Thread capture = captureThread;
        Thread playback = playbackThread;
        captureThread = null;
        playbackThread = null;

        if (capture != null) capture.interrupt();
        if (playback != null) playback.interrupt();

        releaseAudio();
        join(capture);
        join(playback);
        playbackStartTime = 0;
        playbackEndTime = 0;
    }

    private void releaseAudio() {
        releaseEffect(aec);
        releaseEffect(ns);
        releaseEffect(agc);
        aec = null;
        ns = null;
        agc = null;

        AudioRecord input = recorder;
        recorder = null;
        if (input != null) {
            try { input.stop(); } catch (Exception ignored) { }
            try { input.release(); } catch (Exception ignored) { }
        }

        AudioTrack output = player;
        player = null;
        if (output != null) {
            try { output.pause(); } catch (Exception ignored) { }
            try { output.flush(); } catch (Exception ignored) { }
            try { output.stop(); } catch (Exception ignored) { }
            try { output.release(); } catch (Exception ignored) { }
        }

        if (audioManager != null && audioModeChanged) {
            try {
                audioManager.setSpeakerphoneOn(previousSpeaker);
                audioManager.setMode(previousMode);
            } catch (Exception ignored) { }
            audioModeChanged = false;
        }
    }

    private void releaseEffect(android.media.audiofx.AudioEffect effect) {
        if (effect != null) {
            try { effect.setEnabled(false); } catch (Exception ignored) { }
            try { effect.release(); } catch (Exception ignored) { }
        }
    }

    private void join(Thread thread) {
        if (thread == null || thread == Thread.currentThread()) return;
        try { thread.join(700); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void fail(String message) {
        Log.e(TAG, message);
        if (listener != null) listener.onError(message);
    }
}
