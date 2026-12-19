package cn.shuishui.cam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;

import java.io.File;
import java.util.Locale;

/** Foreground service that owns the camera, recorder and cat trigger. It keeps running when
 * the screen turns off or the activity goes to the background, like a small security camera. */
public final class WatchService extends Service {
    static final String ACTION_START = "cn.shuishui.cam.action.START";
    static final String ACTION_STOP = "cn.shuishui.cam.action.STOP";
    static final String ACTION_MANUAL = "cn.shuishui.cam.action.MANUAL";
    private static final String EXTRA_CONTINUOUS = "continuous";
    private static final String CHANNEL = "watch";
    private static final int NOTIF_ID = 41;
    private static final String TAG = "Service";

    // Snapshot read by MainActivity (same process).
    static volatile boolean running, continuous, ready, active, writing, closing, closingSaves, previewAttached;
    static volatile int saved, videoWidth = 9, videoHeight = 16, streamW, streamH;
    static volatile String notice;
    static volatile long firstFrameAt, tailLeftMs;
    static volatile float threshold = 45f;   // cat confidence percent: 30 sensitive, 45 standard, 60 strict
    static volatile boolean antibanding50 = true;   // 50 Hz mains anti-flicker (China default)

    private static volatile WatchService instance;
    private static volatile SurfaceView previewView;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Trigger trigger = new Trigger();
    private CameraPipe pipe;
    private boolean explicitStop, openAlbumWanted, closingLocal;
    private long opened, lastChecked, lastStorage, lastNotifAt, lastStatusAt;
    private long lastCatLogAt;
    private float lastCatLogged;
    private boolean catLoggedAbove;
    private String lastNotifText = "";
    private PowerManager.WakeLock wake;

    // ---------------------------------------------------------------- commands from the UI

    static void start(Context c, boolean continuousMode) {
        Intent i = new Intent(c, WatchService.class).setAction(ACTION_START)
                .putExtra(EXTRA_CONTINUOUS, continuousMode);
        c.startForegroundService(i);
    }

    static void stop(Context c, boolean saveIfEmpty, boolean openAlbum) {
        Intent i = new Intent(c, WatchService.class).setAction(ACTION_STOP)
                .putExtra("save", saveIfEmpty).putExtra("album", openAlbum);
        try {
            c.startService(i);
        } catch (RuntimeException e) {
            Diag.log(TAG, "stop command failed: " + e);
        }
    }

    static void manual(Context c) {
        try {
            c.startService(new Intent(c, WatchService.class).setAction(ACTION_MANUAL));
        } catch (RuntimeException e) {
            Diag.log(TAG, "manual command failed: " + e);
        }
    }

    static void setThreshold(float t) {
        threshold = t;
        WatchService s = instance;
        if (s != null) s.trigger.threshold = t;
    }

    static void setAntibanding50(boolean on) {
        antibanding50 = on;
        WatchService s = instance;
        if (s != null && s.pipe != null) s.pipe.setAntibanding50(on);
    }

    /** The activity's preview SurfaceView appeared / changed size. */
    static void previewAvailable(SurfaceView view) {
        previewView = view;
        WatchService s = instance;
        if (s != null) s.attachPreview();
    }

    /** The activity's preview went away (screen off, app in background, surface destroyed). */
    static void previewUnavailable() {
        previewView = null;
        WatchService s = instance;
        if (s != null) s.detachPreview();
    }

