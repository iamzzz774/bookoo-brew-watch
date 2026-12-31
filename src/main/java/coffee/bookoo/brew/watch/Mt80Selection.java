package coffee.bookoo.brew.watch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** Bounded local event journal with one-event/one-note reservations and frozen snapshots. No I/O besides Persistence. */
final class Mt80Selection {
    // Phone-compatible wire tags: the current phone reader only recognizes these local BLE formats.
    static final String EVENT_SOURCE = "motto80-phone-ble", SNAPSHOT_SOURCE = "motto80-phone-settings-snapshot";
    static final String MODEL = "BOOKOO MOTTO80";
    static final long SNAPSHOT_FRESH_MS = 3000;
    static final long MAX_SNAPSHOT_AGE_MS = 3600_000L;
    static final int MAX_CHARS = 2000000;
    private static final long LOOKBACK_MS = 600000, EDGE_MS = 3000;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final String[] EVENT_FIELDS = {"startedAtMs", "endedAtMs", "durationMs", "eventId", "parameterChanges", "confirmationId", "confirmedAtMs"};
    private final Persistence persistence;
    private State state;

    interface Persistence {
        String read();
        boolean write(String raw);
    }

    static final class JournalException extends IllegalStateException {
        private static final long serialVersionUID = 1L;
        JournalException(String message) { super(message); }
        JournalException(String message, Exception cause) { super(message, cause); }
    }

    Mt80Selection(Persistence persistence) {
        this.persistence = Objects.requireNonNull(persistence);
    }

    synchronized void add(JSONObject event) {
        State before = load();
        if (!validEvent(event)) throw new JournalException("Invalid MT80 event");
        if (event(before, event.optString("eventId")) != null) return;
        State next = before.copy();
        next.events.put(copy(event));
        commit(next);
    }

    synchronized List<JSONObject> candidates(long brewAt, String beanId) {
        List<JSONObject> result = eligible(load(), brewAt, beanId);
        for (int i = 0; i < result.size(); i++) result.set(i, copy(result.get(i)));
        return result;
    }

    synchronized JSONObject reserve(String scope, String noteId, long brewAt, String beanId,
                                    String chosenEventId, Mt80Protocol.Sample current, long now) {
        return reserve(scope, noteId, brewAt, beanId, chosenEventId, current, null, now);
    }

    synchronized JSONObject reserve(String scope, String noteId, long brewAt, String beanId,
                                    String chosenEventId, Mt80Protocol.Sample current,
                                    Mt80Protocol.Sample fallback, long now) {
        if (!nonempty(scope) || !nonempty(noteId) || brewAt < Mt80Detector.EARLIEST_MS
                || brewAt > Long.MAX_VALUE - EDGE_MS) throw new IllegalArgumentException("Invalid MT80 cup identity");
        State before = load();
        try {
            for (int i = 0; i < before.bindings.length(); i++) {
                JSONObject b = before.bindings.optJSONObject(i);
                if (!scope.equals(b.opt("scope")) || !noteId.equals(b.opt("noteId"))) continue;
                if (b.optLong("brewAt") != brewAt || !Objects.equals(beanId, nullableString(b, "beanId"))
                        || chosenEventId != null && !chosenEventId.equals(b.opt("eventId"))) {
                    throw new IllegalStateException("MT80 association already frozen");
                }
                return b.has("record") ? copy(b.optJSONObject("record"))
                        : eventRecord(event(before, b.optString("eventId")), b.optBoolean("manual"));
            }

            List<JSONObject> eligible = eligible(before, brewAt, beanId);
            JSONObject selected = null;
            if (chosenEventId != null) {
                for (JSONObject e : eligible) if (chosenEventId.equals(e.opt("eventId"))) selected = e;
                if (selected == null) throw new IllegalStateException("Selected MT80 event is unavailable");
            } else if (eligible.size() == 1 && eligible.get(0).optLong("endedAtMs") <= brewAt - EDGE_MS
                    && Objects.equals(beanId, nullableString(eligible.get(0), "beanId"))) {
                selected = eligible.get(0);
            }
            JSONObject binding = new JSONObject().put("scope", scope).put("noteId", noteId).put("brewAt", brewAt)
                    .put("beanId", beanId == null ? JSONObject.NULL : beanId);
            JSONObject result;
            if (selected != null) {
                binding.put("eventId", selected.optString("eventId")).put("manual", chosenEventId != null);
                result = eventRecord(selected, chosenEventId != null);
            } else {
                Mt80Protocol.Sample snap = null;
                if (current != null && current.atMs >= Mt80Detector.EARLIEST_MS && now >= current.atMs
                        && now - current.atMs <= SNAPSHOT_FRESH_MS) {
                    snap = current;
                } else if (fallback != null && fallback.atMs >= Mt80Detector.EARLIEST_MS && now >= fallback.atMs
                        && now - fallback.atMs <= MAX_SNAPSHOT_AGE_MS && fallback.atMs >= brewAt - LOOKBACK_MS) {
                    snap = fallback;
                }
                if (snap == null) return null;
                result = new JSONObject().put("schemaVersion", 1).put("model", MODEL).put("source", SNAPSHOT_SOURCE)
                        .put("association", "current_parameters_snapshot").put("complete", false)
                        .put("snapshotId", Mt80Detector.token()).put("capturedAtMs", snap.atMs).put("recordedAtMs", now)
                        .put("bladeGapUm", snap.bladeGapUm).put("feedingRpm", snap.feedingRpm).put("grindRpm", snap.grindRpm)
                        .put("units", units()).put("note", "设备连接后读取的当前参数；未采集完整磨豆过程。");
                binding.put("record", copy(result));
            }
            State next = before.copy();
            next.bindings.put(binding);
            commit(next);
            return result;
        } catch (JSONException e) {
            throw new JournalException("Cannot construct MT80 record", e);
        }
    }

