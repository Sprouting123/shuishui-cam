package cn.shuishui.cam;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.PixelCopy;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Camera2 session for one recording run. The preview SurfaceView is optional: while the screen
 * is off the camera feeds only the encoder plus a small YUV reader used for motion detection. */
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
    private static final int MOTION_W = 128, MOTION_H = 128;

    private final Context context;
    private final Events events;
    private final HandlerThread thread = new HandlerThread("Shui-Camera");
    private final Handler handler;
    private final HandlerThread analyzeThread = new HandlerThread("Shui-Analyze");
    private final Handler analyzeHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CameraCharacteristics info;
    private SurfaceView previewView;   // null while the activity is not showing a preview
    private Surface preview;
    private Surface video;
    private ClipRecorder recorder;
    private DirectRecorder direct;
    private final boolean continuous;
    private String cameraId;
    private Size size, motionSize;
    private int rotation;
    private boolean opening, done, directStarted;
    private volatile boolean stopping, saveOnStop;
    private ImageReader motionReader;
    private final Motion motion = new Motion();
    private boolean analyzeRunning;
    private long lastReaderMotionMs;
    private int sessionGen;

    CameraPipe(Context ctx, Events events, boolean continuous) {
        this.continuous=continuous;
        context = ctx.getApplicationContext();
        this.events = events;
        thread.start();
        handler = new Handler(thread.getLooper());
        analyzeThread.start();
        analyzeHandler = new Handler(analyzeThread.getLooper());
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
                    motionSize = continuous ? null : pickMotionSize(m);
                    Integer sensor=info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    rotation=((sensor==null?90:sensor)-displayDegrees+360)%360;
                    Diag.log("Camera","prepare id="+cameraId+" size="+size.getWidth()+"x"+size.getHeight()
                            +" motion="+(motionSize==null?"none":motionSize.getWidth()+"x"+motionSize.getHeight())
                            +" sensor="+sensor+" rotation="+rotation+" continuous="+continuous);
                    if (!stopping)events.configurePreview(size.getWidth(),size.getHeight(),rotation);
                    return;
                }
                fail("找不到支持录像的后置摄像头",null);
            } catch (Exception e) { fail("读取相机配置失败，请检查权限",e); }
        });
    }

    void open(SurfaceView view) {
        handler.post(() -> configure(view));
    }

    /** Called on any thread when the activity's preview appears or disappears. */
    void setPreview(SurfaceView view) {
        handler.post(() -> {
            if (done || stopping) return;
            if (previewView == view) return;
            previewView = view;
            preview = view == null ? null : view.getHolder().getSurface();
            if (preview != null && !preview.isValid()) { preview = null; previewView = null; }
            Diag.log("Camera","preview "+(previewView==null?"detached":"attached")+" session="+(session!=null));
            if (session != null) restartSession();
        });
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
            try { if (motionReader != null) motionReader.close(); } catch (Exception ignored) {}
            motionReader = null;
            analyzeThread.quitSafely();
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
        Size[] previewsArr = m.getOutputSizes(SurfaceHolder.class);
        List<Size> previews = previewsArr == null ? new ArrayList<>() : Arrays.asList(previewsArr);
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

    private static Size pickMotionSize(StreamConfigurationMap m) {
        Size[] sizes = m.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null) return null;
        Size best = null;      // largest size not exceeding 640x480
        Size smallest = null;
        for (Size s : sizes) {
            long area = (long) s.getWidth() * s.getHeight();
            if (smallest == null || area < (long) smallest.getWidth() * smallest.getHeight()) smallest = s;
            if (s.getWidth() <= 640 && s.getHeight() <= 480 && s.getWidth() >= 160 && s.getHeight() >= 120) {
                if (best == null || area > (long) best.getWidth() * best.getHeight()) best = s;
            }
        }
        return best != null ? best : smallest;
    }

    @SuppressLint("MissingPermission")
    private void configure(SurfaceView view) {
        if (stopping) { release(); return; }
        previewView = view;
        preview = view == null ? null : view.getHolder().getSurface();
        if (preview != null && !preview.isValid()) { preview = null; previewView = null; }
        Diag.log("Camera","configure continuous="+continuous+" preview="+(preview!=null));
        try {
            CameraManager cameras=(CameraManager)context.getSystemService(Context.CAMERA_SERVICE);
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
                if (motionSize != null) {
                    try {
                        motionReader = ImageReader.newInstance(motionSize.getWidth(), motionSize.getHeight(),
                                ImageFormat.YUV_420_888, 2);
                        motionReader.setOnImageAvailableListener(this::onReaderImage, analyzeHandler);
                    } catch (RuntimeException e) {
                        motionReader = null;
                        Diag.log("Camera","motion reader unavailable: "+e.getClass().getSimpleName()+": "+e.getMessage());
                    }
                }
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
                    makeSession();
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

    private void restartSession() {
        if (camera == null || stopping || done) return;
        if (session != null) {
            try { session.stopRepeating(); } catch (Exception ignored) {}
            try { session.close(); } catch (Exception ignored) {}
            session = null;
        }
        sessionGen++;
        makeSession();
    }

    @SuppressWarnings("deprecation")
    private void makeSession() {
        if (camera == null || stopping || done) return;
        final int gen = ++sessionGen;
        final boolean withPreview = previewView != null && preview != null;
        final boolean withReader = !withPreview && !continuous && motionReader != null;
        List<Surface> targets = new ArrayList<>();
        if (withPreview) targets.add(preview);
        targets.add(video);
        if (withReader) targets.add(motionReader.getSurface());
        try {
            camera.createCaptureSession(targets,new CameraCaptureSession.StateCallback(){
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    s.close();
                    Diag.log("Camera","onConfigureFailed preview="+withPreview+" reader="+withReader+" targets="+targets.size());
                    fail("这台设备不支持当前录像配置(configureFailed)",null);
                }
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (stopping || gen != sessionGen) { s.close(); return; }
                    session=s;
                    try {
                        CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        if (withPreview) b.addTarget(preview);
                        b.addTarget(video);
                        if (withReader) b.addTarget(motionReader.getSurface());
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
                        Diag.log("Camera","repeating started fps="+(fps==null?"default":fps.toString())
                                +" preview="+withPreview+" reader="+withReader);
                        if (withPreview) startAnalyze(); else analyzeRunning=false;
                        if (direct!=null && !directStarted) { directStarted=true; direct.start(); }
                        events.ready();
                    } catch (Exception e) { fail("无法启动连续录像",e); }
                }
            },handler);
        } catch (Exception e) { fail("无法建立预览，请重试",e); }
    }

    /** Y-plane analysis while the preview is not attached (screen off / app in background). */
    private void onReaderImage(ImageReader reader) {
        Image img = null;
        try { img = reader.acquireLatestImage(); } catch (RuntimeException ignored) {}
        if (img == null) return;
        try {
            if (previewView != null || stopping || done) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastReaderMotionMs < 180) return;
            lastReaderMotionMs = now;
            Image.Plane[] planes = img.getPlanes();
            if (planes == null || planes.length == 0) return;
            ByteBuffer luma = planes[0].getBuffer();
            int stride = planes[0].getRowStride();
            int w = img.getWidth(), h = img.getHeight();
            float score;
            synchronized (motion) { score = motion.update(luma, w, h, stride, 1); }
            events.motion(score);
        } catch (RuntimeException e) {
            // ignore a malformed frame
        } finally {
            try { img.close(); } catch (RuntimeException ignored) {}
        }
    }

    private void startAnalyze() {
        if (analyzeRunning) return;
        analyzeRunning = true;
        handler.postDelayed(new Analyze(), 250);
    }

    /** Preview analysis while the SurfaceView is visible: one copy in flight, all work on the camera thread. */
    private final class Analyze implements Runnable {
        final int w=MOTION_W, h=MOTION_H;
        final Bitmap tiny=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        final int[] pixels=new int[w*h];
        final ByteBuffer luma=ByteBuffer.allocate(w*h);
        boolean copyFailed;
        @Override public void run() {
            SurfaceView view = previewView;
            Surface surface = preview;
            if (stopping || done || view == null || surface == null || !surface.isValid()) {
                analyzeRunning = false;
                return;
            }
            try {
                PixelCopy.request(view,tiny,result -> {
                    if (stopping || done || previewView != view) { analyzeRunning = false; return; }
                    if (result==PixelCopy.SUCCESS){
                        if(copyFailed){copyFailed=false;Diag.log("Camera","PixelCopy ok again");}
                        tiny.getPixels(pixels,0,w,0,0,w,h);
                        for(int i=0;i<pixels.length;i++){
                            int c=pixels[i];
                            luma.put(i,(byte)((((c>>16)&255)*77+((c>>8)&255)*150+(c&255)*29)>>8));
                        }
                        float score;
                        synchronized (motion) { score = motion.update(luma,w,h,w,1); }
                        events.motion(score);
                    } else if(!copyFailed){
                        copyFailed=true;
                        Diag.log("Camera","PixelCopy failed result="+result);
                    }
                    handler.postDelayed(this,200);
                },handler);
            } catch (IllegalArgumentException e) {
                if(!copyFailed){copyFailed=true;Diag.log("Camera","PixelCopy invalid surface");}
                if(!stopping && previewView == view)handler.postDelayed(this,350);
                else analyzeRunning = false;
            }
        }
    }
}
