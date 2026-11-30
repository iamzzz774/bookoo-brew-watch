package coffee.bookoo.brew.watch;

import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Host assertions; only org.json needs its real implementation on the JVM. */
final class WatchNoteTest {
    private static final String ID = "bookoo-340282366920938463463374607431768211455";
    private static final long START = 1735689600123L;
    private static int checks;

    public static void main(String[] args) throws Exception {
        Locale saved = Locale.getDefault();
        Locale.setDefault(Locale.GERMANY);
        try {
            shape();
            gapsAndCleanup();
            partialAndRejected();
            axis();
        } finally {
            Locale.setDefault(saved);
        }
        System.out.println("WatchNote: " + checks + " host checks passed");
    }

    private static void shape() throws Exception {
        JSONObject cup = cup(false, 12125, new double[][]{
            {100, -0.8, -0.1}, {1200, 10, 3.45}, {2900, 19, 2.1},
            {4700, 40, 5}, {6800, 65, 3}, {8900, 80, 2},
            {11500, 91.7, 0.15}, {11800, 91.8, 0.04}, {11900, 180, 80}
        });
        cup.put("bean", new JSONObject().put("id", "test-bean").put("name", "Fixture bean")
                .put("roaster", "Fixture roaster").put("remaining", 80));
        String original = cup.toString();
        WatchNote.Prepared prepared = WatchNote.prepare(cup);
        JSONObject note = prepared.note;
        equal(original, cup.toString());
        equal(ID, note.getString("id"));
        equal(START, note.get("timestamp"));
        equal(START, note.get("updatedAt"));
        equal(12, note.getInt("totalTime"));
        check(note.get("totalTime") instanceof Number);
        equal("BOOKOO Themis", note.getString("equipment"));
        equal("手冲 / Pour-over", note.getString("method"));
        equal(0, note.getInt("rating"));
        equal(0, note.getJSONObject("taste").length());
        JSONObject params = note.getJSONObject("params");
        equal("15.5 g", params.getString("coffee"));
        equal("91.8 g", params.getString("water"));
        equal("1:5.9", params.getString("ratio"));
        equal("93℃", params.getString("temp"));
        equal("BOOKOO 手冲\n水温 93℃ · 滤杯 V60\n平均流速 2.6 g/s\n出液 91.8 g / 0:12 / 1:5.9",
              note.getString("notes"));
        equal("test-bean", note.getString("beanId"));
        JSONObject bean = note.getJSONObject("coffeeBeanInfo");
        equal("Fixture bean", bean.getString("name"));
        equal("Fixture roaster", bean.getString("roaster"));
        check(!bean.has("remaining") && !bean.has("roastLevel"));
        JSONObject bookoo = note.getJSONObject("bookoo");
        equal("bookoo-app", bookoo.getString("source"));
        equal(1, bookoo.getInt("schemaVersion"));
        equal("BOOKOO Themis", bookoo.getString("scale"));
        equal("watch", bookoo.getString("origin"));
        equal(ID, bookoo.getString("watchCupId"));
        equal(12125L, bookoo.getLong("elapsedMs"));
        check(!bookoo.getBoolean("partial"));
        check(!note.has("source"));
        for (String local : new String[]{"scope", "samples", "bookooDeducted",
                "bookooDeductionAttempted", "bookooDeductionError", "mt80Request"}) {
            check(!note.has(local) && !bookoo.has(local));
        }
        cup.getJSONObject("bean").put("id", 1735689600124L);
        equal(1735689600124L, WatchNote.prepare(cup).note.get("beanId"));
    }

    private static void gapsAndCleanup() throws Exception {
        JSONObject cup = cup(true, 15000, new double[][]{
            {500, -0.6, -1}, {3000, 25, 20}, {5501, 96, 2}, {6400, 150, 2},
            {7000, 97, -0.1}, {8500, 800, -20.01}, {10300, 98, 0.1}
        });
        WatchNote.Prepared p = WatchNote.prepare(cup);
        equal(5, p.samples.size());
        equal(500L, p.samples.get(0).ms);
        equal(-0.6, p.samples.get(0).grams);
        equal(0.0, p.samples.get(0).plotValue(false));
        equal(0.0, p.samples.get(0).plotValue(true));
        check(WatchNote.connect(p.samples.get(0), p.samples.get(1)));  // exactly 2.5 s
        check(!WatchNote.connect(p.samples.get(1), p.samples.get(2))); // 2.501 s
        check(WatchNote.connect(p.samples.get(2), p.samples.get(3)));  // short despiked span
        check(!WatchNote.connect(p.samples.get(3), p.samples.get(4))); // no bridge over discarded spike
        equal(7, cup.getJSONArray("samples").length());
        equal(-0.6, cup.getJSONArray("samples").getJSONArray(0).getDouble(1));
        equal(6400L, cup.getJSONArray("samples").getJSONArray(3).getLong(0));
    }

