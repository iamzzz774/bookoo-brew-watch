package coffee.bookoo.brew.watch;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/** Main-loop connection state machine; a manual start authorizes exactly one passive attempt. */
final class Mt80Link {
    interface Port {
        boolean scan(long generation);
        void stopScan();
        boolean connect(long generation, String address);
        boolean discover();
        // null = queued, otherwise a terminal error to report.
        Mt80Radio.Status subscribe();
        boolean helloFragment(byte[] bytes);
        void release();
        void schedule(Runnable task, long delayMs);
        void cancel(Runnable task);
        long elapsed();
        default String lastVerifiedPeer() { return null; }
        default void rememberVerifiedPeer(String address) {}
        default void scanTiming(long ms, boolean expedited) {}
        default void diagnostic(String stage, Mt80Radio.Status result, int candidates) {}
    }

    private enum Phase { OFF, SCAN, CONNECT, DISCOVER, SUBSCRIBE, HELLO, WAIT, LIVE }
    private final Port port;
    private final Supplier<String> bean;
    private final Runnable changed;
    private final Mt80Selection journal;
    private final Mt80Protocol protocol = new Mt80Protocol();
    private final Mt80Detector detector = new Mt80Detector();
    private final Set<String> found = new LinkedHashSet<>();
    private long generation;
    private long scanStartedAt;
    private String preferredPeer, candidatePeer;
    private Phase phase = Phase.OFF;
    private Mt80Radio.Status status = Mt80Radio.Status.IDLE;
    private Runnable timer;
    private byte[][] hello;
    private int nextFrame;
    private long firstPeriodDeadline;
    private Mt80Protocol.Sample sample;

    private boolean journalFailed;

    Mt80Link(Port port, Supplier<String> bean, Runnable changed, Mt80Selection journal) {
        this.port = port;
        this.bean = bean;
        this.changed = changed;
        this.journal = journal;
    }

    boolean active() { return phase != Phase.OFF; }
    Mt80Radio.Status status() { return status; }
    boolean journalFailed() { return journalFailed; }

    Mt80Protocol.Sample sample() {
        if (phase != Phase.LIVE || sample == null) return null;
        long age = port.elapsed() - sample.elapsedMs;
        return age >= 0 && age <= Mt80Selection.SNAPSHOT_FRESH_MS ? sample : null;
    }

    void start() {
        if (active()) return;
        found.clear();
        preferredPeer=port.lastVerifiedPeer();
        scanStartedAt=port.elapsed();
        phase = Phase.SCAN;
        if (!port.scan(++generation)) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
        arm(10000, () -> endScan(false));
        update(Mt80Radio.Status.SCANNING, false);
    }

    void found(long token, String address, String name) {
        if (token == generation && phase == Phase.SCAN && Mt80Protocol.matchesName(name)
                && address != null && !address.isEmpty() && found.size() < 2) {
            found.add(address);
            if (found.size()==1 && address.equals(preferredPeer)) endScan(true);
        }
    }

    void scanFailed(long token) {
        if (token == generation && phase == Phase.SCAN) stop(Mt80Radio.Status.CONNECT_FAILED);
    }

    private void endScan(boolean expedited) {
        port.stopScan();
        if (found.size() != 1) {
            stop(found.isEmpty() ? Mt80Radio.Status.NOT_FOUND : Mt80Radio.Status.MULTIPLE);
            return;
        }
        candidatePeer=found.iterator().next();
        port.scanTiming(port.elapsed()-scanStartedAt,expedited);
        phase = Phase.CONNECT;
        if (!port.connect(generation, candidatePeer)) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
        arm(12000, () -> stop(Mt80Radio.Status.CONNECT_FAILED));
        update(Mt80Radio.Status.CONNECTING, false);
    }

    void connection(long token, boolean success, boolean connected) {
        if (token != generation || phase.ordinal() < Phase.CONNECT.ordinal()) return;
        if (!success || !connected) {
            stop(phase == Phase.LIVE ? Mt80Radio.Status.DISCONNECTED : Mt80Radio.Status.CONNECT_FAILED);
        } else if (phase == Phase.CONNECT) {
            phase = Phase.DISCOVER;
            if (!port.discover()) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
            arm(8000, () -> stop(Mt80Radio.Status.CONNECT_FAILED));
        }
    }

    void services(long token, boolean success) {
        if (token != generation || phase != Phase.DISCOVER) return;
        if (!success) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
        phase = Phase.SUBSCRIBE;
        Mt80Radio.Status error = port.subscribe();
        if (error != null) { stop(error); return; }
        arm(5000, () -> stop(Mt80Radio.Status.CONNECT_FAILED));
    }

    void subscribed(long token, boolean success) {
        if (token != generation || phase != Phase.SUBSCRIBE) return;
        if (!success) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
        phase = Phase.HELLO;
        hello = Mt80Protocol.appHello();
        nextFrame = 0;
        firstPeriodDeadline = port.elapsed() + 5000;
        sendNext();
    }

