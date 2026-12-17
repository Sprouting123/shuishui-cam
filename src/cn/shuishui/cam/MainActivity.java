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
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.util.ArrayList;
import java.util.Locale;

public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final int INK=0xff153e38, TEAL=0xff197564, PALE=0xffe3eee8,
            SUB=0xff526b65, RED=0xff9d402e, PAPER=0xfff8f7f2, WHITE=0xffffffff;
    private static final int MATCH=-1, WRAP=-2;
    private static final String[] SPECS={"灵敏","标准","抗干扰"};
    private static final float[] THRESHOLDS={.6f,1.5f,3f};
    private final Trigger trigger=new Trigger();
    private final Handler main=new Handler(Looper.getMainLooper());
    private CameraPipe pipe;
    private SurfaceView preview;
    private FrameLayout panel;
    private TextView status, detail, startBtn, manual, light, intro, album, sensitivity, numeric;
    private TextView watchMode,fullMode;
    private boolean continuous, connecting, writing, explicitStop;
    private int bufferWidth,bufferHeight;
    private boolean visible, pending, ready, dimmed, closing, openAlbum;
    private int saved, setting, videoWidth=9, videoHeight=16;
    private long opened, firstFrame, lastChecked, lastStorage;
    private String notice, lastSave;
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
    private void controls() {
        boolean idle=pipe==null, run=ready&&!closing;
        watchMode.setEnabled(idle);fullMode.setEnabled(idle);
        manual.setEnabled(run&&!continuous);manual.setAlpha(run&&!continuous?1:.45f);
        sensitivity.setEnabled(!continuous&&!closing);sensitivity.setAlpha(continuous?.45f:1);
        light.setEnabled(run);light.setAlpha(run?1:.45f);
        startBtn.setEnabled(!closing);
        album.setEnabled(!closing);
        display(startBtn,closing?"正在保存…":idle?(continuous?"开始录像":"开始值守"):"停止并保存");
        display(album,idle?"我的片段":"保存并回放");
    }
    private void chooseMode(boolean full) {
        if (pipe!=null) return;
        continuous=full;
        watchMode.setBackground(back(full?PALE:INK,14));
        watchMode.setTextColor(full?INK:WHITE);
        fullMode.setBackground(back(full?INK:PALE,14));
        fullMode.setTextColor(full?WHITE:INK);
        watchMode.setSelected(!full);fullMode.setSelected(full);
        if (notice==null) lastSave=null;
        idle();
    }
    private void changeSensitivity(){
        setting=(setting+1)%SPECS.length;
        getPreferences(0).edit().putInt("sensitivity",setting).apply();
        setThreshold();
    }
    private void setThreshold() {
        sensitivity.setText(SPECS[setting]+"  ▾");
        sensitivity.setContentDescription("切换灵敏度，当前"+SPECS[setting]);
        trigger.threshold=THRESHOLDS[setting];
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        Diag.init(getApplicationContext());
        CloudSync.init(getApplicationContext());
        Diag.log("Main","open 0.5 android="+Build.VERSION.RELEASE+" api="+Build.VERSION.SDK_INT
                +" device="+Build.MANUFACTURER+" "+Build.MODEL+" hwAccel="
                +((getApplicationInfo().flags & ApplicationInfo.FLAG_HARDWARE_ACCELERATED)!=0));
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAPER);
        root.setPadding(dp(16),dp(6),dp(16),dp(12));
        LinearLayout header=row();
        header.addView(label("水水碗边相机  0.5",19,INK,true),flex(1));
        album=control("我的片段",TEAL,PALE,() -> {
            if(pipe==null) goAlbum();
            else {openAlbum=true;explicitStop=true;stop(null);}
        });
        header.addView(album);
        root.addView(header,MATCH,dp(56));
        LinearLayout modes=row();
        watchMode=control("移动值守",WHITE,INK,()->chooseMode(false));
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
        sensitivity=control("",INK,PALE,this::changeSensitivity);
        setting=getPreferences(0).getInt("sensitivity",1);
        if(setting<0||setting>2)setting=1;
        setThreshold();
        opts.addView(sensitivity,flex(1));
        opts.addView(new View(this),dp(8),1);
        light=control("调暗屏幕",INK,PALE,()->dim(!dimmed));
        opts.addView(light,flex(1.2f));
        opts.addView(new View(this),dp(8),1);
        manual=control("手动留片",INK,PALE,()->{
            Diag.log("Main","manual tap ready="+ready+" continuous="+continuous);
            if(ready&&!continuous) {apply(trigger.sample(SystemClock.elapsedRealtime(),0,true));refresh();}
        });
        opts.addView(manual,flex(1.2f));root.addView(opts);
        root.addView(new View(this),1,dp(9));
        startBtn=control("开始值守",WHITE,TEAL,()->{
            if(pipe!=null) {explicitStop=true;stop(null);} else requestStart();
        });
        startBtn.setTextSize(17);
        root.addView(startBtn,MATCH,dp(52));
        setContentView(root);
        chooseMode(false);
    }
    private void idle() {
        controls();
        intro.setVisibility(View.VISIBLE);
        intro.setText("竖放手机，后摄对准水碗\n给水水走来的方向留点空间");
        status.setText(notice!=null?"拍摄已停止":lastSave==null?"准备拍摄":"保存完成");
        status.setTextColor(notice==null?INK:RED);
        numeric.setText(saved==0?"仅存本机":"本次已存 "+saved+" 段");
        detail.setText(notice!=null?notice:(lastSave==null?(continuous?
                "从开始录到停止，单段上限 1 GB。\n含声音视频，锁屏或离开本页会停止。":
                "移动触发  ·  预录约 12 秒  ·  静止后再录 15 秒\n含声音视频，保持应用在前台，锁屏将停止。"):
                lastSave+"。点「我的片段」回放或另存。"));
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
        } else {pending=true;tryOpen();}
    }
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] results) {
        super.onRequestPermissionsResult(code,p,results);
        if(code!=1)return;
        if(!granted(Manifest.permission.CAMERA)) {
            notice="请在手机设置中允许本应用使用相机后重试。";idle();return;
        }
        if(!granted(Manifest.permission.RECORD_AUDIO)) {
            notice="请在手机设置中允许本应用使用麦克风，才能录制带声音的视频。";idle();return;
        }
        pending=true;tryOpen();
    }
    @Override protected void onResume(){super.onResume();visible=true;tryOpen();CloudSync.kick(this);}
    @Override protected void onPause(){
        Diag.log("Main","pause pipe="+(pipe!=null));
        visible=false;pending=false;openAlbum=false;
        if(pipe!=null)stop(null);
        super.onPause();
    }
    private void tryOpen() {
        if (!pending||!visible||pipe!=null||!preview.getHolder().getSurface().isValid())return;
        pending=false;
        if(!ClipFiles.enoughSpace(this)){notice="可用空间不足，请先保留至少 512 MB 空间。";idle();return;}
        notice=null;lastSave=null;saved=0;
        trigger.reset();ready=closing=writing=explicitStop=connecting=false;
        firstFrame=lastChecked=bufferWidth=bufferHeight=0;
        opened=lastStorage=SystemClock.elapsedRealtime();
        final int displayDegrees=getWindowManager().getDefaultDisplay().getRotation()*90;
        Diag.log("Main","start mode="+(continuous?"continuous":"watch")+" displayDegrees="+displayDegrees);
        pipe=new CameraPipe(this,new CameraPipe.Events() {
            public void configurePreview(int w,int h,int rotation){Diag.log("Main","configurePreview "+w+"x"+h+" rot="+rotation);main.post(()->{
                if (closing||pipe==null)return;
                boolean portrait=rotation==90||rotation==270;
                videoWidth=portrait?h:w;videoHeight=portrait?w:h;resizePreview();
                bufferWidth=w;bufferHeight=h;
                preview.getHolder().setFixedSize(w,h);
                connectWhenReady();
            });}
            public void ready(){Diag.log("Main","camera ready");main.post(()->{
                if (closing||pipe==null)return;
                ready=true;intro.setVisibility(View.GONE);
                if(continuous) firstFrame=SystemClock.elapsedRealtime();
                controls();refresh();
            });}
            public void motion(float score) { main.post(()->checkMotion(score)); }
            public void writing() { Diag.log("Main","writing");main.post(()->{
                if (ready && !closing) {writing=true;refresh();}
            });}
            public void failed(String msg){Diag.log("Main","failed: "+msg);main.post(()->{
                if (notice==null)notice=msg;if(pipe!=null)stop(notice);else idle();
            });}
            public void saved(String name){Diag.log("Main","saved: "+name);main.post(()->{
                saved++;writing=false;lastSave="本次已存 "+saved+" 段";
                CloudSync.onClipSaved(MainActivity.this,new File(name));
                if(!closing&&pipe!=null)refresh();
            });}
            public void closed(){main.post(()->{
                main.removeCallbacks(tick);
                ready=false;closing=false;pipe=null;
                Diag.log("Main","closed saved="+saved+" explicitStop="+explicitStop+" notice="+notice+" openAlbum="+openAlbum);
                if(explicitStop&&saved==0&&notice==null)notice="没有可保存的视频帧。请用连续录像试拍 5 秒后再停。";
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                if(dimmed)dim(false);
                idle();
                if(openAlbum&&visible&&notice==null&&saved>0)goAlbum();
                openAlbum=false;
            });}
        },continuous);
        controls();
        intro.setText("正在打开后置相机…");
        status.setTextColor(INK);status.setText("连接中");numeric.setText("");
        detail.setText("正在准备录像，请稍候。");
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        pipe.prepare(displayDegrees);
        main.postDelayed(tick,1000);
    }
    private void connectWhenReady() {
        if (pipe==null||closing||connecting||bufferWidth==0)return;
        SurfaceHolder h=preview.getHolder();
        if(h.getSurface().isValid()&&h.getSurfaceFrame().width()==bufferWidth&&
                h.getSurfaceFrame().height()==bufferHeight) {
            connecting=true;
            pipe.open(h.getSurface());
        }
    }
    private void stop(String reason) {
        Diag.log("Main","stop reason="+reason+" explicit="+explicitStop+" closing="+closing+" pipe="+(pipe!=null));
        if (reason!=null)notice=reason;
        pending=false;
        if (pipe==null||closing)return;
        closing=true;ready=false;
        main.removeCallbacks(tick);
        if(dimmed)dim(false);
        controls();
        status.setText("正在检查视频…");
        pipe.close(explicitStop);
    }
    private void apply(Trigger.Action a) {
        if (pipe!=null){if(a==Trigger.Action.START)writing=false;pipe.mark(a);}
    }
    private final Runnable tick=new Runnable(){
        @Override public void run(){
            if (closing||pipe==null)return;
            long now=SystemClock.elapsedRealtime();
            if ((!continuous||!ready)&&now-(lastChecked>0?lastChecked:opened)>15000) {
                stop(ready?"无法读取移动检测画面，请试连续录像。":"相机未能启动，请重试或切换拍摄模式。");return;
            }
            if(now-lastStorage>8000) {
                lastStorage=now;
                if(!ClipFiles.enoughSpace(MainActivity.this)){stop("可用空间不足 512 MB，已停止拍摄。");return;}
                if(Build.VERSION.SDK_INT>=29 &&
                        getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_SEVERE) {
                    stop("系统提示手机过热，请等设备降温再继续。");return;
                }
            }
            if(ready)refresh();
            main.postDelayed(this,1000);
        }
    };
    private void refresh() {
        long now=SystemClock.elapsedRealtime();
        long elapsed=firstFrame==0?0:now-firstFrame;
        long pre=Math.min(Trigger.PRE_SECONDS,elapsed/1000);
        int color=(continuous||trigger.active())?RED:INK;
        if(status.getCurrentTextColor()!=color)status.setTextColor(color);
        String info;
        if(continuous){
            display(status,"连续录像中");
            display(numeric,String.format(Locale.CHINA,"%02d:%02d",elapsed/60000,elapsed/1000%60));
            info="点停止后保存为一段，单段上限 1 GB。";
        } else {
            display(numeric,"已保存 "+saved+" 段");
            if(trigger.active()){
                display(status,writing?"正在录制  ·  "+((trigger.tailLeft(now)+999)/1000)+" 秒":"等待视频帧…");
                info=writing?"静止 15 秒自动保存，移动会重置倒计时。":"已触发，正在等待可写入的视频。";
            } else if(writing){
                display(status,"正在检查视频…");info="确认文件可读取后会更新片段数。";
            } else {
                display(status,pre<Trigger.PRE_SECONDS?"预录中  "+pre+" / "+Trigger.PRE_SECONDS+" 秒":"等待水水出现");
                info=saved==0?"若尚未触发，手动停止会保留最近约 12 秒。":"点「保存并回放」查看已存视频。";
            }
        }
        display(detail,videoWidth+" × "+videoHeight+"  ·  有声  ·  请保持前台运行\n"+info);
    }
    @Override public void surfaceCreated(SurfaceHolder h){tryOpen();}
    @Override public void surfaceChanged(SurfaceHolder h,int format,int w,int height){connectWhenReady();}
    @Override public void surfaceDestroyed(SurfaceHolder h){stop(null);}
    private void checkMotion(float score) {
        long now=SystemClock.elapsedRealtime();
        if(!ready||closing||continuous)return;
        lastChecked=now;
        if(firstFrame==0)firstFrame=now;
        if (now-firstFrame>=2000||trigger.active()) {
            Trigger.Action a=trigger.sample(now,score,false);
            if (a!=Trigger.Action.NONE) {Diag.log("Main","trigger "+a+" score="+String.format(Locale.US,"%.2f",score));apply(a);refresh();}
        }
    }
}
