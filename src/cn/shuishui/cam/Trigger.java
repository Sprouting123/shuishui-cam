package cn.shuishui.cam;

/** Event timing only. All times in elapsed milliseconds, no wall-clock dependency. */
final class Trigger {
    static final int PRE_SECONDS = 12;
    static final long TAIL = 15000L, LIMIT = 120000L;
    enum Action { NONE, START, END, SPLIT }
    private long lastMotion, start, candidate = -10000;
    private boolean active;
    float threshold = 1.5f;
    boolean active() { return active; }
    long tailLeft(long now) { return Math.max(0L, TAIL - (now - lastMotion)); }
    void reset() { active = false; candidate = -10000; }
    Action sample(long now, float percent, boolean force) {
        if (active) {
            if (force || percent >= threshold * .45f) lastMotion = now;
            if (tailLeft(now) == 0) {
                reset();
                return Action.END;
            }
            if (now - start >= LIMIT) {
                start = now;
                return Action.SPLIT;
            }
        } else if (force || percent >= threshold) {
            if (force || percent >= threshold * 2 || now - candidate <= 650) {
                active = true;
                lastMotion = start = now;
                return Action.START;
            }
            candidate = now;
        }
        return Action.NONE;
    }
}
