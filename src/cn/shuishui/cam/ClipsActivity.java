package cn.shuishui.cam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.MediaController;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** Private, device-local album. Only explicit exports go to a document provider. */
public final class ClipsActivity extends Activity {
    private static final int PAPER = 0xfff8f7f2, INK = 0xff153e38, GREEN = 0xff197564;
    private static final int MUTED = 0xff526b65, PALE = 0xffe3eee8, RED = 0xffa03e32;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int EXPORT = 41;
    // Keep deletion behind any pending copy, even if the Activity is recreated.
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor();
    private final SimpleDateFormat date = new SimpleDateFormat("yyyy年M月d日  HH:mm:ss", Locale.CHINA);
    private final ArrayList<Clip> clips = new ArrayList<>();
    private final HashSet<String> picked = new HashSet<>();
    private final Rows rows = new Rows();
    private FrameLayout root, screen;
    private LinearLayout album, selectBar;
    private ListView listView;
    private TextView status, empty, save, remove, manage, selectAllBtn, clearAllBtn, deleteBtn;
    private boolean managing;
    private Clip selected;
    private File pendingExport;
    private VideoView player;
    private MediaController controls;
    private int position;
    private boolean playOnStart = true, copying, loaded, readableState;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable cloudTick = new Runnable() {
        @Override public void run() {
            updateAlbumStatus();
            ui.postDelayed(this, 1000);
        }
    };

