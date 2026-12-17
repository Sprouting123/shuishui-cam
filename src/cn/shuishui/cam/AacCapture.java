package cn.shuishui.cam;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.SystemClock;

import java.nio.ByteBuffer;

/** Microphone PCM to AAC-LC for ClipRecorder. Timestamps use elapsedRealtimeNanos, the same
 * time base Camera2 reports for video frames. One instance per recording session. */
final class AacCapture {
    interface Sink {
        void format(MediaFormat format);
        void sample(byte[] data, long ptsUs);
        void failed(String message);
    }
    private static final String TAG = "Shui-AAC";
    static final int SAMPLE_RATE = 44100, CHANNELS = 1, BIT_RATE = 128000;
    private static final int CHUNK_BYTES = 2048; // 1024 frames of 16-bit mono PCM
    private final Sink sink;
    private volatile boolean running;
    private Thread thread;
    private AudioRecord record;
    private MediaCodec encoder;

    AacCapture(Sink sink) { this.sink = sink; }

    @SuppressWarnings("deprecation")
    void start() throws Exception {
        if (thread != null) throw new IllegalStateException("audio capture already started");
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IllegalStateException("AudioRecord unsupported (" + min + ")");
        int bufferBytes = Math.max(min * 2, 8192);
        AudioRecord r = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
        if (r.getState() != AudioRecord.STATE_INITIALIZED) {
            r.release();
            throw new IllegalStateException("AudioRecord not initialized");
        }
        MediaCodec enc = null;
        try {
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IllegalStateException("AudioRecord did not start");
            enc.start();
        } catch (Exception e) {
            if (enc != null) { try { enc.release(); } catch (RuntimeException ignored) {} }
            try { r.release(); } catch (RuntimeException ignored) {}
            throw e;
        }
        record = r;
        encoder = enc;
        running = true;
        Diag.log(TAG, "start rate=" + SAMPLE_RATE + " ch=" + CHANNELS + " bitrate=" + BIT_RATE + " buf=" + bufferBytes);
        thread = new Thread(this::loop, "Shui-AAC");
        thread.start();
    }

    void close() {
        running = false;
        Thread t = thread;
        thread = null;
        if (t == null || t == Thread.currentThread()) return;
        try {
            t.join(700);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (t.isAlive()) t.interrupt();
    }

    private void loop() {
        AudioRecord r = record;
        MediaCodec enc = encoder;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pcm = new byte[CHUNK_BYTES];
        long frames = 0;
        long baseUs = SystemClock.elapsedRealtimeNanos() / 1000;
        boolean eos = false;
        try {
            while (running) {
                int in = enc.dequeueInputBuffer(15_000);
                if (in >= 0) {
                    int n = r.read(pcm, 0, pcm.length);
                    if (n <= 0) throw new IllegalStateException("AudioRecord read " + n);
                    ByteBuffer buf = enc.getInputBuffer(in);
                    if (buf == null || buf.capacity() < n)
                        throw new IllegalStateException("AAC input buffer unavailable");
                    buf.clear();
                    buf.put(pcm, 0, n);
                    long pts = baseUs + frames * 1_000_000L / SAMPLE_RATE;
                    enc.queueInputBuffer(in, 0, n, pts, 0);
                    frames += n / 2;
                }
                eos = pump(enc, info);
            }
            // Flush buffered audio after capture is released.
            try {
                int in = enc.dequeueInputBuffer(20_000);
                if (in >= 0) enc.queueInputBuffer(in, 0, 0,
                        baseUs + frames * 1_000_000L / SAMPLE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                long deadline = SystemClock.elapsedRealtime() + 400;
                while (!eos && SystemClock.elapsedRealtime() < deadline) {
                    int out = enc.dequeueOutputBuffer(info, 20_000);
                    if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) reportFormat(enc);
                    else if (out >= 0) eos = emit(enc, info, out);
                }
            } catch (RuntimeException ignored) {}
        } catch (Exception e) {
            Diag.log(TAG, "error " + e.getClass().getSimpleName() + ": " + e.getMessage());
            try { sink.failed(e.getClass().getSimpleName() + ": " + e.getMessage()); } catch (RuntimeException ignored) {}
        } finally {
            running = false;
            try { if (r.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) r.stop(); } catch (RuntimeException ignored) {}
            try { r.release(); } catch (RuntimeException ignored) {}
            try { enc.stop(); } catch (RuntimeException ignored) {}
            try { enc.release(); } catch (RuntimeException ignored) {}
            Diag.log(TAG, "end pcmFrames=" + frames);
        }
    }

    /** Emits every encoded packet currently queued. Returns true after seeing end of stream. */
    private boolean pump(MediaCodec enc, MediaCodec.BufferInfo info) {
        boolean eos = false;
        for (;;) {
            int out = enc.dequeueOutputBuffer(info, 0);
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                reportFormat(enc);
            } else if (out >= 0) {
                eos |= emit(enc, info, out);
                if (eos) break;
            } else {
                break;
            }
        }
        return eos;
    }

    private boolean emit(MediaCodec enc, MediaCodec.BufferInfo info, int out) {
        boolean eos = false;
        try {
            if (info.size > 0) {
                boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                ByteBuffer b = enc.getOutputBuffer(out);
                if (b == null) throw new IllegalStateException("AAC output buffer unavailable");
                b.position(info.offset);
                b.limit(info.offset + info.size);
                byte[] data = new byte[info.size];
                b.get(data);
                if (!config) {
                    try { sink.sample(data, info.presentationTimeUs); } catch (RuntimeException ignored) {}
                }
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true;
        } finally {
            try { enc.releaseOutputBuffer(out, false); } catch (RuntimeException ignored) {}
        }
        return eos;
    }

    private void reportFormat(MediaCodec enc) {
        MediaFormat f = enc.getOutputFormat();
        Diag.log(TAG, "format " + describe(f));
        try { sink.format(f); } catch (RuntimeException ignored) {}
    }

    private static String describe(MediaFormat f) {
        try {
            boolean csd = false;
            try { csd = f.getByteBuffer("csd-0") != null; } catch (RuntimeException ignored) {}
            return f.getString(MediaFormat.KEY_MIME) + " " + f.getInteger(MediaFormat.KEY_SAMPLE_RATE) + "Hz ch="
                    + f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) + " csd0=" + csd;
        } catch (RuntimeException e) {
            return "unreadable";
        }
    }
}
