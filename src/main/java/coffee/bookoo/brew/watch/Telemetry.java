package coffee.bookoo.brew.watch;

import java.util.Locale;

/** Read-only decoder and continuity accounting; independent of Android. */
final class Telemetry {
    static final long STALE_MS = 2500;
    static final class Reading {
        final int timerMs, battery;
        final double grams, flow;
        Reading(int timerMs, double grams, double flow, int battery) {
            this.timerMs = timerMs; this.grams = grams; this.flow = flow; this.battery = battery;
        }
    }
    static Reading decode(byte[] frame) {
        if (frame == null || frame.length != 20 || u(frame,0) != 3 || u(frame,1) != 11) return null;
        int sum = 0;
        for (int i=0; i<19; i++) sum ^= u(frame,i);
        // Display-unit flag can be gram or ounce; wire magnitudes are always grams.
        int unit=u(frame,5);
        if (sum != u(frame,19) || (unit!=1 && unit!=2) || u(frame,13)>100) return null;
        int w = sign(u(frame,6)), f = sign(u(frame,10));
        if (w == 0 || f == 0) return null;
        return new Reading(u24(frame,2), w*u24(frame,7)/100.0,
                f*((u(frame,11)<<8) | u(frame,12))/100.0, u(frame,13));
    }
    private static int u(byte[] a, int p) { return a[p] & 255; }
    private static int u24(byte[] a, int p) { return (u(a,p)<<16) | (u(a,p+1)<<8) | u(a,p+2); }
    private static int sign(int b) {
        if (b == 0 || b == '+') return 1;
        if (b == 1 || b == '-') return -1;
        return 0;
    }
    static String timer(int ms) {
        int seconds = ms/1000;
        return String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60);
    }
    static boolean isScaleCandidate(boolean hasService, String name) {
        String n = name == null ? "" : name.trim().toUpperCase(Locale.ROOT);
        if (n.contains("MT80") || n.contains("MOTTO80") || n.contains("MOTTO 80")) return false;
        return hasService || n.contains("THEMIS") || n.equals("BOOKOO N") || n.startsWith("BOOKOO ULTRA");
    }
    static final class Stats {
        long count, darkCount, bad, longestGap, gaps, firstAt = -1, lastAt = -1;
        long firstDarkAt = -1, lastDarkAt = -1, darkRuns, longestDarkRun;
        boolean wasDark;
        void accept(long now, boolean dark) {
            if (lastAt > now) return;
            boolean interrupted = lastAt>=0 && now-lastAt>STALE_MS;
            if (firstAt<0) firstAt=now;
            if (lastAt>=0) {
                long gap = now-lastAt;
                longestGap=Math.max(longestGap,gap);
                if (interrupted) gaps++;
            }
            lastAt=now; count++;
            if (dark) {
                if (!wasDark || interrupted) { firstDarkAt=now; darkRuns++; }
                lastDarkAt=now;
                longestDarkRun=Math.max(longestDarkRun,lastDarkAt-firstDarkAt);
                darkCount++;
            }
            wasDark=dark;
        }
        boolean fresh(long now) { return lastAt >= 0 && now >= lastAt && now-lastAt <= STALE_MS; }
        String report(long now) {
            return "frames="+count+" screenOffFrames="+darkCount+" screenOffRuns="+darkRuns+
                " longestScreenOffRunMs="+longestDarkRun+" invalidWeightFrames="+bad+
                " maxGapMs="+longestGap+" gapsOver2500ms="+gaps+
                " sampleAgeMs="+(lastAt<0 ? -1 : now-lastAt)+" sampledSpanMs="+(lastAt<0 ? 0 : lastAt-firstAt);
        }
    }
}
