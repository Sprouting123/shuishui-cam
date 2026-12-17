package cn.shuishui.cam;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import java.io.File;
import java.io.IOException;

/** Single silent take. All operations and recorder callbacks use the camera thread. */
final class DirectRecorder {
    private static final String TAG = "Shui-Direct";
    private final Context context;
    private final ClipRecorder.Listener listener;
    private MediaRecorder recorder;
    private Surface input;
    private File temp;
    private long startedAt = -1;

    DirectRecorder(Context context, ClipRecorder.Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    @SuppressWarnings("deprecation")
    Surface prepare(int width, int height, int fps, int rotation) throws Exception {
        if (recorder != null || temp != null) throw new IllegalStateException("请重新开启试录");
        MediaRecorder r = recorder = new MediaRecorder();
        try {
            temp = ClipFiles.create(context);
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setVideoEncodingBitRate(Math.max(1_500_000, Math.min(6_000_000, width * height * fps / 6)));
            r.setVideoSize(width, height);
            r.setVideoFrameRate(fps);
            r.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(44100);
            r.setAudioEncodingBitRate(128000);
            r.setOrientationHint(rotation);
            long headroom = temp.getParentFile().getUsableSpace() - (64L << 20);
            if (headroom < (16L << 20)) throw new IOException("剩余存储空间不足");
            r.setMaxFileSize(Math.min(1L << 30, headroom));
            r.setOutputFile(temp.getAbsolutePath());
            r.setOnInfoListener((source, what, extra) -> {
                if (recorder == source && what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) {
                    Diag.log(TAG, "info max file size reached extra=" + extra);
                    listener.error(headroom >= (1L << 30) ? "单段达到 1 GB 上限，正在结束录像"
                            : "剩余空间不足，正在结束录像");
                }
            });
            r.setOnErrorListener((source, what, extra) -> {
                if (recorder == source) {
                    Diag.log(TAG, "error what=" + what + " extra=" + extra);
                    listener.error("系统录像中断（" + what + "，" + extra + "）");
                }
            });
            r.prepare();
            input = r.getSurface();
            Diag.log(TAG, "prepared " + width + "x" + height + "@" + fps + " rot=" + rotation
                    + " audio=aac/44100/mono/128k file=" + temp.getName());
            return input;
        } catch (Exception e) {
            Diag.log(TAG, "prepare failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            close();
            throw e;
        }
    }

    void start() throws Exception {
        if (recorder == null || startedAt >= 0) throw new IllegalStateException("试录状态异常，请重试");
        try {
            recorder.start();
            startedAt = SystemClock.elapsedRealtime();
            Diag.log(TAG, "started");
        } catch (RuntimeException e) {
            Diag.log(TAG, "start failed: " + e);
            String msg = "系统录像启动失败，请关闭其他相机应用后重试";
            listener.error(msg);
            throw new IOException(msg, e);
        }
    }

    void close() {
        MediaRecorder r = recorder;
        if (r == null) return;
        recorder = null;
        long elapsed = startedAt < 0 ? -1 : SystemClock.elapsedRealtime() - startedAt;
        boolean brief = elapsed >= 0 && elapsed < 2000;
        Diag.log(TAG, "close elapsedMs=" + elapsed + " temp=" + (temp == null ? "none" : temp.length()));
        // An automatic file-size stop can race stop(). Still validate any completed MP4.
        try { if (startedAt >= 0) r.stop(); }
        catch (RuntimeException e) { Log.w(TAG, "stop", e); Diag.log(TAG, "stop error: " + e); }
        try { r.release(); } catch (RuntimeException e) { Log.w(TAG, "release", e); }
        try { if (input != null) input.release(); }
        catch (RuntimeException e) { Log.w(TAG, "surface", e); }
        if (temp == null) return;
        if (temp.length() == 0 && temp.exists() && !temp.delete())
            Log.w(TAG, "Empty temporary file retained");
        if (startedAt < 0) return;
        File clip;
        try {
            clip = ClipFiles.publish(temp);
        } catch (Exception e) {
            Log.w(TAG, "publish", e);
            Diag.log(TAG, "publish error: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            listener.error(brief ? "录制太短，请等预览稳定后试录至少 5 秒"
                    : "录像保存失败，" + e.getMessage());
            return;
        }
        Diag.log(TAG, "published " + clip.getName());
        listener.saved(clip.getAbsolutePath());
    }
}