    // ---------------------------------------------------------------- lifecycle

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) {
            if (pipe == null && !closingLocal && !running) {
                startSession(intent.getBooleanExtra(EXTRA_CONTINUOUS, false));
            } else if (running) {
                updateNotification(false);
            }
        } else if (ACTION_STOP.equals(action)) {
            boolean save = intent == null || intent.getBooleanExtra("save", true);
            boolean album = intent != null && intent.getBooleanExtra("album", false);
            stopInternal(null, save, album);
        } else if (ACTION_MANUAL.equals(action)) {
            if (ready && !continuous && pipe != null && !closingLocal) {
                Trigger.Action a = trigger.sample(SystemClock.elapsedRealtime(), 0, true);
                apply(a);
                updateNotification(false);
            }
        }
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        main.removeCallbacks(tick);
        if (wake != null) {
            try { if (wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}
            wake = null;
        }
        if (pipe != null) {
            CameraPipe p = pipe;
            pipe = null;
            try { p.close(false); } catch (RuntimeException ignored) {}
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private void startSession(boolean cont) {
        instance = this;
        continuous = cont;
        running = true;
        closing = closingLocal = ready = active = writing = closingSaves = previewAttached = false;
        saved = 0;
        notice = null;
        firstFrameAt = 0;
        tailLeftMs = 0;
        videoWidth = 9;
        videoHeight = 16;
        streamW = streamH = 0;
        explicitStop = openAlbumWanted = false;
        lastChecked = 0;
        lastNotifText = "";
        lastCatLogAt = 0;
        lastCatLogged = 0f;
        catLoggedAbove = false;
        trigger.reset();
        trigger.threshold = threshold;
        CloudSync.init(this);
        CloudSync.reportStatus(this);
        lastStatusAt = SystemClock.elapsedRealtime();
        createChannel();
        startForegroundCompat("正在打开相机…");
        acquireWakeLock();
        if (!ClipFiles.enoughSpace(this)) {
            notice = "可用空间不足，请先保留至少 512 MB 空间。";
            finishSession();
            return;
        }
        opened = lastStorage = SystemClock.elapsedRealtime();
        Diag.log(TAG, "start mode=" + (cont ? "continuous" : "watch"));
        pipe = new CameraPipe(this, new CameraPipe.Events() {
            @Override public void configurePreview(int w, int h, int rot) {
                main.post(() -> {
                    if (pipe == null) return;
                    streamW = w;
                    streamH = h;
                    boolean portrait = rot == 90 || rot == 270;
                    videoWidth = portrait ? h : w;
                    videoHeight = portrait ? w : h;
                    if (previewView != null) attachPreview();
                });
            }
            @Override public void ready() {
                main.post(() -> {
                    if (closingLocal || pipe == null) return;
                    ready = true;
                    if (continuous && firstFrameAt == 0) firstFrameAt = SystemClock.elapsedRealtime();
                    updateNotification(false);
                });
            }
            @Override public void motion(float score) { main.post(() -> checkMotion(score)); }
            @Override public void cat(float confidence, int latencyMs) {
                main.post(() -> checkCat(confidence, latencyMs));
            }
            @Override public void writing() {
                main.post(() -> {
                    if (ready && !closingLocal) { writing = true; updateNotification(false); }
                });
            }
            @Override public void failed(String msg) {
                Diag.log(TAG, "failed: " + msg);
                main.post(() -> {
                    if (notice == null) notice = msg;
                    if (pipe != null) stopInternal(null, false, false);
                    else if (running) finishSession();
                });
            }
            @Override public void saved(String name) {
                Diag.log(TAG, "saved: " + name);
                main.post(() -> {
                    saved++;
                    writing = false;
                    Diag.log(TAG, "saved count=" + saved);
                    CloudSync.onClipSaved(WatchService.this, new File(name));
                    CloudSync.reportStatus(WatchService.this);
                    lastStatusAt = SystemClock.elapsedRealtime();
                    updateNotification(false);
                });
            }
            @Override public void closed() {
                main.post(() -> {
                    main.removeCallbacks(tick);
                    pipelineClosed();
                });
            }
        }, cont);
        pipe.setAntibanding50(antibanding50);
        int degrees = 0;
        try {
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            degrees = wm.getDefaultDisplay().getRotation() * 90;
        } catch (RuntimeException ignored) {}
        pipe.prepare(degrees);
        pipe.open(null);   // preview attaches through attachPreview() once the SurfaceView size matches
        main.postDelayed(tick, 1000);
    }

    private void pipelineClosed() {
        pipe = null;
        boolean open = openAlbumWanted;
        openAlbumWanted = false;
        if (explicitStop && saved == 0 && notice == null)
            notice = continuous ? "没有可保存的视频帧。" : "本次没有识别到猫，未保存片段。";
        Diag.log(TAG, "closed saved=" + saved + " explicitStop=" + explicitStop
                + " notice=" + notice + " openAlbum=" + open);
        finishSession();
        if (open && saved > 0 && notice == null) {
            try {
                startActivity(new Intent(WatchService.this, ClipsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (RuntimeException e) { Diag.log(TAG, "open album failed: " + e); }
        }
    }

    private void finishSession() {
        main.removeCallbacks(tick);
        running = false;
        closing = closingLocal = ready = active = writing = closingSaves = previewAttached = false;
        if (wake != null) {
            try { if (wake.isHeld()) wake.release(); } catch (RuntimeException ignored) {}
            wake = null;
        }
        try { stopForeground(true); } catch (RuntimeException ignored) {}
        stopSelf();
    }

    private void stopInternal(String reason, boolean saveIfEmpty, boolean openAlbum) {
        Diag.log(TAG, "stop reason=" + reason + " saveIfEmpty=" + saveIfEmpty + " openAlbum=" + openAlbum
                + " closing=" + closingLocal + " pipe=" + (pipe != null));
        if (reason != null) notice = reason;
        if (pipe == null || closingLocal) {
            if (pipe == null && running) finishSession();
            return;
        }
        // In watch mode only an in-progress cat (or manual) recording is saved; stopping while
        // idle discards the pre-roll buffer instead of turning the empty scene into a clip.
        boolean save = saveIfEmpty && (continuous || trigger.active() || writing);
        closingLocal = true;
        closingSaves = save;
        if (saveIfEmpty) explicitStop = true;
        if (openAlbum) openAlbumWanted = true;
        closing = true;
        ready = false;
        main.removeCallbacks(tick);
        Diag.log(TAG, "stop save=" + save + " active=" + trigger.active() + " writing=" + writing
                + " saved=" + saved);
        updateNotification(save ? "正在保存…" : "正在停止…");
        pipe.close(save);
    }

    // ---------------------------------------------------------------- preview bridge

    private void attachPreview() {
        SurfaceView v = previewView;
        if (v == null || pipe == null || closingLocal) { previewAttached = false; return; }
        if (streamW == 0 || streamH == 0) return;
        SurfaceHolder h = v.getHolder();
        Surface s = h.getSurface();
        if (s == null || !s.isValid()) { previewAttached = false; return; }
        Rect frame = h.getSurfaceFrame();
        if (frame == null || frame.width() != streamW || frame.height() != streamH) {
            h.setFixedSize(streamW, streamH);   // triggers surfaceChanged -> previewAvailable()
            previewAttached = false;
            return;
        }
        pipe.setPreview(v);
        previewAttached = true;
    }

    private void detachPreview() {
        previewAttached = false;
        if (pipe != null) pipe.setPreview(null);
    }

    // ---------------------------------------------------------------- watch logic

    private void apply(Trigger.Action a) {
        if (a == Trigger.Action.START) writing = false;
        if (pipe != null) pipe.mark(a);
        active = trigger.active();
    }

    private void checkMotion(float score) {
        long now = SystemClock.elapsedRealtime();
        if (!ready || closingLocal || continuous) return;
        lastChecked = now;
        if (firstFrameAt == 0) firstFrameAt = now;
    }

    /** Each completed detector run reports the highest cat confidence (0..1). Recording only
     * starts while a cat is recognised; ordinary movement and light changes no longer trigger. */
    private void checkCat(float confidence, int latencyMs) {
        long now = SystemClock.elapsedRealtime();
        if (!ready || closingLocal || continuous) return;
        if (firstFrameAt == 0) firstFrameAt = now;
        float conf = Math.max(0f, Math.min(1f, confidence));
        float percent = conf * 100f;
        boolean above = percent >= threshold;
        if (now - lastCatLogAt >= 1200
                && (conf >= 0.2f || Math.abs(conf - lastCatLogged) >= 0.2f || above != catLoggedAbove)) {
            lastCatLogAt = now;
            lastCatLogged = conf;
            catLoggedAbove = above;
            Diag.log(TAG, String.format(Locale.US, "cat conf=%.2f %dms%s", conf, latencyMs,
                    above ? " (above)" : ""));
        }
        if (now - firstFrameAt < 2000 && !trigger.active()) return;
        Trigger.Action a = trigger.sample(now, percent, false);
        if (trigger.active()) tailLeftMs = trigger.tailLeft(now);
        if (a != Trigger.Action.NONE) {
            Diag.log(TAG, "trigger " + a + " cat=" + String.format(Locale.US, "%.2f", conf)
                    + " ms=" + latencyMs);
            apply(a);
            updateNotification(false);
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closingLocal || pipe == null) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastStatusAt >= 300000L) {
                lastStatusAt = now;
                CloudSync.reportStatus(WatchService.this);
            }
            if ((!continuous || !ready) && now - (lastChecked > 0 ? lastChecked : opened) > 15000) {
                stopInternal(ready ? "无法读取检测画面，请试连续录像。" : "相机未能启动，请重试或切换拍摄模式。",
                        false, false);
                return;
            }
            if (now - lastStorage > 8000) {
                lastStorage = now;
                if (!ClipFiles.enoughSpace(WatchService.this)) {
                    stopInternal("可用空间不足 512 MB，已停止拍摄。", false, false);
                    return;
                }
                if (Build.VERSION.SDK_INT >= 29 &&
                        getSystemService(PowerManager.class).getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE) {
                    stopInternal("系统提示手机过热，请等设备降温再继续。", false, false);
                    return;
                }
            }
            if (ready) {
                if (trigger.active()) tailLeftMs = trigger.tailLeft(now);
                active = trigger.active();
                updateNotification(false);
            }
            main.postDelayed(this, 1000);
        }
    };

    // ---------------------------------------------------------------- foreground notification

    private void acquireWakeLock() {
        if (wake != null) return;
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shuishui:watch");
            wake.setReferenceCounted(false);
            wake.acquire();
        } catch (RuntimeException e) {
            Diag.log(TAG, "wakelock failed: " + e);
            wake = null;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "值守状态", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                ch.enableVibration(false);
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(this, 0, open, flags);
        Intent stop = new Intent(this, WatchService.class).setAction(ACTION_STOP)
                .putExtra("save", true).putExtra("album", false);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop, flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.bowl)
                .setContentTitle("水水碗边相机 · " + (continuous ? "连续录像" : "识猫值守"))
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.bowl),
                        continuous ? "停止并保存" : "停止值守", stopPi).build());
        return b.build();
    }

    private void startForegroundCompat(String text) {
        Notification n = buildNotification(text);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                    | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIF_ID, n);
        }
        lastNotifText = text;
        lastNotifAt = SystemClock.elapsedRealtime();
    }

    private String notificationText() {
        if (closing) return closingSaves ? "正在保存…" : "正在停止…";
        if (!ready) return "正在打开相机…";
        if (continuous) {
            long elapsed = firstFrameAt == 0 ? 0 : SystemClock.elapsedRealtime() - firstFrameAt;
            return String.format(Locale.CHINA, "连续录像中 %02d:%02d · 已存 %d 段",
                    elapsed / 60000, elapsed / 1000 % 60, saved);
        }
        if (active) {
            return writing ? "正在录制 · " + ((tailLeftMs + 999) / 1000) + " 秒 · 已存 " + saved + " 段"
                    : "已触发，等待视频帧…";
        }
        if (writing) return "正在检查视频…";
        long elapsed = firstFrameAt == 0 ? 0 : SystemClock.elapsedRealtime() - firstFrameAt;
        long pre = Math.min(Trigger.PRE_SECONDS, elapsed / 1000);
        return (pre < Trigger.PRE_SECONDS ? "预录中 " + pre + " / " + Trigger.PRE_SECONDS + " 秒" : "等待水水出现")
                + " · 已存 " + saved + " 段";
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification(text));
            lastNotifText = text;
            lastNotifAt = SystemClock.elapsedRealtime();
        } catch (RuntimeException e) {
            Diag.log(TAG, "notify failed: " + e);
        }
    }

    private void updateNotification(boolean force) {
        long now = SystemClock.elapsedRealtime();
        String text = notificationText();
        if (!force && text.equals(lastNotifText) && now - lastNotifAt < 3000) return;
        if (!force && text.equals(lastNotifText) && !text.startsWith("连续录像中")) return;
        updateNotification(text);
    }
}
