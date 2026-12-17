package cn.shuishui.cam;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;

/** One Camera2 session. After close(), start a new session with a new recorder. */
final class ClipRecorder {
    interface Listener {
        void saved(String name);
        void error(String message);
        default void writing() {}
    }

    private enum Command { START, STOP, CLOSE, SAVE_AND_CLOSE }
    private static final String TAG = "ShuiClip";
    private static final long RESERVE_BYTES = 64L * 1024 * 1024;
    private final Context context;
    private final Listener listener;
    private final ConcurrentLinkedQueue<Command> commands = new ConcurrentLinkedQueue<>();
    private Thread worker;
    private boolean closed;

    // Owned by worker once started. No disk writes on the camera callback thread.
    private MediaCodec codec;
    private Surface surface;
    private MediaFormat format;
    private int orientation;
    private Ring ring;
    private boolean requested, errorReported;
    private int frames, keys, savedCount;
    private long nextSyncMs;
    private ByteBuffer direct;
    private MediaMuxer muxer;
    private File partial;
    private boolean muxerStarted;
    private int track;
    private long originUs, lastUs, checkSpaceAtMs;
    private final MediaCodec.BufferInfo sampleInfo = new MediaCodec.BufferInfo();
    // Audio: encoded AAC packets from AacCapture; worker owns the ring and muxer track.
    private AacCapture audio;
    private volatile MediaFormat audioFormat;
    private final ConcurrentLinkedQueue<AudioSample> audioQueue = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<AudioSample> audioRing = new ArrayDeque<>();
    private long audioRingBytes, lastAudioUs = -1;
    private int audioTrack = -1, audioFrames, audioSaved;
    // Video and audio encoders do not share a time base on every phone (camera timestamps may
    // use CLOCK_MONOTONIC while AudioRecord uses elapsedRealtime). Measured once from the first
    // video frame so audio timestamps land in the same clock as the muxer's video track.
    private long audioShiftUs;

