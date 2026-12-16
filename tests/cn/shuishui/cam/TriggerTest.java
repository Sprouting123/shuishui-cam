package cn.shuishui.cam;

import static cn.shuishui.cam.Trigger.Action.*;

public final class TriggerTest {
    static void eq(Object a, Object b) {
        if (!a.equals(b)) throw new AssertionError(a + " expected " + b);
    }
    public static void main(String[] args) {
        Trigger t = new Trigger();
        eq(t.sample(5000,1.6f,false), NONE);
        eq(t.sample(6000,1.6f,false), NONE);
        eq(t.sample(6200,1.6f,false), START);
        eq(t.sample(17000,0.8f,false), NONE);
        eq(t.sample(31999,0,false), NONE);
        eq(t.sample(32000,0,false), END);
        eq(t.sample(33000,3.1f,false), START);
        for (int i=1;i<12;i++) eq(t.sample(33000+i*10000,2f,false),NONE);
        eq(t.sample(153000,2f,false), SPLIT);
        eq(t.sample(168001,0,false), END);
        eq(t.sample(169000,0,true), START);
        t.reset();
        eq(t.active(),false);
        eq(t.sample(170000,0f,false),NONE);
        System.out.println("Trigger: noise / detection / stay / leave / split / manual OK");
    }
}
