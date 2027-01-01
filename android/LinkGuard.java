package dev.zlink;

/** UI-thread policy. Times are monotonic milliseconds, never wall-clock dates. */
final class LinkGuard {
    static final long PERIOD=20000, RETURN_DELAY=750;
    private long due=-1;
    private boolean returning;
    boolean enabled;
    volatile boolean foreground;

    void leave(boolean linked) {
        foreground=false;
        returning=linked;
        due=-1;
    }

    boolean keepScreen(boolean linked, boolean working) {
        return foreground && (working || (enabled && linked));
    }

    // A foreground return gets one check even when periodic checks are off.
    // Repainting the gallery must not push the deadline back indefinitely.
    long delay(long now, boolean linked, boolean idle) {
        if(!linked) returning=false;
        if(!foreground || !linked || !idle || (!enabled && !returning)) {
            due=-1;
            return -1;
        }
        if(due<0) due=now+(returning ? RETURN_DELAY : PERIOD);
        return Math.max(0,due-now);
    }

    boolean beginCheck() {
        boolean wake=returning;
        returning=false;
        due=-1;
        return wake;
    }
    boolean returnPending() { return returning; }
}
