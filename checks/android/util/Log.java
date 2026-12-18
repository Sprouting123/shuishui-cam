package android.util;
public class Log {
    public static int i(String tag, String msg) { return 0; }
    public static void e(String tag, String msg, Throwable t) { t.printStackTrace(); }
    public static void w(String tag, String msg, Throwable... args) { System.err.println(msg); }
}
