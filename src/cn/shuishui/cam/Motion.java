package cn.shuishui.cam;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Consecutive-frame motion area for a fixed camera. Use on one analysis thread. */
final class Motion {
    private static final int SIDE = 96;
    private static final int THRESHOLD = 16;  // 8-bit luma
    private final int[] previous = new int[SIDE * SIDE];
    private final int[] change = new int[SIDE * SIDE];
    private final int[] active = new int[SIDE * SIDE];
    private final int[] global = new int[511];
    private final int[][] byTone = new int[16][511];
    private final int[] counts = new int[16];
    private final int[] correction = new int[16];
    private final int[] xSamples = new int[SIDE * 3];
    private final int[] ySamples = new int[SIDE * 3];
    private int lastWidth, lastHeight;

    Motion() {}

    void reset() {
        lastWidth = lastHeight = 0;
    }

    /** Returns 0..100. The first sample establishes a baseline. No buffer is retained. */
    float update(ByteBuffer y, int width, int height, int rowStride, int pixelStride) {
        long rowBytes = (width - 1L) * pixelStride + 1;
        if (y == null || width <= 0 || height <= 0 || pixelStride <= 0
                || rowStride < rowBytes || (height - 1L) * rowStride + rowBytes > y.remaining()) {
            reset();
            return 0f;
        }
        float scale = Math.min(1f, (float) SIDE / Math.max(width, height));
        int cols = Math.max(1, Math.round(width * scale));
        int rows = Math.max(1, Math.round(height * scale));
        int size = cols * rows;
        sampleOffsets(xSamples, cols, width, pixelStride);
        sampleOffsets(ySamples, rows, height, rowStride);
        boolean first = width != lastWidth || height != lastHeight;
        lastWidth = width;
        lastHeight = height;

        // Average nine evenly spaced samples per cell, including at the edges.
        // Absolute reads respect a plane's position, row padding and pixel stride.
        int start = y.position();
        for (int r = 0, i = 0; r < rows; r++) {
            int a = start + ySamples[3 * r];
            int b = start + ySamples[3 * r + 1];
            int c = start + ySamples[3 * r + 2];
            for (int x = 0; x < cols; x++, i++) {
                int sum = 0;
                for (int k = 3 * x; k < 3 * x + 3; k++) {
                    int dx = xSamples[k];
                    sum += (y.get(a + dx) & 255) + (y.get(b + dx) & 255) + (y.get(c + dx) & 255);
                }
                int now = (sum + 4) / 9;
                if (first) previous[i] = now;
                else change[i] = now - previous[i];
            }
        }
        if (first) return 0f;

        // A global median ignores small moving subjects. When most of the image
        // shifts, also allow the exposure change to depend on original brightness
        // (camera gain, shadows and highlight clipping).
        Arrays.fill(global, 0);
        int shifted = 0;
        for (int i = 0; i < size; i++) {
            global[change[i] + 255]++;
            if (Math.abs(change[i]) >= 8) shifted++;
        }
        int offset = median(global, size);
        Arrays.fill(correction, offset);
        if (shifted * 2 > size) {
            Arrays.fill(counts, 0);
            for (int[] hist : byTone) Arrays.fill(hist, 0);
            for (int i = 0; i < size; i++) {
                int tone = previous[i] >> 4;
                byTone[tone][change[i] + 255]++;
                counts[tone]++;
            }
            for (int t = 0; t < counts.length; t++) {
                if (counts[t] >= 8) correction[t] = median(byTone[t], counts[t]);
            }
        }
        for (int i = 0; i < size; i++) {
            int residual = change[i] - correction[previous[i] >> 4];
            active[i] = Math.abs(residual) >= THRESHOLD ? 1 : 0;
            previous[i] += change[i];
        }

        // Require local support. Suppress isolated noise and thin ripple edges
        // without expanding a tiny change to an entire rectangular region.
        int moving = 0;
        for (int r = 0, i = 0; r < rows; r++) {
            for (int x = 0; x < cols; x++, i++) {
                if (active[i] == 0) continue;
                int n = 0;
                for (int v = Math.max(0, r - 1); v <= Math.min(rows - 1, r + 1); v++) {
                    for (int u = Math.max(0, x - 1); u <= Math.min(cols - 1, x + 1); u++) {
                        n += active[v * cols + u];
                    }
                }
                if (n >= 4) moving++;
            }
        }
        return 100f * moving / size;
    }

    private static void sampleOffsets(int[] dest, int cells, int pixels, int stride) {
        for (int i = 0; i < cells * 3; i++) {
            dest[i] = (int) (((2L * i + 1) * pixels) / (cells * 6)) * stride;
        }
    }

    private static int median(int[] hist, int size) {
        int middle = size / 2;
        for (int i = 0; i < hist.length; i++) {
            middle -= hist[i];
            if (middle < 0) return i - 255;
        }
        return 0;
    }
}
