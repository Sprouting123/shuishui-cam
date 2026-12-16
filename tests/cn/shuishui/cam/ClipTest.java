package cn.shuishui.cam;
import static cn.shuishui.cam.ClipRecorder.*;
public final class ClipTest {
    public static void main(String[] args) {
        int checked=0;
        for(int fps: new int[]{15,24,30,60}) {
            for(int pre: new int[]{0,10,15}) {
                Ring ring = new Ring(pre*1000000L,10240000);
                ring.add(new Sample(new byte[8], -1L, false));
                assert ring.groups.isEmpty();
                for(int i=0;i<fps*60*3;i++) {
                    long now=i*1000000L/fps;
                    ring.add(new Sample(new byte[77],now,i%fps==0));
                    assert ring.groups.getFirst().get(0).key;
                    long duration=now-ring.groups.getFirst().get(0).pts;
                    assert duration>=Math.min(now,pre*1000000L);
                    assert duration<(pre+1)*1000000L;
                    assert ring.bytes<=ring.maxBytes;
                    checked++;
                }
                ring.clear(); assert ring.bytes==0 && ring.groups.isEmpty();
            }
        }
        Ring ring = new Ring(1000000,100);
        for(int i=0;i<1000;i++) {
            ring.add(new Sample(new byte[40],i*50,i%12==0));
            assert ring.groups.isEmpty() || ring.groups.getFirst().get(0).key;
            assert ring.bytes<=100 && ring.bytes>=0;
        }
        System.out.println("ClipRecorder ring frame checks passed: "+checked+" normal + 1000 pressure");
    }
}
