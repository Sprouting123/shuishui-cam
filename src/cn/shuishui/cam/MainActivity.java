package cn.shuishui.cam;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import java.util.Locale;

/** UI for the camera. The camera, recorder and motion trigger live in WatchService so watch
 * mode keeps running while the screen is off or the app is in the background. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final int INK=0xff153e38, TEAL=0xff197564, PALE=0xffe3eee8,
            SUB=0xff526b65, RED=0xff9d402e, PAPER=0xfff8f7f2, WHITE=0xffffffff;
    private static final int MATCH=-1, WRAP=-2;
    private static final String[] SPECS={"灵敏","标准","抗干扰"};
    private static final float[] THRESHOLDS={30f,45f,60f};   // cat confidence percent
    private final Handler main=new Handler(Looper.getMainLooper());
    private SurfaceView preview;
    private FrameLayout panel;
    private TextView status, detail, startBtn, manual, light, intro, album, sensitivity, numeric, flicker;
    private TextView watchMode,fullMode;
    private boolean continuous, dimmed, flickerOn;
    private int videoWidth=9, videoHeight=16, setting;
    private static void display(TextView view,String s) {
        if (!s.contentEquals(view.getText())) view.setText(s);
    }

    private int dp(int v){ return Math.round(v*getResources().getDisplayMetrics().density); }
    private TextView label(String s,int sp,int color,boolean bold) {
        TextView t=new TextView(this);
        t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        return t;
    }
    private GradientDrawable back(int color,int radius) {
        GradientDrawable g=new GradientDrawable();
        g.setColor(color);g.setCornerRadius(dp(radius));return g;
    }
    private TextView control(String text,int fg,int bg,Runnable action) {
        TextView t=label(text,15,fg,true);
        t.setGravity(Gravity.CENTER);t.setMinHeight(dp(46));t.setMinWidth(dp(48));
        t.setPadding(dp(10),dp(6),dp(10),dp(6));
        t.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3091bead),back(bg,15),null));
        t.setOnClickListener(v -> action.run());t.setFocusable(true);
        return t;
    }
    private LinearLayout row() {
        LinearLayout r=new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);return r;
    }
    private LinearLayout.LayoutParams flex(float w) {
        return new LinearLayout.LayoutParams(0,WRAP,w);
    }
    private TextView compact(TextView t) {
        t.setTextSize(14);
        t.setSingleLine(true);
        t.setPadding(dp(6),dp(6),dp(6),dp(6));
        return t;
    }
    private void controls() {
        boolean active=WatchService.running, busy=WatchService.closing;
        boolean idle=!active, run=WatchService.ready&&!busy;
        watchMode.setEnabled(idle);fullMode.setEnabled(idle);
        manual.setEnabled(run&&!continuous);manual.setAlpha(run&&!continuous?1:.45f);
        sensitivity.setEnabled(!continuous&&!busy);sensitivity.setAlpha(continuous?.45f:1);
        light.setEnabled(run);light.setAlpha(run?1:.45f);
        flicker.setEnabled(idle);flicker.setAlpha(idle?1f:.55f);
        startBtn.setEnabled(!busy);
        album.setEnabled(!busy);
        String busyText=WatchService.closingSaves?"正在保存…":"正在停止…";
        display(startBtn,busy?busyText:idle?(continuous?"开始录像":"开始值守"):(continuous?"停止并保存":"停止值守"));
        display(album,idle?"我的片段":(continuous?"保存并回放":"停止并回放"));
    }
    private void chooseMode(boolean full) {
        if (WatchService.running) return;
        continuous=full;
        watchMode.setBackground(back(full?PALE:INK,14));
        watchMode.setTextColor(full?INK:WHITE);
        fullMode.setBackground(back(full?INK:PALE,14));
        fullMode.setTextColor(full?WHITE:INK);
        watchMode.setSelected(!full);fullMode.setSelected(full);
        refresh();
    }
    private void changeSensitivity(){
        setting=(setting+1)%SPECS.length;
        getPreferences(0).edit().putInt("sensitivity",setting).apply();
        setThreshold();
    }
    private void setThreshold() {
        sensitivity.setText(SPECS[setting]+"  ▾");
        sensitivity.setContentDescription("切换猫识别灵敏度，当前"+SPECS[setting]);
        WatchService.setThreshold(THRESHOLDS[setting]);
    }
    private void applyFlicker() {
        flicker.setText("50Hz 防频闪");
        flicker.setTextColor(flickerOn?WHITE:INK);
        flicker.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3091bead),
                back(flickerOn?INK:PALE,15),null));
        flicker.setContentDescription("50Hz 防频闪，当前"+(flickerOn?"已开启":"已关闭"));
        WatchService.setAntibanding50(flickerOn);
    }
    private void toggleFlicker() {
        if (WatchService.running) return;
        flickerOn=!flickerOn;
        getPreferences(0).edit().putBoolean("antibanding50",flickerOn).apply();
        applyFlicker();
        Diag.log("Main","antibanding50="+flickerOn);
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Diag.init(getApplicationContext());
        CloudSync.init(getApplicationContext());
        Diag.log("Main","open 0.10 android="+Build.VERSION.RELEASE+" api="+Build.VERSION.SDK_INT
                +" device="+Build.MANUFACTURER+" "+Build.MODEL+" hwAccel="
                +((getApplicationInfo().flags & ApplicationInfo.FLAG_HARDWARE_ACCELERATED)!=0));
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAPER);
        root.setPadding(dp(16),dp(6),dp(16),dp(12));
        LinearLayout header=row();
        header.addView(label("水水碗边相机  0.10",19,INK,true),flex(1));
        album=control("我的片段",TEAL,PALE,() -> {
            if(WatchService.running) WatchService.stop(this,true,true);
            else goAlbum();
        });
        header.addView(album);
        root.addView(header,MATCH,dp(56));
        LinearLayout modes=row();
        watchMode=control("识猫值守",WHITE,INK,()->chooseMode(false));
        fullMode=control("连续录像",INK,PALE,()->chooseMode(true));
        modes.addView(watchMode,flex(1));modes.addView(new View(this),dp(8),1);
        modes.addView(fullMode,flex(1));root.addView(modes);
        root.addView(new View(this),1,dp(9));
        panel=new FrameLayout(this);
        panel.setBackgroundColor(0xff102e2c);
        preview=new SurfaceView(this);
        preview.getHolder().addCallback(this);
        panel.addView(preview,new FrameLayout.LayoutParams(MATCH,MATCH,Gravity.CENTER));
        panel.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->resizePreview());
        intro=label("",16,WHITE,true);
        intro.setBackgroundColor(0xff102e2c);
        intro.setGravity(Gravity.CENTER);
        intro.setPadding(dp(20),dp(12),dp(20),dp(12));
        intro.setLineSpacing(dp(6),1);
        intro.setCompoundDrawablesWithIntrinsicBounds(0,R.drawable.bowl,0,0);
        intro.setCompoundDrawablePadding(dp(16));
        panel.addView(intro,MATCH,MATCH);
        root.addView(panel,new LinearLayout.LayoutParams(MATCH,0,1));
        LinearLayout info=row();
        status=label("未启动",17,INK,true);info.addView(status,flex(1));
        numeric=label("",13,SUB,false);numeric.setGravity(Gravity.END);info.addView(numeric,dp(104),WRAP);
        root.addView(info,MATCH,dp(38));
        detail=label("",13,SUB,false); detail.setGravity(Gravity.CENTER_VERTICAL);
        detail.setMinLines(2);detail.setPadding(0,dp(5),0,dp(5));root.addView(detail);
        LinearLayout opts=row();
        sensitivity=compact(control("",INK,PALE,this::changeSensitivity));
        android.content.SharedPreferences prefs=getPreferences(0);
        setting=prefs.getInt("sensitivity",1);
        if(!prefs.getBoolean("cat_sensitivity_v1",false)){
            // 0.8 switches the dial from motion percentage to cat confidence; start at standard once.
            setting=1;
            prefs.edit().putInt("sensitivity",setting).putBoolean("cat_sensitivity_v1",true).apply();
        }
        if(setting<0||setting>2)setting=1;
        setThreshold();
        opts.addView(sensitivity,flex(0.75f));
        opts.addView(new View(this),dp(8),1);
        flickerOn=prefs.getBoolean("antibanding50",true);
        flicker=compact(control("50Hz 防频闪",INK,PALE,this::toggleFlicker));
        applyFlicker();
        opts.addView(flicker,flex(1.35f));
        opts.addView(new View(this),dp(8),1);
        light=compact(control("调暗屏幕",INK,PALE,()->dim(!dimmed)));
        opts.addView(light,flex(0.95f));
        opts.addView(new View(this),dp(8),1);
        manual=compact(control("手动留片",INK,PALE,()->{
            Diag.log("Main","manual tap ready="+WatchService.ready);
            if (WatchService.ready && !continuous) WatchService.manual(MainActivity.this);
        }));
        opts.addView(manual,flex(0.95f));root.addView(opts);
        root.addView(new View(this),1,dp(9));
        startBtn=control("开始值守",WHITE,TEAL,()->{
            if(WatchService.running) WatchService.stop(MainActivity.this,true,false);
            else requestStart();
        });
        startBtn.setTextSize(17);
        root.addView(startBtn,MATCH,dp(52));
        setContentView(root);
        chooseMode(false);
    }
    private void resizePreview() {
        int pw=panel.getWidth(),ph=panel.getHeight();
        if (pw<=0||ph<=0)return;
        float scale=Math.min((float)pw/videoWidth,(float)ph/videoHeight);
        int w=Math.round(scale*videoWidth),h=Math.round(scale*videoHeight);
        ViewGroup.LayoutParams old=preview.getLayoutParams();
        if (old.width!=w || old.height!=h)
            preview.setLayoutParams(new FrameLayout.LayoutParams(w,h,Gravity.CENTER));
    }
    private void dim(boolean on) {
        dimmed=on;
        WindowManager.LayoutParams attrs=getWindow().getAttributes();
        attrs.screenBrightness=on?.035f:WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(attrs);
        light.setText(on?"恢复亮度":"调暗屏幕");
    }
    private void goAlbum(){startActivity(new Intent(this,ClipsActivity.class));}
    private boolean granted(String permission) {
        return checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED;
    }
    private void requestStart() {
        boolean camera=granted(Manifest.permission.CAMERA);
        boolean mic=granted(Manifest.permission.RECORD_AUDIO);
        if (!camera||!mic) {
            ArrayList<String> ask=new ArrayList<>();
            if(!camera)ask.add(Manifest.permission.CAMERA);
            if(!mic)ask.add(Manifest.permission.RECORD_AUDIO);
            requestPermissions(ask.toArray(new String[0]),1);
        } else beginService();
    }
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] results) {
        super.onRequestPermissionsResult(code,p,results);
        if(code!=1)return;
        if(!granted(Manifest.permission.CAMERA)) {
            Diag.log("Main","camera permission denied");
            Toast.makeText(this,"请在手机设置中允许本应用使用相机后重试。",Toast.LENGTH_LONG).show();
            return;
        }
        if(!granted(Manifest.permission.RECORD_AUDIO)) {
            Diag.log("Main","microphone permission denied");
            Toast.makeText(this,"请在手机设置中允许本应用使用麦克风，才能录制带声音的视频。",Toast.LENGTH_LONG).show();
            return;
        }
        beginService();
    }
    private void beginService() {
        Diag.log("Main","start service mode="+(continuous?"continuous":"watch"));
        if (preview.getHolder().getSurface().isValid()) WatchService.previewAvailable(preview);
        WatchService.start(this, continuous);
        refresh();
    }
    @Override protected void onResume(){
        super.onResume();
        if (preview.getHolder().getSurface().isValid()) WatchService.previewAvailable(preview);
        CloudSync.kick(this);
        CloudSync.reportStatus(this);
        main.removeCallbacks(tick);
        main.post(tick);
    }
    @Override protected void onPause(){
        main.removeCallbacks(tick);
        super.onPause();
    }
    @Override protected void onStop(){
        // The service keeps recording; drop the preview so the camera can switch to the
        // YUV motion stream while the screen is off or the app is in the background.
        WatchService.previewUnavailable();
        super.onStop();
    }
    @Override public void surfaceCreated(SurfaceHolder h){WatchService.previewAvailable(preview);}
    @Override public void surfaceChanged(SurfaceHolder h,int format,int w,int height){WatchService.previewAvailable(preview);}
    @Override public void surfaceDestroyed(SurfaceHolder h){WatchService.previewUnavailable();}
    private final Runnable tick=new Runnable(){
        @Override public void run(){
            if (WatchService.running && !WatchService.previewAttached
                    && preview.getHolder().getSurface().isValid()) {
                WatchService.previewAvailable(preview);
            }
            refresh();
            main.postDelayed(this,500);
        }
    };
    private void refresh() {
        boolean active=WatchService.running, busy=WatchService.closing;
        controls();
        if (!active) {
            if (dimmed) dim(false);
            intro.setVisibility(View.VISIBLE);
            display(intro,"竖放手机，后摄对准水碗\n给水水走来的方向留点空间");
            String notice=WatchService.notice;
            int saved=WatchService.saved;
            boolean quietStop=notice!=null && notice.startsWith("本次没有识别到猫");
            status.setTextColor(notice==null||quietStop?INK:RED);
            display(status,notice!=null?(quietStop?"已停止":"拍摄已停止"):saved>0?"保存完成":"准备拍摄");
            display(numeric,saved==0?"仅存本机":"本次已存 "+saved+" 段");
            display(detail,notice!=null?notice:(saved>0?"本次已存 "+saved+" 段。点「我的片段」回放或另存。":
                    (continuous?"从开始录到停止，单段上限 1 GB。\n含声音视频，可息屏录像，通知栏可停止。":
                    "识别到猫才录制  ·  预录约 12 秒  ·  猫离开后再录 15 秒\n含声音视频，可息屏值守，通知栏可停止。")));
            return;
        }
        int vw=WatchService.videoWidth, vh=WatchService.videoHeight;
        if (vw!=videoWidth || vh!=videoHeight) { videoWidth=vw; videoHeight=vh; resizePreview(); }
        boolean saving=WatchService.closingSaves;
        if (WatchService.previewAttached) {
            intro.setVisibility(View.GONE);
        } else {
            intro.setVisibility(View.VISIBLE);
            display(intro,busy?(saving?"正在保存…":"正在停止…"):"正在打开后置相机…");
        }
        if (busy) {
            status.setTextColor(INK);
            display(status,saving?"正在检查视频…":"正在停止…");
            display(numeric,"");
            display(detail,vw+" × "+vh+"  ·  有声  ·  "+(saving?"正在保存片段，请稍候":"正在停止值守"));
            return;
        }
        long now=SystemClock.elapsedRealtime();
        long elapsed=WatchService.firstFrameAt==0?0:now-WatchService.firstFrameAt;
        long pre=Math.min(Trigger.PRE_SECONDS,elapsed/1000);
        boolean trig=WatchService.active;
        int color=(WatchService.continuous||trig)?RED:INK;
        if(status.getCurrentTextColor()!=color)status.setTextColor(color);
        String info;
        if (WatchService.continuous) {
            display(status,"连续录像中");
            display(numeric,String.format(Locale.CHINA,"%02d:%02d",elapsed/60000,elapsed/1000%60));
            info="点停止后保存为一段，单段上限 1 GB。";
        } else {
            display(numeric,"已保存 "+WatchService.saved+" 段");
            if (trig) {
                long tail=WatchService.tailLeftMs;
                display(status,WatchService.writing?"正在录制  ·  "+((tail+999)/1000)+" 秒":"等待视频帧…");
                info=WatchService.writing?"识别到猫时持续录制，猫离开 15 秒后自动保存。":"识别到猫，正在等待可写入的视频。";
            } else if (WatchService.writing) {
                display(status,"正在检查视频…");info="确认文件可读取后会更新片段数。";
            } else {
                display(status,pre<Trigger.PRE_SECONDS?"预录中  "+pre+" / "+Trigger.PRE_SECONDS+" 秒":"等待水水出现");
                info=WatchService.saved==0?"没有识别到猫时停止不会保存片段。":"点「停止并回放」查看已存视频。";
            }
        }
        display(detail,vw+" × "+vh+"  ·  有声  ·  可息屏值守\n"+info);
    }
}