    private static List<JSONObject> eligible(State state, long brewAt, String beanId) {
        List<JSONObject> result = new ArrayList<>();
        if (brewAt < Mt80Detector.EARLIEST_MS || brewAt > Long.MAX_VALUE - EDGE_MS) return result;
        Set<String> used = new HashSet<>();
        for (int i = 0; i < state.bindings.length(); i++) {
            JSONObject b = state.bindings.optJSONObject(i);
            if (b.has("eventId")) used.add(b.optString("eventId"));
        }
        for (int i = 0; i < state.events.length(); i++) {
            JSONObject e = state.events.optJSONObject(i);
            long ended = e.optLong("endedAtMs");
            String eventBean = nullableString(e, "beanId");
            if (ended >= brewAt - LOOKBACK_MS && ended <= brewAt + EDGE_MS
                    && (eventBean == null || eventBean.equals(beanId)) && !used.contains(e.optString("eventId"))) result.add(e);
        }
        return result;
    }

    private static JSONObject event(State state, String id) {
        for (int i = 0; i < state.events.length(); i++) {
            JSONObject e = state.events.optJSONObject(i);
            if (id.equals(e.opt("eventId"))) return e;
        }
        return null;
    }

    private static JSONObject eventRecord(JSONObject event, boolean manual) throws JSONException {
        JSONObject p = event.getJSONObject("parameters");
        return new JSONObject().put("schemaVersion", 1).put("model", MODEL).put("source", EVENT_SOURCE)
                .put("eventId", event.optString("eventId")).put("association", manual ? "phone_user_confirmed" : "phone_unique_complete")
                .put("bladeGapUm", p.optInt("bladeGap")).put("feedingRpm", p.optInt("feedingRpm")).put("grindRpm", p.optInt("grindRpm"))
                .put("startedAtMs", event.optLong("startedAtMs")).put("endedAtMs", event.optLong("endedAtMs"))
                .put("durationMs", event.optLong("durationMs")).put("deviceReportedParameters", copy(p))
                .put("parameterChanges", new JSONArray(event.getJSONArray("parameterChanges").toString())).put("units", units());
    }

    private static JSONObject units() throws JSONException {
        return new JSONObject().put("bladeGap", "μm").put("feedingRpm", "rpm").put("grindRpm", "rpm");
    }

    private State load() {
        if (state != null) return state;
        final String raw;
        try { raw = persistence.read(); }
        catch (RuntimeException e) { throw new JournalException("Cannot read MT80 journal", e); }
        if (raw == null) return state = new State(new JSONArray(), new JSONArray());
        if (raw.length() > MAX_CHARS) throw corrupt();
        try {
            JSONObject data = Mt80Protocol.decode(raw);
            State loaded = new State(data.getJSONArray("events"), data.getJSONArray("bindings"));
            validate(loaded);
            return state = loaded;
        } catch (JSONException | Mt80Protocol.FormatException e) {
            throw new JournalException("MT80 journal is corrupt; not reset", e);
        }
    }

    private void commit(State next) {
        try {
            String raw = new JSONObject().put("events", next.events).put("bindings", next.bindings).toString();
            if (raw == null || raw.length() > MAX_CHARS) throw new JournalException("MT80 journal is too large");
            boolean saved;
            try { saved = persistence.write(raw); }
            catch (RuntimeException e) { throw new JournalException("MT80 journal could not be saved", e); }
            if (!saved) throw new JournalException("MT80 journal could not be saved");
            state = next;
        } catch (JSONException e) {
            throw new JournalException("MT80 journal could not be encoded", e);
        }
    }

