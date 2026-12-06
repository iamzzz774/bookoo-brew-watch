package coffee.bookoo.brew.watch;

import android.content.Context;

import org.json.JSONObject;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Objects;

/** Owns the watch's one live virtual-tare recording, independent of the activity and BLE lifecycle. */
public final class BrewSession {
    private static final long CHECKPOINT_MS = 800;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static BrewSession shared;
    private final BrewStore store;
    private Active active;
    private PourAlerts alerts;
    private android.os.PowerManager.WakeLock brewScreen;

    public static synchronized BrewSession get(Context context) {
        if (shared == null) shared = new BrewSession(new BrewStore(context));
        return shared;
    }

    BrewSession(BrewStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    public BrewStore store() { return store; }

    synchronized void armPourAlerts(Context context,long start) {
        if(active==null || active.startedMono!=start || active.alertsArmed) return;
        active.alertsArmed=true;
        if(alerts==null) alerts=new PourAlerts(context);
        alerts.start(start);
        if("OWW261".equalsIgnoreCase(android.os.Build.MODEL)) holdBrewScreen(context);
    }

    @SuppressWarnings("deprecation")
    private void holdBrewScreen(Context context) {
        android.os.PowerManager power=context.getSystemService(android.os.PowerManager.class);
        if(power==null || !power.isInteractive()) return;
        try {
            brewScreen=power.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK,"BookooBrew:ActiveBrew");
            brewScreen.setReferenceCounted(false);
            brewScreen.acquire(BrewStore.MAX_DURATION_MS);
        } catch(RuntimeException denied) { brewScreen=null; }
    }
    private void stopBrewEffects() {
        if(alerts!=null) alerts.stop();
        if(brewScreen!=null) {
            if(brewScreen.isHeld()) brewScreen.release();
            brewScreen=null;
        }
    }

    public synchronized void begin(String scope, JSONObject bean, double doseG, int tempC, String dripper,
                                   double baselineG, long wallMs, long monotonicMs) {
        begin(scope,bean,doseG,tempC,dripper,null,baselineG,wallMs,monotonicMs);
    }

    synchronized void begin(String scope, JSONObject bean, double doseG, int tempC, String dripper,
                            String grinderName,double baselineG, long wallMs, long monotonicMs) {
        begin(scope,bean,doseG,tempC,dripper,grinderName,null,baselineG,wallMs,monotonicMs);
    }

    synchronized void begin(String scope, JSONObject bean, double doseG, int tempC, String dripper,
                            String grinderName,Integer grindTicks,double baselineG,long wallMs,long monotonicMs) {
        begin(scope,bean,doseG,tempC,dripper,grinderName,grindTicks,baselineG,wallMs,monotonicMs,false);
    }

    synchronized void begin(String scope,JSONObject bean,double doseG,int tempC,String dripper,
                            String grinderName,Integer grindTicks,double baselineG,long wallMs,long monotonicMs,boolean deductStock) {
        begin(scope,bean,doseG,tempC,dripper,grinderName,grindTicks,baselineG,wallMs,monotonicMs,deductStock,false);
    }

    synchronized void begin(String scope,JSONObject bean,double doseG,int tempC,String dripper,
                            String grinderName,Integer grindTicks,double baselineG,long wallMs,long monotonicMs,boolean deductStock,boolean timerOnly) {
        if (active != null) throw new IllegalStateException("A brew is already recording");
        if (monotonicMs < 0 || !Double.isFinite(baselineG) || Math.abs(baselineG) > BrewStore.MAX_NET_G) {
            throw new IllegalArgumentException("Invalid brew clock or virtual tare");
        }
        String id = "bookoo-" + new BigInteger(128, RANDOM).toString();
        JSONObject header=BrewStore.header(id,scope,wallMs,doseG,tempC,dripper,bean,grinderName,grindTicks);
        try {
            if(deductStock) header.put("deductStock",true);
            if(timerOnly) header.put("timerOnly",true);
        }
        catch(org.json.JSONException invalid) { throw new IllegalStateException("Invalid inventory option",invalid); }
        Active next = new Active(id,header,baselineG,monotonicMs);
        store.beginDraft(next.header);
        active = next;
    }

    /** Submit only real frame timestamps; do not re-stamp a cached frame with the current time. */
    public synchronized void sample(long monotonicMs, double rawG, double flowGs) {
        Active current = active;
        if (current == null || isTimerOnly() || monotonicMs < current.startedMono || !Double.isFinite(rawG) || !Double.isFinite(flowGs)) return;
        long offset = monotonicMs - current.startedMono;
        if (offset > BrewStore.MAX_DURATION_MS || current.points.size() == BrewStore.MAX_SAMPLES) return;
        if (!current.points.isEmpty() && offset - current.last() < BrewStore.INTERVAL_MS) return;
        current.points.add(new BrewStore.Point(offset, netG(rawG), clamp(flowGs, BrewStore.MAX_FLOW_GS)));
        if (current.journaled == 0 || offset - current.points.get(current.journaled - 1).ms >= CHECKPOINT_MS) {
            checkpoint(current);
        }
    }

