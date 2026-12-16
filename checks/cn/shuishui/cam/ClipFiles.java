package cn.shuishui.cam;
import android.content.Context;
import java.io.File;
import android.media.MediaMuxer;
final class ClipFiles {
    static File create(Context context) { return new File("mock/Shui_test.part"); }
    static File publish(File source) {
        MediaMuxer.trace.add("publish");
        return new File("mock/Shui_test.mp4");
    }
}
