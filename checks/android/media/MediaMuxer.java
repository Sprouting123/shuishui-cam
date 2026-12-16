package android.media;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Record the final byte (test frame ID), timestamp, and flags instead of writing an MP4. */
public class MediaMuxer {
    public static class OutputFormat { public static final int MUXER_OUTPUT_MPEG_4 = 0; }
    public static final List<String> trace = new ArrayList<>();
    private boolean started;
    public MediaMuxer(String file, int type) {}
    public void setOrientationHint(int angle) { trace.add("angle=" + angle); }
    public int addTrack(MediaFormat f) { if (f == null) throw new AssertionError("format"); return 7; }
    public void start() { started = true; trace.add("start"); }
    public void writeSampleData(int track, ByteBuffer bytes, MediaCodec.BufferInfo b) {
        if (!started || track != 7 || !bytes.isDirect() || bytes.remaining() != b.size
                || bytes.position() != b.offset) throw new AssertionError("bad write");
        trace.add((bytes.get(b.offset + b.size - 1) & 255) + "@" + b.presentationTimeUs + "/" + b.flags);
    }
    public void stop() { started = false; trace.add("stop"); }
    public void release() { trace.add("release"); }
}