    private static void validate(State s) throws JSONException {
        Set<String> events = new HashSet<>(), used = new HashSet<>(), keys = new HashSet<>();
        for (int i = 0; i < s.events.length(); i++) {
            JSONObject e = s.events.optJSONObject(i);
            if (!validEvent(e) || !events.add(e.optString("eventId"))) throw corrupt();
        }
        for (int i = 0; i < s.bindings.length(); i++) {
            JSONObject b = s.bindings.optJSONObject(i);
            if (b == null || !nonempty(b.opt("scope")) || !nonempty(b.opt("noteId")) || !validBean(b)
                    || timestamp(b, "brewAt") < Mt80Detector.EARLIEST_MS
                    || !keys.add(new JSONArray().put(b.getString("scope")).put(b.getString("noteId")).toString())) throw corrupt();
            if (b.has("record")) {
                if (!validSnapshot(b.optJSONObject("record")) || b.has("eventId")) throw corrupt();
            } else {
                String id = b.optString("eventId");
                if (!events.contains(id) || !used.add(id) || !(b.opt("manual") instanceof Boolean)) throw corrupt();
            }
        }
    }

    private static boolean validEvent(JSONObject e) {
        if (e == null || !EVENT_SOURCE.equals(e.opt("source")) || !"observed_idle_grinding_idle".equals(e.opt("reason"))
                || !Boolean.TRUE.equals(e.opt("complete")) || timestamp(e, "schemaVersion") != 1
                || !validId(e.opt("eventId")) || !validBean(e) || !Mt80Protocol.validParameters(e.optJSONObject("parameters"), "bladeGap")) return false;
        long start = timestamp(e, "startedAtMs"), end = timestamp(e, "endedAtMs"), duration = timestamp(e, "durationMs");
        if (start < Mt80Detector.EARLIEST_MS || end <= start || end - start != duration || duration > Mt80Detector.MAX_EPISODE_MS) return false;
        JSONArray changes = e.optJSONArray("parameterChanges");
        if (changes == null) return false;
        long previous = start;
        for (int i = 0; i < changes.length(); i++) {
            JSONObject change = changes.optJSONObject(i);
            if (change == null || !Mt80Protocol.validParameters(change.optJSONObject("parameters"), "bladeGap")) return false;
            long observed = timestamp(change, "observedAtMs");
            if (observed <= previous || observed >= end) return false;
            previous = observed;
        }
        return true;
    }

    private static boolean validSnapshot(JSONObject r) {
        if (r == null || !SNAPSHOT_SOURCE.equals(r.opt("source")) || !MODEL.equals(r.opt("model"))
                || !"current_parameters_snapshot".equals(r.opt("association")) || !Boolean.FALSE.equals(r.opt("complete"))
                || timestamp(r, "schemaVersion") != 1 || !validId(r.opt("snapshotId")) || !Mt80Protocol.validParameters(r, "bladeGapUm")) return false;
        for (String k : EVENT_FIELDS) if (r.has(k)) return false;
        long captured = timestamp(r, "capturedAtMs"), recorded = timestamp(r, "recordedAtMs");
        JSONObject u = r.optJSONObject("units");
        return captured >= Mt80Detector.EARLIEST_MS && recorded >= captured && recorded - captured <= 3600000
                && u != null && "μm".equals(u.opt("bladeGap")) && "rpm".equals(u.opt("feedingRpm")) && "rpm".equals(u.opt("grindRpm"))
                && (!r.has("note") || r.opt("note") instanceof String);
    }

    private static boolean validBean(JSONObject o) { return o.isNull("beanId") || o.opt("beanId") instanceof String; }
    private static String nullableString(JSONObject o, String key) { return o.isNull(key) ? null : o.optString(key); }
    private static boolean nonempty(Object o) { return o instanceof String && !((String) o).isEmpty(); }
    private static boolean validId(Object id) { return id instanceof String && ID.matcher((String) id).matches(); }
    private static long timestamp(JSONObject object, String key) {
        Object value = object.opt(key);
        return Mt80Protocol.integer(value) ? ((Number) value).longValue() : -1;
    }
    private static JSONObject copy(JSONObject o) {
        try { return new JSONObject(o.toString()); }
        catch (JSONException e) { throw new JournalException("Cannot copy MT80 JSON", e); }
    }
    private static JournalException corrupt() { return new JournalException("MT80 journal is corrupt; not reset"); }

    private static final class State {
        final JSONArray events, bindings;
        State(JSONArray events, JSONArray bindings) { this.events = events; this.bindings = bindings; }
        State copy() {
            JSONArray copiedEvents = new JSONArray(), copiedBindings = new JSONArray();
            for (int i = 0; i < events.length(); i++) copiedEvents.put(events.opt(i));
            for (int i = 0; i < bindings.length(); i++) copiedBindings.put(bindings.opt(i));
            return new State(copiedEvents, copiedBindings);
        }
    }
}
