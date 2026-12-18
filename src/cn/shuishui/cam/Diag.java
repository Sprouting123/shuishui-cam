package cn.shuishui.cam;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** On-device diagnostic ring. Low-frequency events only; no video data or personal info. */
final class Diag {
    private static final int MAX_LINES = 400;
    private static final long MAX_FILE_BYTES = 96 * 1024;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static File file;
    private static boolean loaded;

    private Diag() {}

    static synchronized void init(Context context) {
        if (loaded) return;
        loaded = true;
        try {
            File dir = context.getFilesDir();
            if (dir == null) return;
            file = new File(dir, "diag.txt");
            if (!file.isFile()) return;
            String text = new String(readAll(file), StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (line.isEmpty()) continue;
                LINES.addLast(line);
                while (LINES.size() > MAX_LINES) LINES.removeFirst();
            }
        } catch (Exception e) {
            file = null;
        }
    }

    static synchronized void log(String tag, String message) {
        String line = CLOCK.format(new Date()) + " [" + tag + "] " + message;
        try { android.util.Log.i("Shui-Diag", line); } catch (RuntimeException ignored) {}
        LINES.addLast(line);
        while (LINES.size() > MAX_LINES) LINES.removeFirst();
        if (file == null) return;
        try {
            FileOutputStream out = new FileOutputStream(file, true);
            try {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
            if (file.length() > MAX_FILE_BYTES) rewrite();
        } catch (Exception ignored) {}
    }

    static synchronized String dump() {
        StringBuilder sb = new StringBuilder();
        for (String line : LINES) sb.append(line).append('\n');
        return sb.toString();
    }

    static synchronized void clear() {
        LINES.clear();
        if (file != null) {
            try { new FileOutputStream(file, false).close(); } catch (Exception ignored) {}
        }
    }

    private static void rewrite() throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String line : LINES) sb.append(line).append('\n');
        FileOutputStream out = new FileOutputStream(file, false);
        try {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }

    private static byte[] readAll(File f) throws IOException {
        long length = Math.min(f.length(), MAX_FILE_BYTES);
        byte[] data = new byte[(int) length];
        FileInputStream in = new FileInputStream(f);
        try {
            int offset = 0;
            while (offset < data.length) {
                int n = in.read(data, offset, data.length - offset);
                if (n < 0) break;
                offset += n;
            }
            if (offset == data.length) return data;
            byte[] shorter = new byte[offset];
            System.arraycopy(data, 0, shorter, 0, offset);
            return shorter;
        } finally {
            in.close();
        }
    }
}
