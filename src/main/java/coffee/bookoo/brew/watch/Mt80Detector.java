package coffee.bookoo.brew.watch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.security.SecureRandom;

/** Completes an episode only when both IDLE boundaries and at least two GRINDING samples were observed. */
final class Mt80Detector {
    static final long MAX_EPISODE_MS = 300000;
    static final long EARLIEST_MS = 946684800000L;
    private static final long MAX_GAP_MS = 1500;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] HEX = "0123456789abcdef".toCharArray();
    private Mt80Protocol.Sample previous, start, lastGrinding;
    private String startBean;
    private int grindingCount;
    private JSONArray changes = new JSONArray();

    void interrupt() {
        previous = null;
        clearEpisode();
    }

    private void clearEpisode() {
        start = null;
        lastGrinding = null;
        startBean = null;
        grindingCount = 0;
        changes = new JSONArray();
    }

    JSONObject add(Mt80Protocol.Sample sample, String currentBeanId) throws JSONException {
        if (previous != null && (sample.atMs <= previous.atMs || sample.atMs - previous.atMs > MAX_GAP_MS
                || sample.elapsedMs < previous.elapsedMs || sample.elapsedMs - previous.elapsedMs > MAX_GAP_MS)) {
            interrupt();
        }
        JSONObject event = null;
        if ("GRINDING".equals(sample.devState)) {
            if (start == null && previous != null && "IDLE".equals(previous.devState)) {
                start = sample;
                startBean = currentBeanId;
            }
            if (start != null) {
                if (sample.atMs - start.atMs > MAX_EPISODE_MS || sample.elapsedMs - start.elapsedMs > MAX_EPISODE_MS) {
                    clearEpisode();
                } else {
                    if (lastGrinding != null && !sample.sameParameters(lastGrinding)) {
                        changes.put(new JSONObject().put("observedAtMs", sample.atMs).put("parameters", sample.parameters()));
                    }
                    lastGrinding = sample;
                    grindingCount++;
                }
            }
        } else if ("IDLE".equals(sample.devState)) {
            if (start != null && start.atMs >= EARLIEST_MS && grindingCount >= 2
                    && sample.atMs - start.atMs <= MAX_EPISODE_MS && sample.elapsedMs - start.elapsedMs <= MAX_EPISODE_MS) {
                event = new JSONObject().put("schemaVersion", 1).put("eventId", token()).put("complete", true)
                        .put("reason", "observed_idle_grinding_idle").put("source", Mt80Selection.EVENT_SOURCE)
                        .put("startedAtMs", start.atMs).put("endedAtMs", sample.atMs).put("durationMs", sample.atMs - start.atMs)
                        .put("parameters", start.parameters()).put("parameterChanges", changes)
                        .put("beanId", startBean == null ? JSONObject.NULL : startBean);
            }
            clearEpisode();
        } else {
            interrupt();
            return null;
        }
        previous = sample;
        return event;
    }

    static String token() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        char[] chars = new char[32];
        for (int i = 0; i < bytes.length; i++) {
            chars[i * 2] = HEX[(bytes[i] & 255) >>> 4];
            chars[i * 2 + 1] = HEX[bytes[i] & 15];
        }
        return new String(chars);
    }
}