    private static final class Clip {
        final File file;
        final long time, bytes;
        Clip(File file) {
            this.file = file;
            time = file.lastModified();
            bytes = file.length();
        }
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Diag.init(getApplicationContext());
        CloudSync.init(getApplicationContext());
        Diag.log("Clips", "open 0.8.1");
        setTitle("水水的片段");
        if (getActionBar() != null) getActionBar().hide();
        getWindow().setStatusBarColor(PAPER);
        getWindow().setNavigationBarColor(PAPER);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        root = new FrameLayout(this);
        root.setBackgroundColor(PAPER);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::navigateBack);
        }
        album = column();
        root.addView(album, MATCH, MATCH);
        LinearLayout nav = bar();
        nav.addView(action("‹  返回", GREEN, PALE, this::finish));
        nav.addView(new View(this), gap());
        nav.addView(action("刷新", GREEN, PALE, this::scan));
        nav.addView(new View(this), dp(8), 1);
        nav.addView(action("诊断", GREEN, PALE, this::showDiag));
        nav.addView(new View(this), dp(8), 1);
        nav.addView(action("云同步", GREEN, PALE, this::showCloud));
        album.addView(nav);
        LinearLayout titleRow = bar();
        TextView title = text("水水的片段", 26, INK, true);
        title.setPadding(0, dp(20), 0, dp(6));
        titleRow.addView(title, weight());
        manage = action("管理", GREEN, PALE, this::toggleManage);
        titleRow.addView(manage);
        album.addView(titleRow);
        status = text("", 14, MUTED, false);
        status.setPadding(0, 0, 0, dp(16));
        album.addView(status);
        FrameLayout content = new FrameLayout(this);
        album.addView(content, new LinearLayout.LayoutParams(MATCH, 0, 1));
        listView = new ListView(this);
        listView.setDivider(new ColorDrawable(Color.TRANSPARENT));
        listView.setDividerHeight(dp(9));
        listView.setSelector(new ColorDrawable(Color.TRANSPARENT));
        listView.setAdapter(rows);
        listView.setOnItemClickListener((parent, view, index, id) -> {
            Clip c = rows.getItem(index);
            if (managing) togglePick(c);
            else open(c);
        });
        content.addView(listView, MATCH, MATCH);
        empty = text("正在读取片段…", 16, MUTED, false);
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(dp(6), 1);
        content.addView(empty, MATCH, MATCH);
        listView.setEmptyView(empty);
        selectBar = bar();
        selectAllBtn = action("全选", GREEN, PALE, this::toggleSelectAll);
        clearAllBtn = action("清空全部", RED, 0xfff8e9e4, this::confirmClearAll);
        deleteBtn = action("删除所选", Color.WHITE, RED, this::confirmDeletePicked);
        selectBar.addView(selectAllBtn, new LinearLayout.LayoutParams(0, WRAP, 1));
        selectBar.addView(new View(this), dp(8), 1);
        selectBar.addView(clearAllBtn, new LinearLayout.LayoutParams(0, WRAP, 1));
        selectBar.addView(new View(this), dp(8), 1);
        selectBar.addView(deleteBtn, new LinearLayout.LayoutParams(0, WRAP, 1.2f));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(MATCH, WRAP);
        barLp.topMargin = dp(10);
        album.addView(selectBar, barLp);
        selectBar.setVisibility(View.GONE);
        if (state != null) {
            pendingExport = (File) state.getSerializable("export");
            File file = (File) state.getSerializable("selected");
            if (file != null && file.isFile()) {
                position = state.getInt("position");
                playOnStart = state.getBoolean("playing", true);
                open(new Clip(file));
            }
        }
        scan();
    }

    private void scan() {
        status.setText("正在读取片段…");
        DISK.execute(() -> {
            ArrayList<Clip> found = new ArrayList<>();
            boolean ok = false;
            try {
                for (File dir : ClipFiles.locations(this)) {
                    File[] files = dir.listFiles((d, name) -> name.startsWith("Shui_")
                            && (name.endsWith(".mp4") || name.endsWith(".part")));
                    if (files == null) continue;
                    ok = true;
                    for (File f : files) {
                        if (!f.isFile() || f.length()==0) continue;
                        if (f.getName().endsWith(".part")) {
                            // The gallery opens after recording stops. Read orphaned,
                            // finalized clips without ever moving an active writer's file.
                            try { ClipFiles.inspect(f); } catch (IOException | RuntimeException e) {
                                Diag.log("Clips", "skip part " + f.getName() + ": " + e.getMessage());
                                continue;
                            }
                        }
                        found.add(new Clip(f));
                    }
                }
                found.sort((a, b) -> a.time == b.time
                        ? b.file.getName().compareTo(a.file.getName()) : Long.compare(b.time, a.time));
            } catch (SecurityException e) { Diag.log("Clips", "scan denied: " + e.getMessage()); }
            Diag.log("Clips", "scan found=" + found.size() + " readable=" + ok);
            final boolean readable = ok;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                clips.clear();
                clips.addAll(found);
                if (managing) {
                    HashSet<String> alive = new HashSet<>();
                    for (Clip c : clips) alive.add(c.file.getAbsolutePath());
                    picked.retainAll(alive);
                    if (clips.isEmpty()) { managing = false; picked.clear(); }
                }
                loaded = true;
                readableState = readable;
                applyManageUI();
                updateAlbumStatus();
                empty.setText(readable ? "还没有片段\n拍摄完成后，就能在这里看到水水了"
                        : "暂时打不开相册\n请检查手机存储后点「刷新」");
                CloudSync.kick(ClipsActivity.this);
            });
        });
    }

    private final class Rows extends BaseAdapter {
        @Override public int getCount() { return clips.size(); }
        @Override public Clip getItem(int i) { return clips.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = bar();
                row.setPadding(dp(16), dp(16), dp(16), dp(16));
                row.setBackground(surface(Color.WHITE));
                TextView check = text("✓", 16, Color.WHITE, true);
                check.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(28), dp(28));
                cp.rightMargin = dp(12);
                row.addView(check, cp);
                LinearLayout info = new LinearLayout(ClipsActivity.this);
                info.setOrientation(LinearLayout.VERTICAL);
                info.addView(text("", 16, INK, true));
                TextView size = text("", 14, MUTED, false);
                size.setPadding(0, dp(5), 0, 0);
                info.addView(size);
                row.addView(info, weight());
                row.addView(text("播放  ›", 15, GREEN, true));
            }
            Clip clip = getItem(i);
            TextView check = (TextView) row.getChildAt(0);
            LinearLayout info = (LinearLayout) row.getChildAt(1);
            TextView play = (TextView) row.getChildAt(2);
            ((TextView) info.getChildAt(0)).setText(date.format(new Date(clip.time)));
            ((TextView) info.getChildAt(1)).setText(Formatter.formatFileSize(ClipsActivity.this, clip.bytes));
            boolean on = picked.contains(clip.file.getAbsolutePath());
            if (managing) {
                check.setVisibility(View.VISIBLE);
                check.setBackground(circle(on ? GREEN : PALE, on ? GREEN : 0xffb9cdc7));
                check.setTextColor(on ? Color.WHITE : 0x00000000);
                play.setVisibility(View.GONE);
            } else {
                check.setVisibility(View.GONE);
                play.setVisibility(View.VISIBLE);
            }
            return row;
        }
    }

    private GradientDrawable circle(int fill, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        g.setStroke(dp(1), strokeColor);
        return g;
    }

    private void toggleManage() {
        if (!managing && clips.isEmpty()) { note("还没有片段"); return; }
        managing = !managing;
        picked.clear();
        applyManageUI();
    }

    private void exitManage() {
        if (!managing) return;
        managing = false;
        picked.clear();
        applyManageUI();
    }

    private void applyManageUI() {
        if (manage == null) return;
        manage.setText(managing ? "完成" : "管理");
        boolean canManage = managing || !clips.isEmpty();
        manage.setEnabled(canManage);
        manage.setAlpha(canManage ? 1f : 0.45f);
        selectBar.setVisibility(managing ? View.VISIBLE : View.GONE);
        updateSelectBar();
        rows.notifyDataSetChanged();
    }

    private void updateSelectBar() {
        if (selectBar == null) return;
        int n = picked.size();
        selectAllBtn.setText(n == clips.size() && n > 0 ? "取消全选" : "全选");
        deleteBtn.setText("删除所选 " + n);
        deleteBtn.setSingleLine(true);
        deleteBtn.setEnabled(n > 0);
        deleteBtn.setAlpha(n > 0 ? 1f : 0.45f);
        boolean hasClips = !clips.isEmpty();
        clearAllBtn.setEnabled(hasClips);
        clearAllBtn.setAlpha(hasClips ? 1f : 0.45f);
    }

    private void togglePick(Clip c) {
        String p = c.file.getAbsolutePath();
        if (!picked.remove(p)) picked.add(p);
        rows.notifyDataSetChanged();
        updateSelectBar();
    }

    private void toggleSelectAll() {
        if (picked.size() == clips.size()) {
            picked.clear();
        } else {
            picked.clear();
            for (Clip c : clips) picked.add(c.file.getAbsolutePath());
        }
        rows.notifyDataSetChanged();
        updateSelectBar();
    }

    private ArrayList<Clip> pickedClips() {
        ArrayList<Clip> out = new ArrayList<>();
        for (Clip c : clips) if (picked.contains(c.file.getAbsolutePath())) out.add(c);
        return out;
    }

    private void confirmDeletePicked() {
        final ArrayList<Clip> targets = pickedClips();
        if (targets.isEmpty()) return;
        confirmDeleteList(targets, "删除所选 " + targets.size() + " 段视频？",
                "删除后无法恢复，已另存或已上传云端的副本不受影响。");
    }

    private void confirmClearAll() {
        if (clips.isEmpty()) return;
        confirmDeleteList(new ArrayList<>(clips), "清空全部 " + clips.size() + " 段视频？",
                "删除后无法恢复，已另存或已上传云端的副本不受影响。");
    }

    private void confirmDeleteList(final ArrayList<Clip> targets, String title, String message) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> deleteClips(targets)).show();
    }

    private void deleteClips(final ArrayList<Clip> targets) {
        if (targets.isEmpty()) return;
        managing = false;
        picked.clear();
        clips.removeAll(targets);
        applyManageUI();
        updateAlbumStatus();
        Diag.log("Clips", "delete requested count=" + targets.size());
        final int total = targets.size();
        final AtomicInteger finished = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        for (final Clip c : targets) {
            // Same single-thread executor as exports/scans: deletion never races a pending copy.
            DISK.execute(() -> {
                boolean ok;
                try { ok = c.file.delete(); } catch (SecurityException e) { ok = false; }
                if (!ok && c.file.exists()) failed.incrementAndGet();
                Diag.log("Clips", "delete " + c.file.getName() + " ok=" + ok);
                if (finished.incrementAndGet() == total) {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        int bad = failed.get();
                        note(bad == 0 ? "已删除 " + total + " 段"
                                : "已删除 " + (total - bad) + " 段，" + bad + " 段未能删除");
                        scan();
                    });
                }
            });
        }
    }

    private void open(Clip clip) {
        selected = clip;
        album.setVisibility(View.GONE);
        LinearLayout page = column();
        root.addView(page, MATCH, MATCH);
        LinearLayout nav = bar();
        nav.addView(action("‹  全部片段", GREEN, PALE, this::navigateBack));
        nav.addView(new View(this), gap());
        remove = action("删除", RED, 0xfff8e9e4, this::confirmDelete);
        nav.addView(remove);
        page.addView(nav);
        TextView label = text(date.format(new Date(clip.time)) + "   ·   "
                + Formatter.formatFileSize(this, clip.bytes), 15, INK, true);
        label.setPadding(0, dp(14), 0, dp(14));
        page.addView(label);
        screen = new FrameLayout(this);
        screen.setBackgroundColor(0xff102521);
        page.addView(screen, new LinearLayout.LayoutParams(MATCH, 0, 1));
        save = action("另存为…", Color.WHITE, GREEN, this::pickDestination);
        LinearLayout.LayoutParams button = new LinearLayout.LayoutParams(MATCH, WRAP);
        button.topMargin = dp(16);
        page.addView(save, button);
        updateActions();
        startPlayer();
    }

    private void startPlayer() {
        if (selected == null || player != null) return;
        screen.removeAllViews();
        player = new VideoView(this);
        // VideoView applies the MP4 display matrix set by MediaMuxer.setOrientationHint.
        // Center at the measured aspect ratio, without a second manual rotation.
        screen.addView(player, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        controls = new MediaController(this);
        player.setMediaController(controls);
        player.setOnErrorListener((mp, what, extra) -> {
            Diag.log("Clips", "player error what=" + what + " extra=" + extra + " file=" + selected.file.getName());
            player.setVisibility(View.INVISIBLE);
            TextView error = text("暂时无法播放这段视频\n可另存后尝试用其他播放器打开", 15, Color.WHITE, false);
            error.setGravity(Gravity.CENTER);
            screen.addView(error, MATCH, MATCH);
            return true;
        });
        player.setOnPreparedListener(mp -> {
            if (position > 0) player.seekTo(position);
            if (playOnStart) player.start();
            else controls.show(0);
        });
        player.setOnCompletionListener(mp -> {
            position = 0;
            playOnStart = false;
            controls.show(0);
        });
        player.setVideoPath(selected.file.getAbsolutePath());
    }

    private void releasePlayer() {
        if (player == null) return;
        controls.hide();
        player.stopPlayback();
        screen.removeAllViews();
        player = null;
        controls = null;
    }

    @Override protected void onStart() {
        super.onStart();
        startPlayer();
        CloudSync.kick(this);
        ui.removeCallbacks(cloudTick);
        ui.postDelayed(cloudTick, 500);
    }

    @Override protected void onPause() {
        if (player != null) {
            position = player.getCurrentPosition();
            playOnStart = player.isPlaying();
            player.pause();
        }
        super.onPause();
    }

    @Override protected void onStop() {
        ui.removeCallbacks(cloudTick);
        releasePlayer();
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putSerializable("export", pendingExport);
        if (selected != null) state.putSerializable("selected", selected.file);
        state.putInt("position", position);
        state.putBoolean("playing", playOnStart);
    }

    @Override public void onBackPressed() { navigateBack(); }

    private void navigateBack() {
        if (selected == null) {
            if (managing) { exitManage(); return; }
            finish();
            return;
        }
        releasePlayer();
        selected = null;
        position = 0;
        playOnStart = true;
        root.removeViewAt(1);
        album.setVisibility(View.VISIBLE);
    }

    private void updateActions() {
        if (selected == null) return;
        save.setText(copying ? "正在另存…" : "另存为…");
        save.setEnabled(!copying);
        remove.setEnabled(!copying);
        remove.setAlpha(copying ? 0.5f : 1f);
    }

    private void pickDestination() {
        pendingExport = selected.file;
        Intent pick = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("video/mp4")
                .putExtra(Intent.EXTRA_TITLE, pendingExport.getName().replace(".part",".mp4"));
        try {
            startActivityForResult(pick, EXPORT);
        } catch (ActivityNotFoundException | SecurityException e) {
            pendingExport = null;
            note("无法打开系统文件选择器，请检查手机的文件管理应用");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != EXPORT) return;
        File source = pendingExport;
        pendingExport = null;
        if (result != RESULT_OK) return;
        Uri target = data == null ? null : data.getData();
        if (source == null || target == null || !"content".equals(target.getScheme())) {
            note("未能打开保存位置，请重新选择");
            return;
        }
        copying = true;
        updateActions();
        DISK.execute(() -> {
            boolean success = false;
            try (FileInputStream in = new FileInputStream(source);
                 OutputStream out = getContentResolver().openOutputStream(target, "w")) {
                if (out == null) throw new IOException("无法创建文件");
                byte[] buffer = new byte[65536];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                out.flush();
                success = true;
            } catch (IOException | RuntimeException e) { success = false; }
            final boolean done = success;
            runOnUiThread(() -> {
                copying = false;
                if (!isFinishing() && !isDestroyed()) updateActions();
                note(done ? "已另存到所选位置" : "另存失败，请检查可用空间或换一个保存位置");
            });
        });
    }

    private void confirmDelete() {
        Clip clip = selected;
        new AlertDialog.Builder(this).setTitle("删除这段视频？")
                .setMessage(date.format(new Date(clip.time)) + "\n删除后无法恢复，已另存的副本会保留。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (dialog, which) -> {
                    navigateBack();
                    clips.remove(clip);
                    rows.notifyDataSetChanged();
                    DISK.execute(() -> {
                        boolean deleted;
                        try { deleted = clip.file.delete(); }
                        catch (SecurityException e) { deleted = false; }
                        if (!deleted) runOnUiThread(() -> note("未能删除，请刷新后重试"));
                    });
                    scan();
                }).show();
    }

    private void note(String message) {
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
    }

    private String diagReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("水水碗边相机 0.8.1 · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(") · ")
                .append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("现在 ").append(date.format(new Date())).append('\n');
        for (File dir : ClipFiles.locations(this)) {
            sb.append("目录 ").append(dir.getAbsolutePath()).append('\n');
            File[] files = dir.listFiles();
            if (files == null) {
                sb.append(dir.exists() ? "  [无法读取]\n" : "  (未创建)\n");
                continue;
            }
            int n = 0;
            for (File f : files) {
                if (!f.getName().startsWith("Shui_")) continue;
                sb.append("  ").append(f.getName()).append("  ").append(f.length()).append(" 字节\n");
                if (++n >= 30) { sb.append("  ...\n"); break; }
            }
            if (n == 0) sb.append("  (无片段文件)  可用 ")
                    .append(Formatter.formatFileSize(this, dir.getUsableSpace())).append('\n');
        }
        sb.append("---- 日志 ----\n").append(Diag.dump());
        return sb.toString();
    }

    private void updateAlbumStatus() {
        if (!loaded || status == null) return;
        String base = readableState ? clips.size() + " 段" : "无法读取本机存储";
        String cloud = CloudSync.shortStatus(this);
        String line = cloud == null ? base + "  ·  卸载应用前，请先另存喜欢的片段" : base + "  ·  " + cloud;
        if (!line.contentEquals(status.getText())) status.setText(line);
    }

    private void saveCloud(EditText url, EditText token, CheckBox wifi) {
        CloudSync.saveConfig(this, url.getText().toString(), token.getText().toString(), wifi.isChecked());
        CloudSync.init(getApplicationContext());
        updateAlbumStatus();
        note(CloudSync.isConfigured(this) ? "云同步设置已保存" : "请填写服务器地址和上传口令");
    }

    private void showCloud() {
        final LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));
        final TextView state = text(CloudSync.isConfigured(this)
                ? "当前状态：" + CloudSync.detailStatus(this)
                : "填写服务器地址和上传口令后，新保存的片段会自动上传（可限制仅 Wi-Fi）。", 13, MUTED, false);
        state.setPadding(0, 0, 0, dp(8));
        box.addView(state);
        final EditText url = new EditText(this);
        url.setHint("服务器地址，例如 http://1.2.3.4:18080");
        url.setText(CloudSync.serverUrl(this));
        url.setSingleLine(true);
        url.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        url.setTextSize(15);
        box.addView(url);
        final EditText token = new EditText(this);
        token.setHint("上传口令");
        token.setText(CloudSync.uploadToken(this));
        token.setSingleLine(true);
        token.setInputType(InputType.TYPE_CLASS_TEXT);
        token.setTextSize(15);
        box.addView(token);
        final CheckBox wifi = new CheckBox(this);
        wifi.setText("仅 Wi-Fi 时上传");
        wifi.setTextSize(15);
        wifi.setTextColor(INK);
        wifi.setChecked(CloudSync.wifiOnly(this));
        box.addView(wifi);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("云同步")
                .setView(box)
                .setPositiveButton("保存并同步", null)
                .setNeutralButton("立即同步", null)
                .setNegativeButton("关闭", null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            saveCloud(url, token, wifi);
            dialog.dismiss();
        });
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            saveCloud(url, token, wifi);
            CloudSync.kick(this);
            updateAlbumStatus();
            dialog.dismiss();
        });
    }

    private void showDiag() {
        final String report = diagReport();
        Diag.log("Clips", "diag viewed");
        TextView view = text(report, 12, INK, false);
        view.setTypeface(Typeface.MONOSPACE);
        view.setTextSize(11);
        view.setTextIsSelectable(true);
        int pad = dp(12);
        view.setPadding(pad, pad, pad, pad);
        view.setBackgroundColor(Color.WHITE);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(view);
        new AlertDialog.Builder(this)
                .setTitle("诊断信息")
                .setView(scroll)
                .setPositiveButton("复制", (d, w) -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("水水相机诊断", report));
                    note("已复制，可粘贴到聊天里发送");
                })
                .setNeutralButton("清空", (d, w) -> {
                    Diag.clear();
                    note("诊断日志已清空");
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, WRAP, 1); }
    // A bare View with WRAP height expands to the full AT_MOST height inside a
    // horizontal LinearLayout, which collapsed everything below the nav bar.
    private LinearLayout.LayoutParams gap() { return new LinearLayout.LayoutParams(0, 1, 1); }
    private LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(14), dp(18), dp(16));
        return box;
    }
    private LinearLayout bar() {
        LinearLayout box = new LinearLayout(this);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }
    private RippleDrawable surface(int color) {
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(color);
        fill.setCornerRadius(dp(16));
        return new RippleDrawable(ColorStateList.valueOf(0x25197564), fill, null);
    }
    private TextView text(String title, int sp, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(title);
        v.setTextColor(color);
        v.setTextSize(sp);
        if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return v;
    }
    private TextView action(String title, int color, int fill, Runnable onClick) {
        TextView v = text(title, 15, color, true);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(48));
        v.setPadding(dp(16), dp(8), dp(16), dp(8));
        v.setBackground(surface(fill));
        v.setFocusable(true);
        v.setOnClickListener(view -> onClick.run());
        return v;
    }
}
