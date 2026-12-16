package android.media;

import android.os.Bundle;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.*;

/** One scripted producer. A barrier acknowledges all preceding frames on the recorder thread. */
public class MediaCodec {
    public static final int CONFIGURE_FLAG_ENCODE = 1, INFO_OUTPUT_FORMAT_CHANGED = -2,
            BUFFER_FLAG_CODEC_CONFIG = 2, BUFFER_FLAG_KEY_FRAME = 1, BUFFER_FLAG_END_OF_STREAM = 4;
    public static final String PARAMETER_KEY_REQUEST_SYNC_FRAME = "request-sync";
    public static MediaCodec current;
    public boolean released, started, eos;
    private boolean first = true;
    private MediaFormat format;
    private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private ByteBuffer buffer;

    public static class BufferInfo {
        public int offset, size, flags;
        public long presentationTimeUs;
        byte[] data;
        public void set(int offset, int size, long pts, int flags) {
            this.offset = offset; this.size = size; this.presentationTimeUs = pts; this.flags = flags;
        }
    }
    public static MediaCodec createEncoderByType(String type) { return current = new MediaCodec(); }
    public void configure(MediaFormat f, Surface s, Object crypto, int flags) { format = f; }
    public Surface createInputSurface() { return new Surface(); }
    public void start() { started = true; }
    public void setParameters(Bundle parameters) {}
    public MediaFormat getOutputFormat() { return format; }
    public void enqueue(long pts, int flags, byte... data) {
        BufferInfo b = new BufferInfo();
        b.set(3, data.length, pts, flags); // exercise a nonzero buffer offset
        b.data = data;
        queue.add(b);
    }
    public void drained() throws InterruptedException {
        CountDownLatch barrier = new CountDownLatch(1);
        queue.add(barrier);
        if (!barrier.await(3, TimeUnit.SECONDS)) throw new AssertionError("encoder did not drain");
    }
    public int dequeueOutputBuffer(BufferInfo info, long timeoutUs) throws InterruptedException {
        if (!started || buffer != null) throw new AssertionError("codec state");
        if (first) { first = false; return INFO_OUTPUT_FORMAT_CHANGED; }
        Object next = queue.poll(timeoutUs, TimeUnit.MICROSECONDS);
        if (next == null) return -1;
        if (next instanceof CountDownLatch) {
            ((CountDownLatch) next).countDown();
            return -1;
        }
        BufferInfo b = (BufferInfo) next;
        info.set(b.offset, b.size, b.presentationTimeUs, b.flags);
        buffer = ByteBuffer.allocate(b.size + 6);
        buffer.position(b.offset);
        buffer.put(b.data);
        buffer.clear();
        return 0;
    }
    public ByteBuffer getOutputBuffer(int i) { return buffer; }
    public void releaseOutputBuffer(int i, boolean render) { buffer = null; }
    public void signalEndOfInputStream() {
        if (eos) throw new AssertionError("second EOS");
        eos = true;
        enqueue(0, BUFFER_FLAG_END_OF_STREAM);
    }
    public void stop() { started = false; }
    public void release() { released = true; }
}
