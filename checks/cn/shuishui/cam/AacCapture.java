package cn.shuishui.cam;

import android.media.MediaFormat;

/** Desktop stand-in so the offline recorder checks exercise the video-only path. */
final class AacCapture {
    interface Sink {
        void format(MediaFormat format);
        void sample(byte[] data, long ptsUs);
        void failed(String message);
    }
    AacCapture(Sink sink) {}
    void start() throws Exception {}
    void close() {}
}
