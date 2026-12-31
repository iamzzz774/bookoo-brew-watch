package coffee.bookoo.brew.watch;

/** Main-thread policy for bounded foreground MT80 retries and scale-scan staggering. */
final class Mt80Retry {
    static final long STAGGER_MS = 450;
    private static final long[] DELAYS = {6_000, 12_000, 20_000};
    private int retries;
    private long next;
    private boolean paused, exhausted;

    static boolean retryableLoss(Mt80Radio.Status status) {
        return status == Mt80Radio.Status.NOT_FOUND
                || status == Mt80Radio.Status.CONNECT_FAILED
                || status == Mt80Radio.Status.DISCONNECTED
                || status == Mt80Radio.Status.STALE;
    }

    boolean ready(long now, boolean visible, boolean selected, boolean available, boolean active,
                  Mt80Radio.Status status) {
        if (!visible || !selected || !available || active || paused || exhausted || now < next) return false;
        return status == Mt80Radio.Status.IDLE || retryableLoss(status);
    }

    void stagger(long now) {
        next = Math.max(next, now + STAGGER_MS);
    }

    void onLoss(long now) {
        if (retries < DELAYS.length) {
            next = Math.max(next, now + DELAYS[retries]);
            retries++;
        } else {
            exhausted = true;
        }
    }

    void onResume() {
        if (!paused && exhausted) {
            retries = 0;
            exhausted = false;
            next = 0;
        }
    }

    void linked() {
        retries = 0;
        exhausted = false;
        next = 0;
    }

    void disconnect() {
        paused = true;
    }

    void retryNow() {
        paused = false;
        linked();
    }

    boolean paused() {
        return paused;
    }
}
