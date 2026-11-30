package coffee.bookoo.brew.watch;

/** Main-thread policy for bounded foreground discovery attempts. */
final class ScaleRetry {
    private static final long[] DELAYS={12_000,20_000,32_000,45_000};
    private int attempts;
    private long next;
    private boolean paused;

    boolean ready(long now, boolean visible, boolean available, boolean active) {
        return visible && available && !active && !paused && now>=next;
    }
    void started(long now) {
        next=Math.max(next,now+DELAYS[attempts]);
        attempts=Math.min(attempts+1,DELAYS.length-1);
    }
    void linked() { attempts=0; next=0; }
    void disconnectedAt(long now) { next=Math.max(next,now+4_000); }
    void disconnect() { paused=true; }
    void retryNow() { paused=false; linked(); }
    boolean paused() { return paused; }
}
