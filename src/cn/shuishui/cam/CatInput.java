package cn.shuishui.cam;

import java.nio.ByteBuffer;

/** Pixel conversion feeding the cat detector. Pure Java, no Android or TFLite types. */
final class CatInput {
    private CatInput() {}

    /** Stretches upright ARGB pixels to outW x outH RGB bytes (what the model was validated on). */
    static void rgbFromArgb(int[] argb, int srcW, int srcH, int outW, int outH, byte[] out) {
        if (srcW == outW && srcH == outH) {
            for (int i = 0, p = 0; i < outW * outH; i++, p += 3) {
                int c = argb[i];
                out[p] = (byte) ((c >> 16) & 255);
                out[p + 1] = (byte) ((c >> 8) & 255);
                out[p + 2] = (byte) (c & 255);
            }
            return;
        }
        for (int oy = 0; oy < outH; oy++) {
            float sy = (oy + 0.5f) * srcH / outH - 0.5f;
            if (sy < 0) sy = 0;
            if (sy > srcH - 1) sy = srcH - 1;
            int y0 = (int) sy, y1 = Math.min(y0 + 1, srcH - 1);
            float fy = sy - y0;
            int row0 = y0 * srcW, row1 = y1 * srcW;
            int p = oy * outW * 3;
            for (int ox = 0; ox < outW; ox++, p += 3) {
                float sx = (ox + 0.5f) * srcW / outW - 0.5f;
                if (sx < 0) sx = 0;
                if (sx > srcW - 1) sx = srcW - 1;
                int x0 = (int) sx, x1 = Math.min(x0 + 1, srcW - 1);
                float fx = sx - x0;
                int c00 = argb[row0 + x0], c10 = argb[row0 + x1];
                int c01 = argb[row1 + x0], c11 = argb[row1 + x1];
                float w00 = (1 - fx) * (1 - fy), w10 = fx * (1 - fy);
                float w01 = (1 - fx) * fy, w11 = fx * fy;
                out[p] = (byte) Math.round(((c00 >> 16) & 255) * w00 + ((c10 >> 16) & 255) * w10
                        + ((c01 >> 16) & 255) * w01 + ((c11 >> 16) & 255) * w11);
                out[p + 1] = (byte) Math.round(((c00 >> 8) & 255) * w00 + ((c10 >> 8) & 255) * w10
                        + ((c01 >> 8) & 255) * w01 + ((c11 >> 8) & 255) * w11);
                out[p + 2] = (byte) Math.round((c00 & 255) * w00 + (c10 & 255) * w10
                        + (c01 & 255) * w01 + (c11 & 255) * w11);
            }
        }
    }

    /** Converts YUV_420_888 planes (sensor orientation) to an upright stretched RGB frame.
     * rotation is the clockwise angle that makes the sensor image upright. */
    static void rgbFromYuv(ByteBuffer y, int yRowStride, int yPixelStride,
                           ByteBuffer u, int uRowStride, int uPixelStride,
                           ByteBuffer v, int vRowStride, int vPixelStride,
                           int rawW, int rawH, int rotation, int outW, int outH, byte[] out) {
        boolean swap = rotation == 90 || rotation == 270;
        int upW = swap ? rawH : rawW;
        int upH = swap ? rawW : rawH;
        int yBase = y.position(), uBase = u.position(), vBase = v.position();
        int cw = Math.max(1, rawW / 2), ch = Math.max(1, rawH / 2);
        for (int oy = 0; oy < outH; oy++) {
            float uy = (oy + 0.5f) * upH / outH - 0.5f;
            if (uy < 0) uy = 0;
            if (uy > upH - 1) uy = upH - 1;
            int p = oy * outW * 3;
            for (int ox = 0; ox < outW; ox++, p += 3) {
                float ux = (ox + 0.5f) * upW / outW - 0.5f;
                if (ux < 0) ux = 0;
                if (ux > upW - 1) ux = upW - 1;
                float rx, ry;
                if (rotation == 90) { rx = uy; ry = rawH - 1 - ux; }
                else if (rotation == 180) { rx = rawW - 1 - ux; ry = rawH - 1 - uy; }
                else if (rotation == 270) { rx = rawW - 1 - uy; ry = ux; }
                else { rx = ux; ry = uy; }
                int x0 = Math.min((int) rx, rawW - 1);
                int y0 = Math.min((int) ry, rawH - 1);
                int x1 = Math.min(x0 + 1, rawW - 1);
                int y1 = Math.min(y0 + 1, rawH - 1);
                float fx = rx - x0, fy = ry - y0;
                int y00 = sample(y, yBase, yRowStride, yPixelStride, x0, y0);
                int y10 = sample(y, yBase, yRowStride, yPixelStride, x1, y0);
                int y01 = sample(y, yBase, yRowStride, yPixelStride, x0, y1);
                int y11 = sample(y, yBase, yRowStride, yPixelStride, x1, y1);
                float yv = (y00 * (1 - fx) + y10 * fx) * (1 - fy)
                        + (y01 * (1 - fx) + y11 * fx) * fy;
                int cx = Math.min((int) (rx * 0.5f), cw - 1);
                int cy = Math.min((int) (ry * 0.5f), ch - 1);
                int uu = sample(u, uBase, uRowStride, uPixelStride, cx, cy) - 128;
                int vv = sample(v, vBase, vRowStride, vPixelStride, cx, cy) - 128;
                int c = Math.round(yv) - 16;
                int r = (298 * c + 409 * vv + 128) >> 8;
                int g = (298 * c - 100 * uu - 208 * vv + 128) >> 8;
                int b = (298 * c + 516 * uu + 128) >> 8;
                out[p] = (byte) clamp(r);
                out[p + 1] = (byte) clamp(g);
                out[p + 2] = (byte) clamp(b);
            }
        }
    }

    private static int sample(ByteBuffer plane, int base, int rowStride, int pixelStride, int x, int y) {
        return plane.get(base + y * rowStride + x * pixelStride) & 255;
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }
}
