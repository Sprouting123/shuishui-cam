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

/** Foreground service that owns the camera, recorder and motion trigger. It keeps running when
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
    static volatile boolean running, continuous, ready, active, writing, closing, previewAttached;
    static volatile int saved, videoWidth = 9, videoHeight = 16, streamW, streamH;
    static volatile String notice;
    static volatile long firstFrameAt, tailLeftMs;
    static volatile float threshold = 1.5f;

    private static volatile WatchService instance;
    private static volatile SurfaceView previewView;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Trigger trigger = new Trigger();
    private CameraPipe pipe;
    private boolean explicitStop, openAlbumWanted, closingLocal;
    private long opened, lastChecked, lastStorage, lastNotifAt;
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
        closing = closingLocal = ready = active = writing = previewAttached = false;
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
        trigger.reset();
        trigger.threshold = threshold;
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
            notice = "没有可保存的视频帧。请用连续录像试拍 5 秒后再停。";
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
        closing = closingLocal = ready = active = writing = previewAttached = false;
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
        closingLocal = true;
        if (saveIfEmpty) explicitStop = true;
        if (openAlbum) openAlbumWanted = true;
        closing = true;
        ready = false;
        main.removeCallbacks(tick);
        updateNotification("正在保存…");
        pipe.close(saveIfEmpty);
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
        if (now - firstFrameAt >= 2000 || trigger.active()) {
            Trigger.Action a = trigger.sample(now, score, false);
            if (trigger.active()) tailLeftMs = trigger.tailLeft(now);
            if (a != Trigger.Action.NONE) {
                Diag.log(TAG, "trigger " + a + " score=" + String.format(Locale.US, "%.2f", score));
                apply(a);
                updateNotification(false);
            }
        }
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closingLocal || pipe == null) return;
            long now = SystemClock.elapsedRealtime();
            if ((!continuous || !ready) && now - (lastChecked > 0 ? lastChecked : opened) > 15000) {
                stopInternal(ready ? "无法读取移动检测画面，请试连续录像。" : "相机未能启动，请重试或切换拍摄模式。",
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
                .setContentTitle("水水碗边相机 · " + (continuous ? "连续录像" : "移动值守"))
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.bowl), "停止并保存", stopPi).build());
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
        if (closing) return "正在保存…";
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