    private static void partialAndRejected() throws Exception {
        JSONObject partial = WatchNote.prepare(cup(true, 18000, new double[][]{
            {12000, 100, 0.1}, {12300, 100.1, 0.05}
        })).note;
        check(partial.getJSONObject("bookoo").getBoolean("partial"));
        check(partial.getString("notes").contains("记录不完整") && partial.getString("notes").contains("出液未确认"));
        check(!partial.getJSONObject("params").has("water") && !partial.getJSONObject("params").has("ratio"));
        check(!partial.has("beanId") && !partial.has("coffeeBeanInfo"));
        equal(0, WatchNote.prepare(cup(true, 3000, new double[][]{})).samples.size());
        JSONObject missingSettings = cup(true, 0, new double[][]{});
        missingSettings.put("tempC", JSONObject.NULL).put("doseG", 0).put("dripper", "");
        equal(0, WatchNote.prepare(missingSettings).note.getJSONObject("params").length());
        withoutYield(cup(false, 18000, new double[][]{{12000, 100, 0.1}, {12300, 101, 0.05}})); // stale tail
        withoutYield(cup(false, 5000, new double[][]{{1000, 100, 0.1}, {3501, 100, 0.1}})); // gap at tail
        withoutYield(cup(false, 5000, new double[][]{{4000, 100, 0.1}, {4200, 135, 1.5}})); // still pouring
        withoutYield(cup(false, 5000, new double[][]{{4000, 100, 0.1}, {4200, -1, -0.1}})); // unloaded scale
        withoutYield(cup(false, 5000, new double[][]{{4000, -1, -0.1}, {4200, -1, -0.1}})); // no invented 0g
        withoutYield(cup(false, 5000, new double[][]{{4000, 3050, 0}, {4200, 3050, 0}})); // invalid amount
        withoutYield(cup(false, 5000, new double[][]{{4000, 100, 30}, {4200, 110, 40}})); // all spikes
        withoutYield(cup(false, 5000, new double[][]{{4200, 100, 0.1}, {4200, 100, 0.1}})); // no distinct end readings
        rejected(cup(false, 5000, new double[][]{{4300, 100, 0.1}, {4200, 100, 0.1}})); // time reversed
        rejected(cup(true, 1500, new double[][]{{1600, 1, 1}})); // sample after cup
        rejected(cup(true, 1, new double[][]{}).put("id", "bookoo-340282366920938463463374607431768211456"));
        rejected(cup(true, 1, new double[][]{}).put("id", "bookoo-+2"));
        JSONObject leadingZero = cup(true, 1, new double[][]{}).put("id", "bookoo-001");
        equal("bookoo-001", WatchNote.prepare(leadingZero).note.getString("id"));
        rejected(cup(true, 1, new double[][]{}).put("startedAtMs", "1735689600123"));
        rejected(cup(true, 1, new double[][]{}).put("partial", "true"));
        rejected(cup(true, 1, new double[][]{}).put("elapsedMs", 1.5));
        rejected(cup(true, 1, new double[][]{}).put("samples", new JSONArray().put(new JSONArray().put(0).put(1))));
        rejected(cup(true, 1, new double[][]{}).put("samples", new JSONArray().put(new JSONArray().put(0).put(1).put("2"))));
    }

    private static void axis() {
        equal("0", WatchNote.axisLabel(0, 60000));
        equal("60", WatchNote.axisLabel(60, 60000));
        equal("0:10", WatchNote.axisLabel(10, 60001));
        equal("1:00", WatchNote.axisLabel(60, 60001));
        equal("1:30", WatchNote.axisLabel(90, 125000));
        equal("60:01", WatchNote.axisLabel(3601, 4200000));
    }

    private static JSONObject cup(boolean partial, long elapsed, double[][] rows) throws JSONException {
        JSONArray samples = new JSONArray();
        for (double[] row : rows) samples.put(new JSONArray().put((long) row[0]).put(row[1]).put(row[2]));
        return new JSONObject().put("id", ID).put("scope", "synthetic-scope")
                .put("startedAtMs", START).put("elapsedMs", elapsed).put("doseG", 15.5)
                .put("tempC", 93).put("dripper", " V60 ").put("bean", JSONObject.NULL)
                .put("samples", samples).put("partial", partial);
    }

    private static void withoutYield(JSONObject cup) throws Exception {
        JSONObject note=WatchNote.prepare(cup).note;
        check(!note.getJSONObject("bookoo").getBoolean("partial"));
        check(note.getString("notes").contains("出液未确认"));
        check(!note.getJSONObject("params").has("water") && !note.getJSONObject("params").has("ratio"));
        check(note.getJSONObject("params").has("coffee"));
    }

    private static void rejected(JSONObject cup) throws Exception {
        String original = cup.toString();
        try {
            WatchNote.prepare(cup);
            throw new AssertionError("Unusable input was accepted");
        } catch (JSONException expected) {
            equal(original, cup.toString());
        }
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("check #" + (checks + 1));
        checks++;
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("expected " + expected + ", got " + actual);
        checks++;
    }
}
