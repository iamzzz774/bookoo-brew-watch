package coffee.bookoo.brew.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import java.util.TreeSet;

/** The plan is copied at Start; an Activity pause/recreation does not restart it. */
final class PourAlerts {
    static final int MAX_STAGES=8, MAX_SECONDS=899;
    private static final String PREFS="pour-vibration";
    private static final long MAX_LATE_MS=1800;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Context app;
    private final Runnable tick=this::tick;
    private int[] seconds=new int[0];
    private int next;
    private long started;
    PourAlerts(Context context) { app=context.getApplicationContext(); }
    static SharedPreferences settings(Context context) { return context.getSharedPreferences(PREFS,Context.MODE_PRIVATE); }
    static int[] read(Context context) {
        TreeSet<Integer> times=new TreeSet<>();
        for(String s:settings(context).getString("times","").split(",",MAX_STAGES+1)) {
            try { int n=Integer.parseInt(s); if(n>0 && n<=MAX_SECONDS && times.size()<MAX_STAGES) times.add(n); }
            catch(NumberFormatException ignored) {}
        }
        return times.stream().mapToInt(Integer::intValue).toArray();
    }
    static boolean save(Context context,boolean enabled,java.util.List<Integer> times) {
        if(times.size()>MAX_STAGES) return false;
        TreeSet<Integer> sorted=new TreeSet<>(times);
        if(sorted.size()!=times.size() || (!sorted.isEmpty() && (sorted.first()<1 || sorted.last()>MAX_SECONDS))) return false;
        StringBuilder text=new StringBuilder();
        for(int n:sorted) { if(text.length()>0) text.append(','); text.append(n); }
        return settings(context).edit().putBoolean("enabled",enabled&&!sorted.isEmpty()).putString("times",text.toString()).commit();
    }
    void start(long at) {
        stop();
        if(!settings(app).getBoolean("enabled",false)) return;
        seconds=read(app); next=0; started=at; tick();
    }
    void stop() {
        main.removeCallbacks(tick);
        seconds=new int[0]; next=0;
    }
    private void tick() {
        long elapsed=SystemClock.elapsedRealtime()-started;
        boolean alert=false;
        while(next<seconds.length && elapsed>=seconds[next]*1000L) {
            if(elapsed-seconds[next]*1000L<=MAX_LATE_MS) alert=true;
            next++;
        }
        if(alert) vibrate(app);
        if(next<seconds.length) main.postDelayed(tick,Math.max(1,seconds[next]*1000L-elapsed));
    }
    @SuppressWarnings("deprecation")
    static void vibrate(Context context) {
        Vibrator v=context.getSystemService(Vibrator.class);
        if(v!=null && v.hasVibrator()) try {
            v.vibrate(VibrationEffect.createWaveform(new long[]{0,160,95,160},-1),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        } catch(RuntimeException ignored) { android.util.Log.w("BookooWatchProbe","Pour vibration unavailable"); }
    }
}
