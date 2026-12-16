package cn.shuishui.cam;

import java.util.Arrays;

public final class AvcTest {
    private static void check(String name, boolean expected, int... bytes) {
        byte[] data = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) data[i] = (byte) bytes[i];
        if (Avc.hasIdr(data) != expected) throw new AssertionError(name);
    }

    public static void main(String[] args) {
        if (Avc.hasIdr(null)) throw new AssertionError("null");
        check("empty", false);
        check("bare IDR", true, 0x65, 0x88, 0x84);
        check("bare non-IDR", false, 0x41, 0x65, 0x88);
        check("three-byte start", true, 0, 0, 1, 0x25, 0x88);
        check("four-byte start", true, 0, 0, 0, 1, 0x45, 0x88);
        check("Annex B SPS + PPS + IDR", true,
                0, 0, 0, 1, 0x67, 0x42, 0x1e, 0, 0, 0, 1, 0x68, 0xce,
                0, 0, 1, 0x65, 0x88, 0x84, 0, 0);
        check("AVCC SPS + PPS + IDR", true,
                0, 0, 0, 3, 0x67, 0x42, 0x1e, 0, 0, 0, 2, 0x68, 0xce,
                0, 0, 0, 3, 0x65, 0x88, 0x84);
        check("AVCC P frame", false, 0, 0, 0, 3, 0x41, 0x65, 0x88);
        check("parameter sets alone", false, 0, 0, 1, 0x67, 0x42, 0, 0, 1, 0x68, 0xce);
        check("escaped start", false, 0, 0, 1, 0x41, 0, 0, 3, 1, 0x65, 0x88);
        check("leading garbage", false, 0x55, 0, 0, 1, 0x65, 0x88);
        check("forbidden bit", false, 0, 0, 1, 0xe5, 0x88);
        check("non-reference IDR", false, 0x05, 0x88);
        check("missing header", false, 0, 0, 0, 1);
        check("missing payload", false, 0, 0, 1, 0x65);
        check("empty NAL after IDR", false, 0, 0, 1, 0x65, 0x88, 0, 0, 1);
        check("zero length", false, 0, 0, 0, 0, 0x65, 0x88);
        check("overrun", false, 0, 0, 0, 9, 0x65, 0x88);
        check("signed overflow", false, 0xff, 0xff, 0xff, 0xff, 0x65, 0x88);
        check("offset overflow", false, 0x7f, 0xff, 0xff, 0xff, 0x65, 0x88);
        check("truncated after IDR", false, 0, 0, 0, 2, 0x65, 0x88, 0, 0);

        // 357 = 0x165. Misreading its length as Annex B would invent an IDR.
        byte[] ambiguous = new byte[4 + 357];
        Arrays.fill(ambiguous, 4, ambiguous.length, (byte) 0x41);
        ambiguous[2] = 1;
        ambiguous[3] = 0x65;
        if (Avc.hasIdr(ambiguous)) throw new AssertionError("AVCC length includes 0x65");
        ambiguous[4] = 0x65;
        if (!Avc.hasIdr(ambiguous)) throw new AssertionError("long AVCC IDR");
        System.out.println("AvcTest OK");
    }
}
