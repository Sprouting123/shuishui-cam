package cn.shuishui.cam;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaMuxer;
import android.view.Surface;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Uses production worker, command queue, IDR detection and GOP ring on a desktop JVM. */
public final class RecorderCheck implements ClipRecorder.Listener {
    private final List<String> events = new ArrayList<>();
    private final ClipRecorder recorder = new ClipRecorder(new Context(), this);
    private final Surface surface;
    private final MediaCodec codec;

    public void writing() { events.add("writing"); }
    public void saved(String path) { events.add("saved " + new File(path).getName()); }
    public void error(String message) { events.add("error " + message); }

    private RecorderCheck() throws Exception {
        MediaMuxer.trace.clear();
        surface = recorder.start(1280, 720, 30, 90, 12);
        codec = MediaCodec.current;
        if (!codec.started || surface == null) throw new AssertionError("start");
    }

    private void frame(int id, long pts, boolean key) {
        codec.enqueue(pts, key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0,
                new byte[]{0, 0, 1, (byte)(key ? 0x65 : 0x41), (byte)id});
    }

    private void preroll() throws Exception {
        codec.enqueue(0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG, new byte[]{0, 0, 1, 0x67, 0x42});
        frame(1, 30000, false); // discard before first sync
        frame(2, 60000, true);
        frame(3, 90000, false);
        codec.drained();
    }

    private void verify(String test, boolean manual, String error, String... expected) {
        recorder.close(manual);
        recorder.close(true); // idempotent even when the second call requests a save
        if (codec.started || !codec.released || !surface.released || !codec.eos)
            throw new AssertionError(test + " lifecycle");
        List<String> callbacks = new ArrayList<>();
        List<String> writes = new ArrayList<>();
        if (error != null) callbacks.add("error " + error);
        if (expected.length > 0) {
            callbacks.add("writing");
            callbacks.add("saved Shui_test.mp4");
            writes.add("angle=90");
            writes.add("start");
            writes.addAll(Arrays.asList(expected));
            writes.addAll(Arrays.asList("stop", "release", "publish"));
        }
        if (!callbacks.equals(events) || !writes.equals(MediaMuxer.trace))
            throw new AssertionError(test + " callbacks=" + events + " writes=" + MediaMuxer.trace);
        System.out.println("PASS " + test + " " + events + " " + MediaMuxer.trace);
    }

    private static void run() throws Exception {
        RecorderCheck r = new RecorderCheck();
        r.preroll();
        r.recorder.begin();
        r.verify("START then immediate close(false)", false, null, "2@0/1", "3@30000/0");

        r = new RecorderCheck();
        r.preroll();
        r.verify("manual idle close(true)", true, null, "2@0/1", "3@30000/0");

        r = new RecorderCheck();
        r.preroll();
        r.verify("automatic idle close(false)", false, null);

        r = new RecorderCheck();
        r.frame(1, 20000, false);
        r.recorder.begin();
        r.verify("START without sync", false, "未收到关键帧，请试连续录像");

        r = new RecorderCheck();
        r.verify("manual close without output", true, "未收到编码视频，请试连续录像");

        r = new RecorderCheck();
        r.recorder.begin();
        r.codec.enqueue(90000, MediaCodec.BUFFER_FLAG_CODEC_CONFIG,
                new byte[]{0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x68, 1, 0, 0, 1, 0x65, 4});
        r.frame(5, 90000, false); // repeated PTS must be increased by a microsecond
        r.frame(6, 120000, false);
        r.verify("START before unflagged IDR + EOS drain", false, null,
                "4@0/1", "5@1/0", "6@30000/0");

        r = new RecorderCheck();
        r.preroll();
        r.recorder.begin();
        r.frame(4, 120000, false);
        r.codec.drained();
        r.recorder.end();
        r.codec.drained();
        r.frame(5, 150000, false);
        r.verify("STOP then manual close without duplicate", true, null,
                "2@0/1", "3@30000/0", "4@60000/0");

        r = new RecorderCheck();
        r.preroll();
        r.frame(4, 13000000, true);
        r.frame(5, 13030000, false);
        r.codec.drained();
        r.verify("old GOP evicted", true, null, "4@0/1", "5@30000/0");
    }

    public static void main(String[] args) {
        try { run(); }
        catch (Throwable t) { t.printStackTrace(); System.exit(1); }
    }
}
