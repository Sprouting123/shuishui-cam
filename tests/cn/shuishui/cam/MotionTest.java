package cn.shuishui.cam;

import java.nio.ByteBuffer;
import java.util.Random;

/** Standalone Java 8 smoke tests. Run with java cn.shuishui.cam.MotionTest. */
public final class MotionTest {
    private static final int W = 288, H = 162;

    private interface Scene {
        int at(int x, int y);
    }

    private static float frame(Motion detector, int w, int h, int stride, int step, Scene scene) {
        int base = 9;
        int end = base + (h - 1) * stride + (w - 1) * step + 1;
        ByteBuffer image = ByteBuffer.allocateDirect(end + 10);
        image.position(base);
        image.limit(end);  // Last row has no trailing padding.
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                image.put(base + y * stride + x * step, (byte) scene.at(x, y));
            }
        }
        ByteBuffer plane = image.asReadOnlyBuffer();
        float score = detector.update(plane, w, h, stride, step);
        if (plane.position() != base || plane.limit() != end) throw new AssertionError("buffer changed");
        if (!(score >= 0f && score <= 100f)) throw new AssertionError("score out of range: " + score);
        return score;
    }

    private static float frame(Motion detector, Scene scene) {
        return frame(detector, W, H, W, 1, scene);
    }

    private static void check(String name, float result, float expected, float tolerance) {
        if (!(Math.abs(result - expected) <= tolerance)) {
            throw new AssertionError(name + ": " + result + " expected " + expected + " +/- " + tolerance);
        }
    }

    public static void main(String[] args) {
        Motion detector = new Motion();
        Scene still = (x, y) -> 110;
        Scene corner = (x, y) -> x >= W - 72 && y >= H - 54 ? 32 : 110;
        check("first", frame(detector, still), 0, 0);
        check("stable", frame(detector, still), 0, 0);
        float entry = frame(detector, W, H, 2 * W + 13, 2, corner);
        check("dark subject at lower right", entry, 100f / 12, .001f);
        check("paused", frame(detector, corner), 0, 0);
        check("exit", frame(detector, still), 100f / 12, .001f);

        Random noise = new Random(17);
        check("sensor noise", frame(detector, (x, y) -> 110 + noise.nextInt(25) - 12), 0, .05f);
        check("noise fades", frame(detector, still), 0, .05f);
        check("isolated hits", frame(detector, (x, y) -> x % 15 < 3 && y % 15 < 3 ? 255 : 110), 0, 0);
        frame(detector, still);
        check("thin ripple", frame(detector, (x, y) -> y / 3 == 19 && x < 90 ? 210 : 110), 0, 0);
        frame(detector, still);
        check("small reflection", frame(detector, (x, y) -> x < 9 && y < 9 ? 220 : 110), 0, .2f);

        detector.reset();
        Scene gradient = (x, y) -> 28 + x * 180 / W;
        check("reset", frame(detector, gradient), 0, 0);
        check("exposure offset", frame(detector, (x, y) -> gradient.at(x, y) + 24), 0, .1f);
        frame(detector, gradient);
        check("gain and clipping", frame(detector,
                (x, y) -> Math.min(255, gradient.at(x, y) * 135 / 100 + 18)), 0, .1f);
        frame(detector, gradient);
        float local = frame(detector, (x, y) -> gradient.at(x, y) + 20
                + (x >= 90 && x < 162 && y >= 36 && y < 90 ? 45 : 0));
        check("exposure plus local movement", local, 100f / 12, .001f);

        check("new size", frame(detector, 53, 97, 68, 1, still), 0, 0);
        check("portrait", frame(detector, 53, 97, 68, 1, (x, y) -> x < 10 ? 210 : 110), 19, 2);
        check("truncated", detector.update(ByteBuffer.allocate(50), 53, 97, 68, 1), 0, 0);
        check("after truncated", frame(detector, 53, 97, 68, 1, still), 0, 0);
        System.out.println("MotionTest OK: entry=" + entry + "% exposure+subject=" + local + "%");
    }
}
