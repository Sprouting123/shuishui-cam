package cn.shuishui.cam;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.PixelCopy;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/** Two Camera2 PRIV streams. The SurfaceView owns the preview Surface. */
final class CameraPipe {
    interface Events {
        void configurePreview(int w, int h, int rotation);
        void ready();
        void motion(float score);
        void writing();
        void failed(String message);
        void saved(String path);
        void closed();
    }
    private final Context context;
    private final Events events;
    private final HandlerThread thread = new HandlerThread("Shui-Camera");
    private final Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CameraCharacteristics info;
    private Surface preview, video;
    private ClipRecorder recorder;
    private DirectRecorder direct;
    private final boolean continuous;
    private String cameraId;
    private Size size;
    private int rotation;
    private boolean opening, done;
    private volatile boolean stopping, saveOnStop;

    CameraPipe(Context ctx, Events events, boolean continuous) {
        this.continuous=continuous;
        context = ctx.getApplicationContext();
        this.events = events;
        thread.start();
        handler = new Handler(thread.getLooper());
    }
    void prepare(int displayDegrees) {
        handler.post(() -> {
            try {
                CameraManager cameras=(CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
                for (String candidate : cameras.getCameraIdList()) {
                    CameraCharacteristics c = cameras.getCameraCharacteristics(candidate);
                    if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(
                            c.get(CameraCharacteristics.LENS_FACING))) continue;
                    StreamConfigurationMap m=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (m == null || (size=commonSize(m))==null) continue;
                    cameraId=candidate;
                    info=c;
                    Integer sensor=info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    rotation=((sensor==null?90:sensor)-displayDegrees+360)%360;
                    Diag.log("Camera","prepare id="+cameraId+" size="+size.getWidth()+"x"+size.getHeight()
                            +" sensor="+sensor+" rotation="+rotation+" continuous="+continuous);
                    if (!stopping)events.configurePreview(size.getWidth(),size.getHeight(),rotation);
                    return;
                }
                fail("找不到支持录像的后置摄像头",null);
            } catch (Exception e) { fail("读取相机配置失败，请检查权限",e); }
        });
    }
    void open(Surface surface) {
        handler.post(() -> configure(surface));
    }
    void mark(Trigger.Action action) {
        if (action == Trigger.Action.NONE) return;
        handler.post(() -> {
            if (recorder == null) return;
            if (action != Trigger.Action.START) recorder.end();
            if (action != Trigger.Action.END) recorder.begin();
        });
    }
    void close(boolean saveIfEmpty) {
        if(saveIfEmpty) saveOnStop=true;
        stopping = true;
        handler.post(this::release);
    }
    private void release() {
        if (done || opening) return;
        done = true;
        Diag.log("Camera","release saveOnStop="+saveOnStop);
        try {
            if (session != null) {
                try { session.stopRepeating(); } catch (Exception ignored) {}
            }
            if (direct!=null) direct.close();
            if (session!=null) try { session.close(); } catch (Exception ignored) {}
            if (camera != null) try {camera.close();} catch (Exception ignored) {}
        } finally {
            if (recorder != null) recorder.close(saveOnStop);
            recorder = null;
            thread.quitSafely();
            events.closed();
        }
    }
    private void fail(String message, Exception ex) {
        Diag.log("Camera","fail: "+message+(ex==null?"":" ("+ex.getClass().getSimpleName()+": "+ex.getMessage()+")"));
        if (ex != null) Log.w("Shui-Camera",message,ex);
        if (!stopping) events.failed(message);
        stopping = true;
        release();
    }
    private Size commonSize(StreamConfigurationMap m) {
        List<Size> previews = Arrays.asList(m.getOutputSizes(SurfaceHolder.class));
        Size[] encoded = continuous?m.getOutputSizes(MediaRecorder.class):m.getOutputSizes(MediaCodec.class);
        if (encoded == null) return null;
        Size best = null;
        for (Size s : encoded) {
            int w=s.getWidth(), h=s.getHeight();
            if (w>1280 || h>720 || w<320 || h<240 || w<h || !previews.contains(s)) continue;
            if (best==null || w*h>best.getWidth()*best.getHeight()) best=s;
        }
        return best;
    }
    @SuppressLint("MissingPermission")
    private void configure(Surface surface) {
        if (stopping) { release(); return; }
        Diag.log("Camera","configure continuous="+continuous+" surfaceValid="+surface.isValid());
        try {
            CameraManager cameras=(CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
            preview=surface;
            ClipRecorder.Listener listener=new ClipRecorder.Listener() {
                @Override public void saved(String name){ events.saved(name); }
                @Override public void writing() {events.writing();}
                @Override public void error(String msg){
                    events.failed(msg);
                    if (!stopping) { stopping=true; handler.post(CameraPipe.this::release); }
                }
            };
            if(continuous) {
                direct=new DirectRecorder(context,listener);
                video=direct.prepare(size.getWidth(),size.getHeight(),30,rotation);
            } else {
                recorder=new ClipRecorder(context,listener);
                video=recorder.start(size.getWidth(),size.getHeight(),30,rotation,Trigger.PRE_SECONDS);
            }
            if (stopping) { release(); return; }
            opening=true;
            cameras.openCamera(cameraId,new CameraDevice.StateCallback(){
                @Override public void onOpened(CameraDevice d) {
                    opening=false;
                    Diag.log("Camera","onOpened");
                    camera=d;
                    if (stopping) { release(); return; }
                    makeSession(d);
                }
                @Override public void onDisconnected(CameraDevice d) {
                    opening=false; d.close();
                    fail("相机已断开，请重新开始",null);
                }
                @Override public void onError(CameraDevice d,int error) {
                    opening=false; d.close();
                    fail("无法使用相机，请关闭其他相机应用再试（"+error+"）",null);
                }
            },handler);
        } catch (Exception e) {
            opening=false;
            fail("相机或编码器启动失败，请检查相机权限及设备支持",e);
        }
    }
    @SuppressWarnings("deprecation")
    private void makeSession(CameraDevice d) {
        try {
            d.createCaptureSession(Arrays.asList(preview,video),new CameraCaptureSession.StateCallback(){
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    s.close(); fail("这台设备不支持当前录像配置(configureFailed)",null);
                }
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (stopping) { s.close(); return; }
                    session=s;
                    try {
                        CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        b.addTarget(preview);
                        b.addTarget(video);
                        b.set(CaptureRequest.CONTROL_MODE,CaptureRequest.CONTROL_MODE_AUTO);
                        int[] af=info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                        if (af!=null) for(int mode : af) {
                            if (mode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                b.set(CaptureRequest.CONTROL_AF_MODE,mode);
                        }
                        Range<Integer>[] ranges=info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                        Range<Integer> fps=null;
                        if (ranges!=null) for (Range<Integer> r : ranges) {
                            if (r.getUpper()==30 && (fps==null ||
                                    Math.abs(r.getLower()-15)<Math.abs(fps.getLower()-15))) fps=r;
                        }
                        if (fps!=null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,fps);
                        s.setRepeatingRequest(b.build(),null,handler);
                        Diag.log("Camera","repeating started fps="+(fps==null?"default":fps.toString()));
                        if (direct!=null) direct.start();
                        events.ready();
                        if (!continuous) handler.postDelayed(new Analyze(),250);
                    } catch (Exception e) { fail("无法启动连续录像",e); }
                }
            },handler);
        } catch (Exception e) { fail("无法建立预览，请重试",e); }
    }
    /** One copy in flight, all pixel work on the camera thread. */
    private final class Analyze implements Runnable {
        final int w=128,h=128;
        final Bitmap tiny=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        final int[] pixels=new int[w*h];
        final ByteBuffer luma=ByteBuffer.allocate(w*h);
        final Motion motion=new Motion();
        boolean copyFailed;
        @Override public void run() {
            if(stopping||done||!preview.isValid())return;
            try {
                PixelCopy.request(preview,tiny,result -> {
                    if(stopping||done)return;
                    if(result==PixelCopy.SUCCESS){
                        if(copyFailed){copyFailed=false;Diag.log("Camera","PixelCopy ok again");}
                        tiny.getPixels(pixels,0,w,0,0,w,h);
                        for(int i=0;i<pixels.length;i++){
                            int c=pixels[i];
                            luma.put(i,(byte)((((c>>16)&255)*77+((c>>8)&255)*150+(c&255)*29)>>8));
                        }
                        events.motion(motion.update(luma,w,h,w,1));
                    } else if(!copyFailed){
                        copyFailed=true;
                        Diag.log("Camera","PixelCopy failed result="+result);
                    }
                    handler.postDelayed(this,200);
                },handler);
            } catch (IllegalArgumentException e) {
                if(!copyFailed){copyFailed=true;Diag.log("Camera","PixelCopy invalid surface");}
                if(!stopping)handler.postDelayed(this,350);
            }
        }
    }
}
