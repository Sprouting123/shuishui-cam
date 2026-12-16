package android.media;
public class MediaFormat {
    public static final String MIMETYPE_VIDEO_AVC = "video/avc", KEY_COLOR_FORMAT = "color",
            KEY_FRAME_RATE = "fps", KEY_I_FRAME_INTERVAL = "gop", KEY_BIT_RATE = "bitrate",
            KEY_MIME = "mime", KEY_WIDTH = "width", KEY_HEIGHT = "height";
    public static MediaFormat createVideoFormat(String codec, int w, int h) { return new MediaFormat(); }
    public void setInteger(String key, int value) {}
    public String getString(String key) { return MIMETYPE_VIDEO_AVC; }
    public int getInteger(String key) { return 0; }
    public java.nio.ByteBuffer getByteBuffer(String key) { return null; }
}
