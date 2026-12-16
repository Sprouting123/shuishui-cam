package cn.shuishui.cam;

/** Framing and NAL-header check for a single encoded access unit, not a slice decoder. */
final class Avc {
    private Avc() {}

    static boolean hasIdr(byte[] data) {
        if (data == null || data.length < 2) return false;

        // A 4-byte length in the range 256..511 also starts with 00 00 01.
        // Prefer a complete length-prefixed packet over that ambiguous start code.
        int result = lengthPrefixed(data);
        if (result >= 0) return result == 1;

        boolean bare = data[0] != 0;
        if (bare && (data[0] & 31) != 5) return false;
        int start = bare ? 0 : -1;
        int zeros = 0;
        boolean idr = false;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == 0) {
                zeros++;
                continue;
            }
            if (zeros >= 2 && data[i] == 1) {
                if (bare) return false; // Never search through unframed garbage.
                if (start >= 0) {
                    int type = nalType(data, start, i - zeros);
                    if (type < 0) return false;
                    idr |= type == 5;
                }
                start = i + 1;
            } else if (start < 0) {
                return false;
            }
            zeros = 0;
        }
        if (start < 0) return false;
        int last = nalType(data, start, data.length - zeros);
        return last >= 0 && (idr || last == 5);
    }

    // -1 means the buffer did not parse as a sequence of 4-byte AVCC lengths.
    private static int lengthPrefixed(byte[] data) {
        int p = 0;
        boolean idr = false;
        while (p < data.length) {
            if (data.length - p < 4) return -1;
            int length = (data[p] << 24) | ((data[p + 1] & 255) << 16)
                    | ((data[p + 2] & 255) << 8) | (data[p + 3] & 255);
            p += 4;
            // Reject zero, signed overflow and truncation before computing p + length.
            if (length < 2 || length > data.length - p) return -1;
            int type = nalType(data, p, p + length);
            if (type < 0) return -1;
            idr |= type == 5;
            p += length;
        }
        return idr ? 1 : 0;
    }

    private static int nalType(byte[] data, int start, int end) {
        if (end - start < 2) return -1; // Header alone is never a complete slice.
        int header = data[start] & 255;
        int type = header & 31;
        if ((header & 128) != 0 || type == 0 || type >= 24) return -1;
        if (type == 5 && (header & 0x60) == 0) return -1; // IDRs must be reference pictures.
        return type;
    }
}