    private void sendNext() {
        if (nextFrame == hello.length) {
            hello = null;
            phase = Phase.WAIT;
            if (sample != null) becomeLive();
            else armHandshake();
            return;
        }
        if (!port.helloFragment(hello[nextFrame++])) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
        armHandshake();
    }

    private void armHandshake() {
        arm(Math.min(phase == Phase.HELLO ? 3000 : 5000, Math.max(0, firstPeriodDeadline - port.elapsed())),
                () -> stop(Mt80Radio.Status.CONNECT_FAILED));
    }

    void written(long token, boolean success) {
        if (token != generation || phase != Phase.HELLO) return;
        if (!success) { stop(Mt80Radio.Status.CONNECT_FAILED); return; }
        sendNext();
    }

    void notification(long token, byte[] value, long wallMs, long elapsedMs) {
        // Never count data before the final appHello fragment was sent. A periodInfo can precede its write ACK.
        if (token != generation || !(phase == Phase.LIVE || phase == Phase.WAIT
                || phase == Phase.HELLO && nextFrame == hello.length)) return;
        try {
            JSONObject doc = protocol.add(value, elapsedMs);
            if (doc == null) return;
            Long v = Mt80Protocol.releaseVersion(doc);
            if (v != null && v < Mt80Protocol.MIN_RELEASE) { stop(Mt80Radio.Status.FIRMWARE_OLD); return; }
            Mt80Protocol.Sample current = Mt80Protocol.sample(doc, wallMs, elapsedMs);
            if (current == null) {
                JSONObject broadcast = doc.optJSONObject("broadcast");
                if (broadcast != null && broadcast.has("periodInfo")) interruptObservation();
                return;
            }
            if (port.elapsed() - elapsedMs > Mt80Selection.SNAPSHOT_FRESH_MS) { interruptObservation(); return; }
            boolean repaint = !current.sameDisplay(sample);
            sample = current;
            if (phase == Phase.HELLO) return; // Do not observe an episode until all appHello writes succeeded.
            if (phase == Phase.WAIT) { becomeLive(); return; }
            JSONObject event = detector.add(current, bean.get());
            if (event != null) {
                try { journal.add(event); }
                catch (Mt80Selection.JournalException e) { repaint |= noteJournalError(); }
            }
            armFreshness();
            update(liveStatus(), repaint);
        } catch (Mt80Protocol.FormatException | JSONException malformed) {
            interruptObservation();
        }
    }

    private void interruptObservation() {
        detector.interrupt();
        if (phase == Phase.HELLO) sample = null;
    }

    private void becomeLive() {
        if (port.elapsed() - sample.elapsedMs > Mt80Selection.SNAPSHOT_FRESH_MS) {
            stop(Mt80Radio.Status.STALE);
            return;
        }
        phase = Phase.LIVE;
        if (!candidatePeer.equals(preferredPeer)) port.rememberVerifiedPeer(candidatePeer);
        // The first valid period can establish an IDLE baseline but cannot finish an episode.
        try { detector.add(sample, null); }
        catch (JSONException malformed) { detector.interrupt(); }
        armFreshness();
        update(liveStatus(), true);
    }

    private void armFreshness() {
        long remaining = Mt80Selection.SNAPSHOT_FRESH_MS + 1 - (port.elapsed() - sample.elapsedMs);
        arm(Math.max(0, remaining), () -> stop(Mt80Radio.Status.STALE));
    }

    private Mt80Radio.Status liveStatus() {
        return "GRINDING".equals(sample.devState) ? Mt80Radio.Status.GRINDING : Mt80Radio.Status.READY;
    }

    /** Releases only this generation; late platform callbacks never own a new one. */
    void stop(Mt80Radio.Status reason) {
        if (active()) {
            port.diagnostic(phase.name(),reason,found.size());
            ++generation;
            phase = Phase.OFF;
            cancelTimer();
            port.release();
        }
        found.clear();
        protocol.reset();
        detector.interrupt();
        hello = null;
        sample = null;

        update(reason, false);
    }

    boolean noteJournalError() {
        if (journalFailed) return false;
        journalFailed = true;
        return true;
    }

    private void update(Mt80Radio.Status value, boolean repaint) {
        if (status != value || repaint) {
            if(status!=value && phase!=Phase.OFF) port.diagnostic(phase.name(),value,found.size());
            status = value;
            changed.run();
        }
    }

    private void arm(long delay, Runnable action) {
        cancelTimer();
        long token = generation;
        timer = new Runnable() {
            @Override public void run() {
                if (this != timer || token != generation) return;
                timer = null;
                action.run();
            }
        };
        port.schedule(timer, delay);
    }

    private void cancelTimer() {
        if (timer != null) port.cancel(timer);
        timer = null;
    }
}
