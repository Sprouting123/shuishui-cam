package cn.shuishui.cam;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Background uploader for the Shuishui cloud album. One worker thread per process. */
final class CloudSync {
    private static final String PREFS = "cloud";
    private static final String KEY_URL = "server_url", KEY_TOKEN = "upload_token";
    private static final String KEY_WIFI = "wifi_only", KEY_DONE = "uploaded";
    private static final int CONNECT_TIMEOUT_MS = 15000, READ_TIMEOUT_MS = 120000;
    private static final String TAG = "Cloud";

    private static final Object LOCK = new Object();
    private static final ArrayDeque<File> QUEUE = new ArrayDeque<>();
    private static Thread worker;
    private static Context app;
    private static volatile boolean uploading;
    private static volatile String uploadingName;
    private static volatile int uploadingPercent;
    private static volatile String lastError;
    private static volatile boolean statusPending;
    private static volatile boolean statusReportedOnce;
    private static volatile boolean statusHealthy = true;

    private CloudSync() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String serverUrl(Context c) { return prefs(c).getString(KEY_URL, "").trim(); }
    static String uploadToken(Context c) { return prefs(c).getString(KEY_TOKEN, "").trim(); }
    static boolean wifiOnly(Context c) { return prefs(c).getBoolean(KEY_WIFI, true); }
    static boolean isConfigured(Context c) { return !serverUrl(c).isEmpty() && !uploadToken(c).isEmpty(); }

    static void saveConfig(Context c, String url, String token, boolean wifiOnly) {
        prefs(c).edit().putString(KEY_URL, url == null ? "" : url.trim())
                .putString(KEY_TOKEN, token == null ? "" : token.trim())
                .putBoolean(KEY_WIFI, wifiOnly).apply();
        lastError = null;
        statusHealthy = true;
        synchronized (LOCK) { LOCK.notifyAll(); }
        Diag.log(TAG, "config saved url=" + (url == null ? "" : url.trim()));
        reportStatus(c);
    }

    /** Start the worker (once per process) and queue local clips not uploaded yet. */
    static void init(Context context) {
        Context c = context.getApplicationContext();
        synchronized (LOCK) {
            if (app == null) {
                app = c;
                worker = new Thread(new Runnable() { @Override public void run() { loop(); } }, "Shui-Cloud");
                worker.setDaemon(true);
                worker.start();
            }
        }
        kick(c);
    }

    /** Queue any missing local clips and wake the worker. */
    static void kick(Context context) {
        Context c = context.getApplicationContext();
        if (isConfigured(c)) enqueueMissing(c);
        synchronized (LOCK) { LOCK.notifyAll(); }
    }

    static void onClipSaved(Context context, File file) {
        Context c = context.getApplicationContext();
        if (!isConfigured(c) || file == null || !file.isFile()) return;
        synchronized (LOCK) {
            if (!contains(QUEUE, file) && !isDone(c, file)) QUEUE.addLast(file);
            LOCK.notifyAll();
        }
        Diag.log(TAG, "queued " + file.getName());
    }

    /** Ask the worker to post this phone's battery level to the cloud album. Cheap and coalesced. */
    static void reportStatus(Context context) {
        Context c = context.getApplicationContext();
        if (!isConfigured(c)) return;
        synchronized (LOCK) {
            if (worker == null || statusPending) return;
            statusPending = true;
            LOCK.notifyAll();
        }
    }

    /** Returns {level 0..100, charging 0/1/2}, or null when the battery cannot be read. */
    private static int[] batteryStatus(Context c) {
        int level = -1, charging = 0;
        try {
            Intent battery = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (battery != null) {
                int raw = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
                if (raw >= 0 && scale > 0) level = Math.round(raw * 100f / scale);
                int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                if (status == BatteryManager.BATTERY_STATUS_CHARGING) charging = 1;
                else if (status == BatteryManager.BATTERY_STATUS_FULL) charging = 2;
            }
        } catch (RuntimeException e) {
            Diag.log(TAG, "battery intent failed: " + e);
        }
        if (level < 0) {
            try {
                BatteryManager bm = (BatteryManager) c.getSystemService(Context.BATTERY_SERVICE);
                if (bm != null) level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            } catch (RuntimeException ignored) {}
        }
        if (level < 0) return null;
        if (level > 100) level = 100;
        return new int[]{level, charging};
    }

    private static boolean contains(ArrayDeque<File> q, File f) {
        for (File x : q) if (x.getAbsolutePath().equals(f.getAbsolutePath())) return true;
        return false;
    }

