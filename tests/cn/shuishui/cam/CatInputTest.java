package cn.shuishui.cam;

import java.nio.ByteBuffer;

/** Desktop checks for the detector's pixel conversion and rotation mapping. */
public final class CatInputTest {
    private static void check(String name, int actual, int expected, int tolerance) {
        if (Math.abs(actual - expected) > tolerance) {
            throw new AssertionError(name + ": " + actual + " expected " + expected + " +/- " + tolerance);
        }
    }

    private static int u(byte b) { return b & 255; }

    public static void main(String[] args) {
        // Exact copy fast path.
        int[] src = {
                0xffff0000, 0xff00ff00,
                0xff0000ff, 0xffffffff
        };
        byte[] out = new byte[2 * 2 * 3];
        CatInput.rgbFromArgb(src, 2, 2, 2, 2, out);
        check("red r", u(out[0]), 255, 0);
        check("red g", u(out[1]), 0, 0);
        check("red b", u(out[2]), 0, 0);
        check("green g", u(out[4]), 255, 0);
        check("blue b", u(out[10]), 255, 0);

        // Bilinear stretch to a different size: corners keep their colour.
        byte[] big = new byte[4 * 4 * 3];
        CatInput.rgbFromArgb(src, 2, 2, 4, 4, big);
        check("stretch tl r", u(big[0]), 255, 0);
        check("stretch tl g", u(big[1]), 0, 0);
        check("stretch tr g", u(big[(3) * 3 + 1]), 255, 0);
        check("stretch tr r", u(big[(3) * 3]), 0, 0);
        check("stretch bl b", u(big[(3 * 4) * 3 + 2]), 255, 0);
        check("stretch br r", u(big[(3 * 4 + 3) * 3]), 255, 0);
        check("stretch br g", u(big[(3 * 4 + 3) * 3 + 1]), 255, 0);
        check("stretch br b", u(big[(3 * 4 + 3) * 3 + 2]), 255, 0);

        // Raw sensor 4x2 (white left half, black right half), rotated 90 CW -> upright 2x4.
        int rawW = 4, rawH = 2;
        ByteBuffer y = ByteBuffer.allocate((rawH - 1) * 6 + rawW);   // rowStride 6
        y.put(0, (byte) 235); y.put(1, (byte) 235); y.put(2, (byte) 16); y.put(3, (byte) 16);
        y.position(0);
        for (int x = 0; x < rawW; x++) {
            y.put(6 + x, y.get(x));
        }
        y.position(0);
        ByteBuffer u = ByteBuffer.allocate(4);
        ByteBuffer v = ByteBuffer.allocate(4);
        for (int i = 0; i < 4; i++) { u.put(i, (byte) 128); v.put(i, (byte) 128); }
        byte[] upright = new byte[2 * 4 * 3];
        CatInput.rgbFromYuv(y, 6, 1, u, 2, 2, v, 2, 2, rawW, rawH, 90, 2, 4, upright);
        int top = (0 * 2 + 0) * 3, topRight = (0 * 2 + 1) * 3;
        int bottom = (3 * 2 + 0) * 3, bottomRight = (3 * 2 + 1) * 3;
        check("rot90 top white", u(upright[top]), 255, 0);
        check("rot90 top right white", u(upright[topRight]), 255, 0);
        check("rot90 bottom black", u(upright[bottom]), 0, 0);
        check("rot90 bottom right black", u(upright[bottomRight]), 0, 0);

        // 270 CW (90 CCW) puts the raw left half at the bottom.
        byte[] ccw = new byte[2 * 4 * 3];
        CatInput.rgbFromYuv(y, 6, 1, u, 2, 2, v, 2, 2, rawW, rawH, 270, 2, 4, ccw);
        check("rot270 top black", u(ccw[top]), 0, 0);
        check("rot270 bottom white", u(ccw[bottom]), 255, 0);

        // Limited-range YUV -> RGB with colour.
        ByteBuffer y2 = ByteBuffer.allocate(4);
        for (int i = 0; i < 4; i++) y2.put(i, (byte) 180);
        ByteBuffer u2 = ByteBuffer.allocate(2), v2 = ByteBuffer.allocate(2);
        u2.put(0, (byte) 90); v2.put(0, (byte) 240);
        byte[] rgb = new byte[2 * 2 * 3];
        CatInput.rgbFromYuv(y2, 2, 1, u2, 2, 2, v2, 2, 2, 2, 2, 0, 2, 2, rgb);
        check("yuv red", u(rgb[0]), 255, 0);
        check("yuv green", u(rgb[1]), 115, 1);
        check("yuv blue", u(rgb[2]), 114, 1);
        System.out.println("CatInputTest OK");
    }
}