    ClipRecorder(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    synchronized Surface start(int width, int height, int fps, int rotation, int preSeconds)
            throws Exception {
        if (worker != null || closed) throw new IllegalStateException("录像器不能重复启动");
        if (width <= 0 || height <= 0 || fps <= 0 || rotation % 90 != 0 || preSeconds < 0)
            throw new IllegalArgumentException("录像参数无效");
        orientation = (rotation % 360 + 360) % 360;
        // The cache holds compressed access units, never raw camera frames.
        long budget = Math.min(Runtime.getRuntime().maxMemory() / 6, 24L * 1024 * 1024);
        ring = new Ring(preSeconds * 1_000_000L, budget);
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        long rate = (long) width * height * fps / 6;
        f.setInteger(MediaFormat.KEY_BIT_RATE, (int) Math.min(6_000_000L, Math.max(1_500_000L, rate)));
        try {
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            Diag.log(TAG, "start " + width + "x" + height + "@" + fps + " rot=" + orientation
                    + " pre=" + preSeconds + "s ringMax=" + budget);
            startAudio();
            worker = new Thread(new Runnable() {
                @Override public void run() { ClipRecorder.this.run(); }
            }, "Shui-AVC");
            worker.start();
            return surface;
        } catch (Exception e) {
            Diag.log(TAG, "start failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            stopAudio();
            closed = true;
            releaseEncoder();
            throw e;
        }
    }

    /** Audio is best effort: if the mic or AAC encoder is unavailable, clips stay silent. */
    private void startAudio() {
        try {
            AacCapture cap = new AacCapture(new AacCapture.Sink() {
                @Override public void format(MediaFormat f) { audioFormat = f; }
                @Override public void sample(byte[] data, long ptsUs) { audioQueue.add(new AudioSample(data, ptsUs)); }
                @Override public void failed(String message) { Diag.log(TAG, "audio stopped: " + message); }
            });
            cap.start();
            audio = cap;
        } catch (Exception e) {
            audio = null;
            Diag.log(TAG, "audio unavailable: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private void stopAudio() {
        AacCapture cap = audio;
        audio = null;
        if (cap != null) {
            try { cap.close(); } catch (Exception e) { Diag.log(TAG, "audio close: " + e.getMessage()); }
        }
    }

    synchronized void begin() {
        if (worker != null && !closed) commands.add(Command.START);
    }

    synchronized void end() {
        if (worker != null && !closed) commands.add(Command.STOP);
    }

    /** Disconnect the camera first. May block while finishing the MP4 index. */
    void close(boolean saveIfEmpty) {
        Thread t;
        synchronized (this) {
            t = worker;
            Diag.log(TAG, "close saveIfEmpty=" + saveIfEmpty + " worker=" + (t != null) + " closed=" + closed);
            if (!closed && t != null) commands.add(saveIfEmpty ? Command.SAVE_AND_CLOSE : Command.CLOSE);
            closed = true;
        }
        if (t == null || t == Thread.currentThread()) return;
        boolean interrupted = false;
        while (t.isAlive()) {
            try { t.join(); } catch (InterruptedException e) { interrupted = true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void run() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        try {
            long deadline = Long.MAX_VALUE;
            while (SystemClock.elapsedRealtime() < deadline) {
                Command c;
                while ((c = commands.poll()) != null) {
                    Diag.log(TAG, "command " + c + " requested=" + requested + " frames=" + frames
                            + " keys=" + keys + " muxer=" + (muxer != null));
                    if (c == Command.START && !requested) {
                        requested = true;
                        append(null);
                    } else if (c == Command.STOP && requested) {
                        drainAudio();
                        requested = false;
                        if (muxer == null) report(missing());
                        else finish(true);
                    } else if (c == Command.CLOSE || c == Command.SAVE_AND_CLOSE) {
                        if (c == Command.SAVE_AND_CLOSE && !requested && savedCount==0 && !errorReported)
                            requested = true;
                        deadline = SystemClock.elapsedRealtime() + 1500;
                        try { codec.signalEndOfInputStream(); }
                        catch (IllegalStateException e) { Log.w(TAG,"EOS after camera disconnect",e); break; }
                    }
                }
                drainAudio();
                if (deadline == Long.MAX_VALUE && ring.groups.isEmpty() &&
                        SystemClock.elapsedRealtime() >= nextSyncMs) {
                    nextSyncMs=SystemClock.elapsedRealtime()+1200;
                    Bundle ask=new Bundle();
                    ask.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME,0);
                    try {codec.setParameters(ask);} catch (RuntimeException ignored) {}
                }
                int index = codec.dequeueOutputBuffer(info, 40_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // Codec configuration (SPS/PPS) belongs to each MP4's track.
                    if (format != null) {
                        finish(true);
                        ring.clear();
                    }
                    format = codec.getOutputFormat();
                    Diag.log(TAG, "format changed: " + describe(format));
                } else if (index >= 0) {
                    Sample s = null;
                    try {
                        if (info.size > 0) {
                            ByteBuffer out = codec.getOutputBuffer(index);
                            if (out == null || info.size > ring.maxBytes)
                                throw new IOException("编码帧不可用");
                            out.position(info.offset);
                            out.limit(info.offset + info.size);
                            byte[] bytes = new byte[info.size];
                            out.get(bytes);
                            boolean config=(info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG)!=0;
                            boolean key=(info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME)!=0 && !config;
                            if (!key) key=Avc.hasIdr(bytes);
                            if (!config || key) {
                                frames++;
                                if (key) keys++;
                                if (frames == 1) {
                                    long bootUs = SystemClock.elapsedRealtimeNanos() / 1000;
                                    audioShiftUs = info.presentationTimeUs - bootUs;
                                    Diag.log(TAG, "first frame pts=" + info.presentationTimeUs + " bootUs=" + bootUs
                                            + " audioShiftUs=" + audioShiftUs + " key=" + key
                                            + " size=" + info.size + " config=" + config);
                                } else if (key && keys == 1) Diag.log(TAG, "first key pts=" + info.presentationTimeUs);
                                s = new Sample(bytes, info.presentationTimeUs, key);
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                    if (s != null) {
                        ring.add(s);
                        if (requested) append(s);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        Diag.log(TAG, "eos frames=" + frames + " keys=" + keys + " requested=" + requested);
                        break;
                    }
                }
            }
        } catch (Exception e) {
            Diag.log(TAG, "worker error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            Log.e(TAG, "Encoder stopped", e);
            report("编码器中断（"+e.getClass().getSimpleName()+"），请试连续录像");
        } finally {
            synchronized (this) { closed = true; }
            stopAudio();
            drainAudio();
            if (requested && muxer==null && !errorReported) {
                append(null);
                if(muxer==null && !errorReported) report(missing());
            }
            finish(true);
            Diag.log(TAG, "worker end frames=" + frames + " keys=" + keys + " audio=" + audioFrames
                    + " audioSaved=" + audioSaved + " requested=" + requested
                    + " saved=" + savedCount + " error=" + errorReported);
            ring.clear();
            audioRing.clear();
            audioRingBytes = 0;
            releaseEncoder();
        }
    }

    private void releaseEncoder() {
        if (codec != null) {
            try { codec.stop(); } catch (RuntimeException ignored) { }
            try { codec.release(); } catch (RuntimeException ignored) { }
        }
        if (surface != null) {
            try { surface.release(); } catch (RuntimeException ignored) { }
        }
        codec = null;
        surface = null;
    }

    // A request before the first key frame stays pending. The newest frame is
    // already in the ring, so write it separately only when a muxer exists.
    private void append(Sample next) {
        try {
            if (muxer == null) {
                if (format == null || ring.groups.isEmpty()) return;
                partial = ClipFiles.create(context);
                muxer = new MediaMuxer(partial.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                muxer.setOrientationHint(orientation);
                track = muxer.addTrack(format);
                audioTrack = audioFormat == null ? -1 : muxer.addTrack(audioFormat);
                muxer.start();
                muxerStarted = true;
                checkSpaceAtMs = SystemClock.elapsedRealtime() + 3000;
                originUs = ring.groups.getFirst().get(0).pts;
                lastUs = -1;
                lastAudioUs = -1;
                for (ArrayList<Sample> group : ring.groups)
                    for (Sample frame : group) write(frame);
                for (AudioSample sample : audioRing) writeAudio(sample);
                Diag.log(TAG, "muxer open " + partial.getName() + " groups=" + ring.groups.size()
                        + " originUs=" + originUs + " lastUs=" + lastUs + " audioTrack=" + audioTrack
                        + " audioRing=" + audioRing.size() + " lastAudioUs=" + lastAudioUs);
                listener.writing();
            } else if (next != null) {
                if (SystemClock.elapsedRealtime() >= checkSpaceAtMs) {
                    checkSpaceAtMs = SystemClock.elapsedRealtime() + 3000;
                    if (partial.getParentFile().getUsableSpace() < RESERVE_BYTES) {
                        requested = false;
                        finish(true);
                        report("手机空间不足，已提前结束录像");
                        return;
                    }
                }
                write(next);
            }
        } catch (Exception e) {
            Log.e(TAG, "Cannot write clip", e);
            requested = false;
            String step=partial==null?"创建文件":!muxerStarted?"打开 MP4":"写入视频";
            Diag.log(TAG, "append error step=" + step + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
            finish(true);
            report(step+"失败（"+e.getClass().getSimpleName()+"），请试连续录像");
        }
    }

    private void write(Sample s) {
        long pts = Math.max(lastUs + 1, s.pts - originUs);
        sampleInfo.set(0, s.data.length, pts, s.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        if(direct==null || direct.capacity()<s.data.length)
            direct=ByteBuffer.allocateDirect(Math.max(s.data.length,256*1024));
        direct.clear();
        direct.put(s.data).flip();
        muxer.writeSampleData(track, direct, sampleInfo);
        lastUs = pts;
    }

    /** Worker only: move newly encoded audio into the rolling buffer and the open clip. */
    private void drainAudio() {
        AudioSample a;
        while ((a = audioQueue.poll()) != null) {
            audioFrames++;
            if (audioFrames == 1) Diag.log(TAG, "audio first sample pts=" + a.pts + " size=" + a.data.length);
            audioRing.addLast(a);
            audioRingBytes += a.data.length;
            long limitUs = ring.durationUs + 2_000_000L;
            while (!audioRing.isEmpty()
                    && (a.pts - audioRing.peekFirst().pts > limitUs || audioRingBytes > 4L * 1024 * 1024)) {
                audioRingBytes -= audioRing.removeFirst().data.length;
            }
            if (requested) writeAudio(a);
        }
    }

    private void writeAudio(AudioSample a) {
        if (muxer == null || !muxerStarted || audioTrack < 0) return;
        long pts = (a.pts + audioShiftUs) - originUs;
        if (pts < 0) return; // audio before the key frame that opens this clip
        if (pts <= lastAudioUs) pts = lastAudioUs + 1;
        if (direct == null || direct.capacity() < a.data.length)
            direct = ByteBuffer.allocateDirect(Math.max(a.data.length, 256 * 1024));
        sampleInfo.set(0, a.data.length, pts, 0);
        direct.clear();
        direct.put(a.data).flip();
        muxer.writeSampleData(audioTrack, direct, sampleInfo);
        lastAudioUs = pts;
        audioSaved++;
    }

    private void finish(boolean keep) {
        boolean ok = keep && muxerStarted && lastUs >= 0;
        if (muxer != null) {
            try { if (muxerStarted) muxer.stop(); }
            catch (RuntimeException e) { Log.e(TAG, "MP4 stop", e); Diag.log(TAG, "muxer stop error: " + e); }
            try { muxer.release(); }
            catch (RuntimeException e) { Log.e(TAG, "MP4 release", e); Diag.log(TAG, "muxer release error: " + e); }
        }
        muxer = null;
        muxerStarted = false;
        audioTrack = -1;
        lastAudioUs = -1;
        File tmp = partial;
        partial = null;
        Diag.log(TAG, "finish keep=" + keep + " ok=" + ok + " lastUs=" + lastUs
                + " tmp=" + (tmp == null ? "none" : tmp.getName() + " len=" + tmp.length()));
        if (tmp == null) return;
        if (ok) {
            try {
                File dst = ClipFiles.publish(tmp);
                savedCount++;
                Diag.log(TAG, "published " + dst.getName());
                try { listener.saved(dst.getAbsolutePath()); }
                catch (RuntimeException e) { Log.e(TAG, "Saved callback", e); }
                return;
            } catch (Exception e) {
                Log.e(TAG, "MP4 finalize", e);
                Diag.log(TAG, "publish error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                report("未能确认成片（"+e.getClass().getSimpleName()+"），请查看片段或试连续录像");
                return;
            }
        }
        if (tmp.length()==0 && !tmp.delete()) Log.w(TAG, "Could not remove empty recording");
        if (keep) report("MP4 没有写入有效帧，请试连续录像");
    }

    private static String describe(MediaFormat f) {
        if (f == null) return "null";
        try {
            boolean csd0;
            boolean csd1;
            try { csd0 = f.getByteBuffer("csd-0") != null; } catch (RuntimeException e) { csd0 = false; }
            try { csd1 = f.getByteBuffer("csd-1") != null; } catch (RuntimeException e) { csd1 = false; }
            String mime = f.getString(MediaFormat.KEY_MIME);
            return mime + " " + f.getInteger(MediaFormat.KEY_WIDTH) + "x"
                    + f.getInteger(MediaFormat.KEY_HEIGHT) + " csd0=" + csd0 + " csd1=" + csd1;
        } catch (RuntimeException e) {
            return "unreadable(" + e.getClass().getSimpleName() + ")";
        }
    }

    private String missing() {
        if(frames==0)return "未收到编码视频，请试连续录像";
        if(keys==0)return "未收到关键帧，请试连续录像";
        return "没有可用的预录，请试连续录像";
    }
    private void report(String message) {
        Diag.log(TAG, "report: " + message);
        errorReported=true;
        try { listener.error(message); } catch (RuntimeException e) { Log.e(TAG, "Error callback", e); }
    }

    static final class Sample {
        final byte[] data;
        final long pts;
        final boolean key;
        Sample(byte[] data, long pts, boolean key) {
            this.data = data;
            this.pts = pts;
            this.key = key;
        }
    }

    static final class AudioSample {
        final byte[] data;
        final long pts;
        AudioSample(byte[] data, long pts) {
            this.data = data;
            this.pts = pts;
        }
    }

    /** Discard only whole GOPs so every retained sequence starts at a key frame. */
    static final class Ring {
        final long durationUs, maxBytes;
        final ArrayDeque<ArrayList<Sample>> groups = new ArrayDeque<>();
        long bytes;
        Ring(long durationUs, long maxBytes) {
            this.durationUs = durationUs;
            this.maxBytes = maxBytes;
        }
        void add(Sample s) {
            if (s.key) groups.add(new ArrayList<>());
            if (groups.isEmpty()) return;
            groups.getLast().add(s);
            bytes += s.data.length;
            while (!groups.isEmpty()) {
                ArrayList<Sample> first = groups.getFirst();
                if (bytes <= maxBytes && first.get(first.size() - 1).pts >= s.pts - durationUs) break;
                for (Sample old : groups.removeFirst()) bytes -= old.data.length;
            }
        }
        void clear() {
            groups.clear();
            bytes = 0;
        }
    }
}