    /** Explicit End. A stale or capped end cuts at the last real point, without filling any gap. */
    public synchronized JSONObject finish(long monotonicMs) { return finish(monotonicMs,null); }

    interface GrinderRecord { JSONObject select(String scope,String noteId,long started,String beanId); }
    synchronized JSONObject finish(long monotonicMs,GrinderRecord grinder) {
        Active current = active;
        if (current == null) throw new IllegalStateException("No brew is recording");
        if (monotonicMs < current.startedMono) throw new IllegalArgumentException("Invalid brew end time");
        long requested = monotonicMs - current.startedMono;
        JSONObject cup;
        if (isTimerOnly()) {
            cup=BrewStore.finalized(current.header,current.points,Math.min(requested,BrewStore.MAX_DURATION_MS),false);
        } else {
            cup=finishMeasured(current,requested);
        }
        if(grinder!=null) {
            JSONObject header=current.header;
            JSONObject bean=header.optJSONObject("bean");
            JSONObject record=grinder.select(header.optString("scope"),current.id,header.optLong("startedAtMs"),
                bean==null?null:bean.optString("id",null));
            if(record!=null) try { cup.put("grinderRecord",record); }
            catch(org.json.JSONException invalid) { throw new IllegalStateException("Invalid grinder record",invalid); }
        }
        store.sealDraft(cup);
        active = null;
        stopBrewEffects();
        return cup;
    }

    private JSONObject finishMeasured(Active current,long requested) {
        requireSamples(current.points.size());
        long last = current.last();
        if (requested < last) throw new IllegalArgumentException("End precedes the last brew sample");
        boolean partial = requested > BrewStore.MAX_DURATION_MS || requested - last > Telemetry.STALE_MS;
        long previous = 0;
        for (BrewStore.Point point : current.points) {
            if (point.ms - previous > Telemetry.STALE_MS) { partial = true; break; }
            previous = point.ms;
        }
        JSONObject cup = BrewStore.finalized(current.header, current.points, partial ? last : requested, partial);
        // Flush the final tail first: even a full queue or failed seal leaves the samples recoverable.
        checkpoint(current);
        return cup;
    }

    public synchronized boolean isRecording() { return active != null; }
    synchronized boolean isTimerOnly() { return active!=null && active.header.optBoolean("timerOnly"); }

    public synchronized boolean hasInterrupted() { return active == null && store.hasDraft(); }

    /** Explicitly cancels only the live brew; a saved cup or interrupted draft is never touched. */
    public synchronized void discardActive() {
        if (active == null) return;
        store.discardDraft(active.id);
        active = null;
        stopBrewEffects();
    }

    public synchronized void discardInterrupted() {
        requireInactive();
        store.discardDraft(null);
    }

    /** Explicit recovery saves a partial brew, or leaves an undersampled/failed draft intact. */
    public synchronized JSONObject recoverInterrupted() {
        requireInactive();
        BrewStore.Draft draft = store.readDraft();
        if (draft == null) return null;
        requireSamples(draft.points.size());
        JSONObject cup = BrewStore.finalized(draft.header, draft.points, draft.points.get(draft.points.size() - 1).ms, true);
        store.sealDraft(cup);
        return cup;
    }

    public synchronized int sampleCount() { return active == null ? 0 : active.points.size(); }

    synchronized double doseG() { return active==null ? Double.NaN : active.header.optDouble("doseG"); }

    public synchronized double netG(double rawG) {
        if (!Double.isFinite(rawG)) return Double.NaN;
        return clamp(rawG - (active == null ? 0 : active.baseline), BrewStore.MAX_NET_G);
    }

    public synchronized long elapsedMs(long monotonicMs) {
        if (active == null || monotonicMs < active.startedMono) return 0;
        return Math.min(BrewStore.MAX_DURATION_MS, monotonicMs - active.startedMono);
    }

    private void checkpoint(Active current) {
        store.appendDraft(current.id, current.points, current.journaled);
        current.journaled = current.points.size();
    }

    private void requireInactive() {
        if (active != null) throw new IllegalStateException("A brew is already recording");
    }

    private static void requireSamples(int count) {
        if (count < 2) throw new IllegalStateException("At least two brew samples are required to save");
    }

    private static double clamp(double value, double limit) {
        return Math.max(-limit, Math.min(limit, value));
    }

    private static final class Active {
        final String id;
        final JSONObject header;
        final double baseline;
        final long startedMono;
        final ArrayList<BrewStore.Point> points = new ArrayList<>();
        int journaled;
        boolean alertsArmed;

        Active(String id, JSONObject header, double baseline, long startedMono) {
            this.id = id;
            this.header = header;
            this.baseline = baseline;
            this.startedMono = startedMono;
        }

        long last() { return points.get(points.size() - 1).ms; }
    }
}