    static void enqueueMissing(Context c) {
        Set<String> done = doneSet(c);
        ArrayList<File> add = new ArrayList<>();
        for (File dir : ClipFiles.locations(c)) {
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!isClip(f)) continue;
                if (done.contains(f.getAbsolutePath())) continue;
                add.add(f);
            }
        }
        Collections.sort(add, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        synchronized (LOCK) {
            for (File f : add) if (!contains(QUEUE, f)) QUEUE.addLast(f);
            LOCK.notifyAll();
        }
    }

    private static boolean isClip(File f) {
        String n = f.getName();
        return f.isFile() && f.length() > 0 && n.startsWith("Shui_") && n.endsWith(".mp4");
    }

    private static Set<String> doneSet(Context c) {
        return new HashSet<>(prefs(c).getStringSet(KEY_DONE, Collections.<String>emptySet()));
    }

    private static boolean isDone(Context c, File f) {
        return doneSet(c).contains(f.getAbsolutePath());
    }

    private static void markDone(Context c, File f) {
        SharedPreferences sp = prefs(c);
        Set<String> done = doneSet(c);
        if (done.size() > 800) {
            Set<String> keep = new HashSet<>();
            for (String p : done) if (new File(p).isFile()) keep.add(p);
            done = keep;
        }
        done.add(f.getAbsolutePath());
        sp.edit().putStringSet(KEY_DONE, done).apply();
    }

    private static boolean wifiConnected(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (RuntimeException e) {
            return true; // cannot query; do not block uploads on a missing system service
        }
    }

    private static int[] counts(Context c) {
        Set<String> done = doneSet(c);
        int total = 0, uploaded = 0;
        for (File dir : ClipFiles.locations(c)) {
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                if (!isClip(f)) continue;
                total++;
                if (done.contains(f.getAbsolutePath())) uploaded++;
            }
        }
        return new int[]{uploaded, total};
    }

    /** Compact status for the album header; null when cloud sync has not been configured. */
    static String shortStatus(Context c) {
        if (!isConfigured(c)) return null;
        int[] n = counts(c);
        String s = "云同步 " + n[0] + "/" + n[1];
        if (uploading) s += " · 上传中 " + uploadingPercent + "%";
        else if (lastError != null) s += " · 待重试";
        else if (n[0] < n[1]) s += " · 待上传 " + (n[1] - n[0]);
        return s;
    }

    static String detailStatus(Context c) {
        if (!isConfigured(c)) return "尚未配置服务器地址和上传口令";
        if (uploading) return "正在上传 " + uploadingName + "（" + uploadingPercent + "%）";
        if (lastError != null) return "上次错误：" + lastError;
        int[] n = counts(c);
        if (n[0] < n[1])
            return wifiOnly(c) && !wifiConnected(c) ? "等待 Wi-Fi 后自动上传" : "等待上传…";
        return "已全部上传";
    }

    private static void loop() {
        int failures = 0;
        while (true) {
            File file = null;
            boolean doStatus = false;
            synchronized (LOCK) {
                while (QUEUE.isEmpty() && !statusPending) {
                    try { LOCK.wait(); } catch (InterruptedException e) { return; }
                }
                if (statusPending) {
                    statusPending = false;
                    doStatus = true;
                } else {
                    file = QUEUE.peekFirst();
                }
            }
            Context c = app;
            if (c == null) continue;
            if (doStatus) {
                if (isConfigured(c) && (!wifiOnly(c) || wifiConnected(c))) {
                    Result r = postStatus(serverUrl(c), uploadToken(c), c);
                    if (r.ok) {
                        if (!statusReportedOnce) {
                            statusReportedOnce = true;
                            Diag.log(TAG, "status reported");
                        } else if (!statusHealthy) {
                            Diag.log(TAG, "status reported again");
                        }
                        statusHealthy = true;
                    } else {
                        if (statusHealthy) Diag.log(TAG, "status failed: " + r.message);
                        statusHealthy = false;
                    }
                }
                continue;
            }
            if (file == null) continue;
            if (!isConfigured(c) || !isClip(file) || isDone(c, file)) {
                synchronized (LOCK) { QUEUE.remove(file); }
                continue;
            }
            if (wifiOnly(c) && !wifiConnected(c)) {
                synchronized (LOCK) {
                    try { LOCK.wait(30000); } catch (InterruptedException e) { return; }
                }
                continue;
            }
            uploading = true;
            uploadingName = file.getName();
            uploadingPercent = 0;
            Result r = upload(serverUrl(c), uploadToken(c), file);
            uploading = false;
            uploadingName = null;
            if (r.ok) {
                failures = 0;
                lastError = null;
                markDone(c, file);
                synchronized (LOCK) { QUEUE.remove(file); }
                Diag.log(TAG, "uploaded " + file.getName() + (r.duplicate ? " (already on server)" : ""));
            } else {
                failures++;
                lastError = r.message;
                Diag.log(TAG, "upload failed " + file.getName() + ": " + r.message);
                long waitMs = r.authError ? 60000 : Math.min(120000, 10000L * failures);
                synchronized (LOCK) {
                    try { LOCK.wait(waitMs); } catch (InterruptedException e) { return; }
                }
            }
        }
    }

    private static final class Result {
        final boolean ok, duplicate, authError;
        final String message;
        Result(boolean ok, boolean duplicate, boolean authError, String message) {
            this.ok = ok; this.duplicate = duplicate; this.authError = authError; this.message = message;
        }
    }

    private static Result fail(String message, boolean auth) {
        return new Result(false, false, auth, message);
    }

    private static Result upload(String base, String token, File file) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(base.replaceAll("/+$", "") + "/api/upload");
            String proto = url.getProtocol();
            if (!"http".equals(proto) && !"https".equals(proto))
                return fail("地址需以 http:// 或 https:// 开头", true);
            long length = file.length();
            if (length <= 0) return fail("文件为空", true);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "video/mp4");
            conn.setRequestProperty("X-Upload-Token", token);
            conn.setRequestProperty("X-File-Name", file.getName());
            conn.setRequestProperty("X-Clip-Time", String.valueOf(clipTimeMs(file)));
            conn.setFixedLengthStreamingMode(length);
            conn.connect();
            IOException writeError = null;
            try (FileInputStream in = new FileInputStream(file); OutputStream out = conn.getOutputStream()) {
                byte[] buf = new byte[65536];
                int n;
                long sent = 0;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    sent += n;
                    uploadingPercent = (int) (sent * 100 / length);
                }
                out.flush();
            } catch (IOException e) {
                writeError = e;
            }
            int code;
            String body;
            try {
                code = conn.getResponseCode();
                InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                body = stream == null ? "" : readAll(stream);
            } catch (IOException e) {
                if (writeError != null)
                    return fail(writeError.getClass().getSimpleName() +
                            (writeError.getMessage() == null ? "" : "：" + writeError.getMessage()), false);
                throw e;
            }
            if (code == 200) {
                boolean dup = body.contains("\"duplicate\": true") || body.contains("\"duplicate\":true");
                return new Result(true, dup, false, "");
            }
            if (code == 401 || code == 403) return fail("上传口令错误（HTTP " + code + "）", true);
            if (code == 507) return fail("服务器空间不足（HTTP 507）", false);
            if (code == 413) return fail("文件超过服务器上限（HTTP 413）", true);
            return fail("HTTP " + code, false);
        } catch (Exception e) {
            String m = e.getMessage();
            return fail(e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : "：" + m), false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static Result postStatus(String base, String token, Context c) {
        HttpURLConnection conn = null;
        try {
            int[] b = batteryStatus(c);
            if (b == null) return fail("读取电量失败", false);
            URL url = new URL(base.replaceAll("/+$", "") + "/api/status");
            String proto = url.getProtocol();
            if (!"http".equals(proto) && !"https".equals(proto))
                return fail("地址需以 http:// 或 https:// 开头", true);
            byte[] body = ("level=" + b[0] + "&charging=" + b[1]).getBytes("UTF-8");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(15000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setUseCaches(false);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
            conn.setRequestProperty("X-Upload-Token", token);
            conn.setFixedLengthStreamingMode(body.length);
            conn.connect();
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body);
                out.flush();
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String resp = stream == null ? "" : readAll(stream);
            if (code == 401 || code == 403) return fail("上传口令错误（HTTP " + code + "）", true);
            if (code == 200) return new Result(true, false, false, "");
            return fail("HTTP " + code + (resp.isEmpty() ? "" : " " + resp), false);
        } catch (Exception e) {
            String m = e.getMessage();
            return fail(e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : "：" + m), false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try {
            byte[] buf = new byte[512];
            int n;
            StringBuilder sb = new StringBuilder();
            while ((n = in.read(buf)) != -1 && sb.length() < 2048) sb.append(new String(buf, 0, n, "UTF-8"));
            return sb.toString();
        } finally {
            in.close();
        }
    }

    static long clipTimeMs(File file) {
        String n = file.getName();
        if (n.startsWith("Shui_") && n.length() >= 24) {
            try {
                SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US);
                f.setLenient(false);
                Date d = f.parse(n.substring(5, 24));
                if (d != null) return d.getTime();
            } catch (ParseException ignored) {}
        }
        return file.lastModified();
    }
}
