package cn.shuishui.cam;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Environment;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** Archive and writer always agree on the directories. A clip is published only
 * after the container is closed and Android can read its first video sample. */
final class ClipFiles {
    static ArrayList<File> locations(Context c) {
        ArrayList<File> dirs = new ArrayList<>();
        File movie = c.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (movie != null) dirs.add(movie);
        dirs.add(new File(c.getFilesDir(),"Clips"));
        return dirs;
    }
    static boolean enoughSpace(Context c) {
        for (File dir : locations(c)) {
            if ((dir.isDirectory() || dir.mkdirs()) && dir.canWrite()
                    && dir.getUsableSpace() > 512L * 1024 * 1024) return true;
        }
        return false;
    }
    static File create(Context c) throws IOException {
        String time = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date());
        for (File dir : locations(c)) {
            try {
                if ((dir.isDirectory() || dir.mkdirs()) && dir.getUsableSpace() > 96L * 1024 * 1024) {
                    File f = File.createTempFile("Shui_"+time+"_",".part",dir);
                    Diag.log("Files", "create " + f.getAbsolutePath());
                    return f;
                }
                Diag.log("Files", "skip dir " + dir + " exists=" + dir.isDirectory()
                        + " usable=" + dir.getUsableSpace());
            } catch (IOException | SecurityException e) {
                Diag.log("Files", "create failed in " + dir + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
                Log.w("ShuiClip","Could not create a file in "+dir,e);
            }
        }
        throw new IOException("无法创建录像文件，请检查剩余空间");
    }
    static void inspect(File f) throws IOException {
        if (!f.isFile() || f.length()==0) throw new IOException("录像文件为空");
        MediaExtractor x=new MediaExtractor();
        try (FileInputStream in=new FileInputStream(f)) {
            x.setDataSource(in.getFD());
            for(int i=0;i<x.getTrackCount();i++){
                String mime=x.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if(mime==null || !mime.startsWith("video/"))continue;
                x.selectTrack(i);
                if(x.getSampleTrackIndex()==i && x.getSampleTime()>=0) return;
                x.unselectTrack(i);
            }
            throw new IOException("录像中找不到可读的视频帧");
        } catch (RuntimeException e) {
            throw new IOException("系统未能读取视频轨道",e);
        } finally { x.release(); }
    }
    static synchronized File publish(File temp) throws IOException {
        try {
            inspect(temp);
        } catch (IOException e) {
            Diag.log("Files", "inspect failed " + temp.getName() + " len=" + temp.length() + ": " + e.getMessage());
            throw e;
        }
        File dst=destination(temp);
        if(dst.exists() || !temp.renameTo(dst)) throw new IOException("视频已写入，未能改名，请到回放页刷新");
        Diag.log("Files", "published " + dst.getAbsolutePath() + " len=" + dst.length());
        return dst;
    }
    static File destination(File temp) throws IOException {
        String n=temp.getName();
        if (!n.startsWith("Shui_")||!n.endsWith(".part")) throw new IOException("无效的片段文件名");
        return new File(temp.getParentFile(),n.substring(0,n.length()-5)+".mp4");
    }
}
