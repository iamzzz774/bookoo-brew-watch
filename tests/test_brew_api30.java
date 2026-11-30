package coffee.bookoo.brew.watch;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Self-targeting instrumentation; the probe app and all real data stay untouched. */
public final class test_brew_api30 extends Instrumentation {
    private static final long WALL = 1_773_123_456_789L, START = 100_000L;
    private static final String SCOPE = "synthetic-only", CRASH = "crash-fixture.db";
    private Context ctx;
    private String phase;
    private int checks, scenarios;

    @Override public void onCreate(Bundle args) {
        phase = args.getString("phase", "suite");
        start();
    }

    @Override public void onStart() {
        Bundle output = new Bundle();
        try {
            ctx = getTargetContext().getApplicationContext();
            check("coffee.bookoo.brew.watch.localtest".equals(ctx.getPackageName()), "isolated package");
            switch (phase) {
                case "suite":
                    scenario("platform HTTPS recognizes PATCH", this::platformPatch);
                    scenario("scoped beans and rollback", this::beans);
                    scenario("synthetic sampling and exact cup shape", this::sampling);
                    scenario("stale and capped End", this::staleAndCap);
                    scenario("active/interrupted discard", this::discard);
                    scenario("checkpoint rollback and retry", this::checkpointFailure);
                    scenario("seal rolls back cup and draft together", this::sealFailure);
                    scenario("full queue and partial recovery", this::fullQueue);
                    scenario("uploaded-only pruning", this::prune);
                    scenario("bounded large cup payloads", this::byteLimits);
                    scenario("concurrent network ACK and session finish", this::concurrentAck);
                    scenario("corrupt rows are neither cleared nor ACKed", this::badRows);
                    scenario("invalid SQLite file is not reset", this::badFile);
                    break;
                case "seed": scenario("checkpoint before process death", this::seed); break;
                case "recover": scenario("recover in a new process", this::recover); break;
                default: throw new IllegalArgumentException("Unknown phase");
            }
            output.putString("result", "PASS " + phase + ": " + scenarios + " scenarios, " + checks + " assertions");
            output.putInt("pid", android.os.Process.myPid());
            finish(Activity.RESULT_OK, output);
        } catch (Throwable failure) {
            output.putString("result", "FAIL " + phase + ": " + android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, output);
        }
    }

    private void platformPatch() throws Exception {
        javax.net.ssl.HttpsURLConnection c=(javax.net.ssl.HttpsURLConnection)
            new java.net.URL("https://isolated.invalid/rest/v1/coffee_beans").openConnection();
        try {
            c.setRequestMethod("PATCH");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(16);
            check("PATCH".equals(c.getRequestMethod()),"native HTTPS stack supports PATCH without opening network");
        } finally { c.disconnect(); }
        check(java.time.OffsetDateTime.parse("2026-11-16T05:42:29.895588+00:00").toInstant()
            .getNano()==895588000,"native microsecond CAS timestamp");
    }

    private void beans() throws Exception {
        String db = "beans.db";
        BrewStore store = fresh(db);
        JSONObject synthetic = bean("fixture/\"{[]}", "合成 dummy ☕");
        synthetic.put("secret", "test-token-that-must-not-be-persisted");
        store.replaceBeans(SCOPE, new JSONArray().put(synthetic));
        store.replaceBeans("other", new JSONArray().put(new JSONObject().put("id", 3).put("name", "Other")));
        synthetic.put("name", "changed caller input");
        JSONObject read = new BrewStore(ctx, db).beans(SCOPE).getJSONObject(0);
        check("合成 dummy ☕".equals(read.getString("name")) && !read.has("secret") && read.length() == 4,
                "snapshot copied and allowlisted");
        check(store.beans("other").getJSONObject(0).getLong("id") == 3, "numeric bean ID preserved");
        check(store.beans("other").getJSONObject(0).isNull("remaining"), "missing remaining preserved as null");
        check(store.beans("missing").length() == 0, "missing scope is empty");
        fails(IllegalArgumentException.class, () -> store.replaceBeans(SCOPE, new JSONArray().put(synthetic).put(synthetic)));
        fails(IllegalArgumentException.class, () -> store.replaceBeans(SCOPE, new JSONArray().put(new JSONObject())));
        sql(db, "CREATE TRIGGER beans_fail AFTER UPDATE ON beans BEGIN SELECT RAISE(ABORT, 'fixture'); END");
        fails(RuntimeException.class, () -> store.replaceBeans(SCOPE, new JSONArray()));
        check(read.toString().equals(store.beans(SCOPE).getJSONObject(0).toString()), "failed replacement rolled back");
        sql(db, "DROP TRIGGER beans_fail");
        JSONArray many = new JSONArray();
        for (int i = 0; i < BrewStore.MAX_BEANS; i++) many.put(bean("fixture" + i, "Bean"));
        store.replaceBeans(SCOPE, many);
        check(store.beans(SCOPE).length() == 1000, "1000 beans accepted");
        many.put(bean("excess", "Extra"));
        fails(IllegalArgumentException.class, () -> store.replaceBeans(SCOPE, many));
        check(store.beans(SCOPE).length() == 1000, "overflow leaves prior beans intact");
    }

    private void sampling() throws Exception {
        BrewStore store = fresh("sample.db");
        BrewSession session = new BrewSession(store);
        JSONObject bean = bean("fixture", "Original name");
        session.begin(SCOPE, bean, 15.5, 94, "Dripper", 40, WALL, START);
        bean.put("name", "Mutated");
        store.replaceBeans(SCOPE, new JSONArray().put(bean));
        check(session.isRecording() && !session.hasInterrupted(), "active not interrupted");
        check(session.netG(32.5) == -7.5, "signed virtual tare");
        check(session.elapsedMs(START - 2) == 0 && session.elapsedMs(START + 177) == 177, "monotonic elapsed");
        session.sample(START - 1, 39, 0);
        session.sample(START + 170, 39, 0);
        session.sample(START + 170, 42, 0);
        session.sample(START + 369, 42, 0);
        session.sample(START + 370, Double.NaN, 1);
        session.sample(START + 370, 22, Double.POSITIVE_INFINITY);
        session.sample(START + 370, 42, -1.25);
        session.sample(START + 340, 42, 0);
        session.sample(START + 4250, Double.MAX_VALUE, -Double.MAX_VALUE);
        check(session.sampleCount() == 3, "keep only real finite frames at <=5Hz");
        fails(IllegalArgumentException.class, () -> session.finish(START + 4249));
        JSONObject cup = session.finish(START + 4500);
        check(cup.length() == 10 && !cup.has("uploaded"), "exact cup shape");
        String id = cup.getString("id");
        check(id.matches("bookoo-(0|[1-9][0-9]{0,38})") && new BigInteger(id.substring(7)).bitLength() <= 128, "unsigned ID");
        check(SCOPE.equals(cup.getString("scope")) && cup.getLong("startedAtMs") == WALL
                && cup.getDouble("doseG") == 15.5 && cup.getInt("tempC") == 94
                && "Dripper".equals(cup.getString("dripper")), "frozen start metadata");
        check("Original name".equals(cup.getJSONObject("bean").getString("name")), "bean snapshot frozen");
        check(!cup.getBoolean("partial") && cup.getLong("elapsedMs") == 4500, "fresh finish uses requested End");
        row(cup, 0, 170, -1, 0);
        row(cup, 1, 370, 2, -1.25);
        row(cup, 2, 4250, 20000, -1000);
        check(!session.isRecording() && !session.hasInterrupted() && session.sampleCount() == 0, "sealed draft removed");
        check(cup.toString().equals(store.pending().getJSONObject(0).toString()), "exact cup queued without upload metadata");
        check(!store.history().getJSONObject(0).getBoolean("uploaded"), "pending history flag");
        store.saveCup(cup);
        check(store.pending().length() == 1, "idempotent save");
        JSONObject different = new JSONObject(cup.toString()).put("doseG", 16);
        fails(IllegalArgumentException.class, () -> store.saveCup(different));
        JSONObject invalid = new JSONObject(cup.toString()).put("partial", "false");
        fails(IllegalArgumentException.class, () -> store.saveCup(invalid));
        JSONObject tooLargeId = new JSONObject(cup.toString()).put("id", "bookoo-340282366920938463463374607431768211456");
        fails(IllegalArgumentException.class, () -> store.saveCup(tooLargeId));
        store.markUploaded(id);
        store.markUploaded(id);
        store.saveCup(cup);
        check(store.pending().length() == 0 && store.history().getJSONObject(0).getBoolean("uploaded"), "ACK not reversed by retries");
    }

    private void staleAndCap() throws Exception {
        BrewSession session = new BrewSession(fresh("stale.db"));
        start(session);
        session.sample(START, 2, 0);
        session.sample(START + 5000, 4, 0);
        JSONObject stale = session.finish(START + 7501);
        check(stale.getBoolean("partial") && stale.getLong("elapsedMs") == 5000, "stale End cuts at last actual sample");
        check(stale.getJSONArray("samples").length() == 2, "no gap interpolation");
        start(session);
        session.sample(START, 2, 0);
        session.sample(START + 5000, 4, 0);
        check(!session.finish(START + 7500).getBoolean("partial"), "exact stale threshold remains fresh");
        start(session);
        session.sample(START, 2, 0);
        session.sample(START + 900000, 4, 0);
        session.sample(START + 900200, 6, 0);
        check(session.elapsedMs(START + 905000) == 900000 && session.sampleCount() == 2, "15 minute cap");
        JSONObject cap = session.finish(START + 900200);
        check(cap.getBoolean("partial") && cap.getLong("elapsedMs") == 900000, "capped recording marked partial");
    }

    private void discard() throws Exception {
        String db = "discard.db";
        BrewSession session = new BrewSession(fresh(db));
        start(session);
        session.sample(START, 10, 0);
        fails(IllegalStateException.class, () -> session.finish(START + 198));
        fails(IllegalStateException.class, session::discardInterrupted);
        check(session.isRecording() && session.sampleCount() == 1, "undersampled End leaves recording");
        session.discardActive();
        session.discardActive();
        check(!session.isRecording() && !session.hasInterrupted() && session.store().history().length() == 0,
                "explicit active discard does not queue");
        start(session);
        BrewSession restarted = new BrewSession(new BrewStore(ctx, db));
        check(restarted.hasInterrupted() && !restarted.isRecording(), "draft header survives before first frame");
        fails(IllegalStateException.class, () -> start(restarted));
        fails(IllegalStateException.class, restarted::recoverInterrupted);
        restarted.discardActive();
        check(restarted.hasInterrupted(), "discardActive cannot clear an interrupted draft");
        restarted.discardInterrupted();
        check(!restarted.hasInterrupted() && restarted.recoverInterrupted() == null && restarted.store().history().length() == 0,
                "explicit interrupted discard does not queue");
    }

    private void checkpointFailure() throws Exception {
        String db = "checkpoint.db";
        BrewStore store = fresh(db);
        BrewSession session = new BrewSession(store);
        start(session);
        session.sample(START, 3, 0);
        session.sample(START + 200, 3.2, 0);
        sql(db, "CREATE TRIGGER points_fail AFTER INSERT ON draft_points WHEN NEW.ms=800 BEGIN SELECT RAISE(ABORT, 'fixture'); END");
        fails(RuntimeException.class, () -> session.sample(START + 800, 3.8, 0));
        check(session.sampleCount() == 3 && store.readDraft().points.size() == 1, "failed batch leaves old checkpoint and live tail");
        sql(db, "DROP TRIGGER points_fail");
        session.sample(START + 1000, 4, 0);
        check(store.readDraft().points.size() == 4, "next valid frame retries entire checkpoint");
    }

    private void sealFailure() throws Exception {
        String db = "seal.db";
        BrewStore store = fresh(db);
        BrewSession session = new BrewSession(store);
        start(session);
        session.sample(START, 10, 0);
        session.sample(START + 220, 20, 2);
        String id = store.readDraft().header.getString("id");
        sql(db, "CREATE TRIGGER seal_fail BEFORE DELETE ON draft BEGIN SELECT RAISE(ABORT, 'fixture'); END");
        fails(RuntimeException.class, () -> session.finish(START + 300));
        check(store.pending().length() == 0 && session.isRecording(), "failed seal does not queue a phantom cup");
        check(store.readDraft().points.size() == 2, "failed seal rolls back point deletion and retains final tail");
        sql(db, "DROP TRIGGER seal_fail");
        check(id.equals(session.finish(START + 300).getString("id")) && store.pending().length() == 1, "retry keeps same ID");
    }

    private void fullQueue() throws Exception {
        String db = "full.db";
        BrewStore store = fresh(db);
        for (int i = 1; i <= 100; i++) store.saveCup(fixtureCup(i));
        BrewSession session = new BrewSession(store);
        start(session);
        session.sample(START, 0.24, 0.3);
        session.sample(START + 220, 1, -0.2);
        String id = store.readDraft().header.getString("id");
        fails(IllegalStateException.class, () -> session.finish(START + 250));
        BrewSession restarted = new BrewSession(new BrewStore(ctx, db));
        check(session.isRecording() && restarted.hasInterrupted() && store.pending().length() == 100,
                "full queue retains both draft and pending cups");
        fails(IllegalStateException.class, restarted::recoverInterrupted);
        store.markUploaded("bookoo-1");
        JSONObject saved = restarted.recoverInterrupted();
        check(id.equals(saved.getString("id")) && saved.getBoolean("partial") && saved.getLong("elapsedMs") == 220,
                "explicit recovery keeps ID and cuts at checkpointed data");
        row(saved, 1, 220, 1, -0.2);
        check(!restarted.hasInterrupted() && store.pending().length() == 100
                && store.history().getJSONObject(0).getString("id").equals(id), "recovered cup added exactly once");
    }

    private void prune() throws Exception {
        BrewStore store = fresh("prune.db");
        store.saveCup(fixtureCup(0));
        for (int i = 1; i <= 101; i++) {
            store.saveCup(fixtureCup(i));
            store.markUploaded("bookoo-" + i);
        }
        store.markUploaded("bookoo-1");
        JSONArray history = store.history();
        check(history.length() == 101 && "bookoo-101".equals(history.getJSONObject(0).getString("id")), "newest history first");
        check("bookoo-2".equals(history.getJSONObject(99).getString("id")), "oldest ACKed cup pruned");
        check("bookoo-0".equals(history.getJSONObject(100).getString("id"))
                && !history.getJSONObject(100).getBoolean("uploaded") && store.pending().length() == 1, "pending never pruned");
    }

    private void byteLimits() throws Exception {
        String db = "bytes.db";
        BrewStore store = fresh(db);
        JSONArray longCurve = new JSONArray();
        for (long ms = 0; ms <= 900_000; ms += 200) {
            longCurve.put(new JSONArray().put(ms).put(123.12345678901234).put(1.1234567890123456));
        }
        int written = 0;
        while (written < 20) {
            JSONObject cup = fixtureCup(++written).put("elapsedMs", 900_000).put("samples", longCurve);
            try {
                store.saveCup(cup);
            } catch (IllegalStateException full) {
                check(full.getMessage().contains("full"), "large payloads hit queue byte budget");
                written--;
                break;
            }
        }
        check(written > 1 && written < 20 && Integer.toString(written).equals(query(db, "SELECT count(*) FROM cups")),
                "byte overflow retains all successful writes");
        for (int i = 2; i <= written; i++) store.markUploaded("bookoo-" + i);
        check(store.pending().length() == 1 && "bookoo-1".equals(store.pending().getJSONObject(0).getString("id")),
                "byte pruning is also uploaded-only");
        check(store.history().length() < written && Long.parseLong(query(db,
                "SELECT sum(length(CAST(payload AS BLOB))) FROM cups WHERE uploaded=1")) <= 1_000_000,
                "uploaded byte budget prunes older uploaded cups");
    }

    private void concurrentAck() throws Exception {
        String db = "concurrent.db";
        BrewStore store = fresh(db);
        store.saveCup(fixtureCup(1));
        BrewSession session = new BrewSession(store);
        start(session);
        session.sample(START, 0, 0);
        session.sample(START + 220, 2, 0);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch ready = new CountDownLatch(1);
        try {
            Future<?> ack = executor.submit(() -> {
                ready.countDown();
                store.markUploaded("bookoo-1");
                new BrewStore(ctx, db).markUploaded("bookoo-1");
            });
            check(ready.await(5, TimeUnit.SECONDS), "worker began");
            String id = session.finish(START + 240).getString("id");
            ack.get(5, TimeUnit.SECONDS);
            check(store.pending().length() == 1 && id.equals(store.pending().getJSONObject(0).getString("id")), "finish survived ACK");
            check(store.history().length() == 2 && store.history().getJSONObject(1).getBoolean("uploaded"), "ACK survived finish");
        } finally {
            executor.shutdownNow();
        }
    }

    private void badRows() throws Exception {
        String db = "rows.db";
        BrewStore store = fresh(db);
        store.replaceBeans(SCOPE, new JSONArray().put(bean("fixture", "Bean")));
        sql(db, "UPDATE beans SET payload='[]unexpected'");
        fails(IllegalStateException.class, () -> store.beans(SCOPE));
        fails(IllegalStateException.class, () -> store.replaceBeans(SCOPE, new JSONArray()));
        check("[]unexpected".equals(query(db, "SELECT payload FROM beans")), "corrupt bean text not overwritten");
        store.saveCup(fixtureCup(1));
        sql(db, "UPDATE cups SET payload='{}'");
        fails(IllegalStateException.class, store::pending);
        fails(IllegalStateException.class, () -> store.markUploaded("bookoo-1"));
        fails(IllegalStateException.class, () -> store.saveCup(fixtureCup(1)));
        check("0:{}".equals(query(db, "SELECT uploaded || ':' || payload FROM cups")), "bad cup retained unACKed");
        BrewSession session = new BrewSession(store);
        start(session);
        session.sample(START, 0, 0);
        sql(db, "UPDATE draft_points SET flow='bad'");
        BrewSession restarted = new BrewSession(new BrewStore(ctx, db));
        check(restarted.hasInterrupted(), "corrupt samples do not hide the draft indicator");
        fails(IllegalStateException.class, restarted::recoverInterrupted);
        check("bad".equals(query(db, "SELECT flow FROM draft_points")), "bad checkpoint retained");
    }

    private void badFile() throws Exception {
        String db = "invalid-file.db";
        ctx.deleteDatabase(db);
        File file = ctx.getDatabasePath(db);
        byte[] invalid = new byte[1024];
        Arrays.fill(invalid, (byte) 'A');
        try (FileOutputStream out = new FileOutputStream(file)) { out.write(invalid); }
        BrewStore store = new BrewStore(ctx, db);
        fails(RuntimeException.class, store::history);
        check(Arrays.equals(invalid, Files.readAllBytes(file.toPath())), "malformed database file retained byte-for-byte");
    }

    private void seed() throws Exception {
        BrewSession session = new BrewSession(fresh(CRASH));
        start(session);
        session.sample(START, 0, 0);
        session.sample(START + 200, 0.1, 0);
        session.sample(START + 800, 0.8, 0);
        session.sample(START + 1000, 1, 0);
        session.sample(START + 1400, 1.4, 0);
        check(session.sampleCount() == 5 && session.store().readDraft().points.size() == 3,
                "only <800ms of accepted sample history remains uncheckpointed");
        check(session.store().history().length() == 0, "no auto-finalized cup before force-stop");
        String id = session.store().readDraft().header.getString("id");
        try (FileOutputStream out = ctx.openFileOutput("fixture-id", Context.MODE_PRIVATE)) {
            out.write(id.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void recover() throws Exception {
        BrewSession session = new BrewSession(new BrewStore(ctx, CRASH));
        check(!session.isRecording() && session.hasInterrupted() && session.store().history().length() == 0,
                "after process loss draft offered, not auto-saved");
        String id = new String(Files.readAllBytes(new File(ctx.getFilesDir(), "fixture-id").toPath()), StandardCharsets.UTF_8);
        JSONObject saved = session.recoverInterrupted();
        check(id.equals(saved.getString("id")) && saved.getBoolean("partial") && saved.getLong("elapsedMs") == 800,
                "checkpoint recovered with original stable ID and time");
        check(saved.getJSONArray("samples").length() == 3, "no invented/repeated tail samples");
        row(saved, 2, 800, 0.8, 0);
        check(!session.hasInterrupted() && session.recoverInterrupted() == null && session.store().pending().length() == 1,
                "recover saves once");
    }

    private void scenario(String label, Checked work) throws Exception {
        try { work.run(); } catch (Throwable failure) { throw new AssertionError(label, failure); }
        scenarios++;
    }

    private void row(JSONObject cup, int index, long ms, double net, double flow) throws Exception {
        JSONArray row = cup.getJSONArray("samples").getJSONArray(index);
        check(row.length() == 3 && row.getLong(0) == ms && row.getDouble(1) == net && row.getDouble(2) == flow,
                "sample point " + index);
    }

    private BrewStore fresh(String db) {
        ctx.deleteDatabase(db);
        return new BrewStore(ctx, db);
    }

    private static void start(BrewSession session) throws Exception {
        session.begin(SCOPE, bean("fixture", "Bean"), 15, 94, "Dripper", 0, WALL, START);
    }

    private static JSONObject bean(String id, String name) throws Exception {
        return new JSONObject().put("id", id).put("name", name).put("roaster", "Mock").put("remaining", 100);
    }

    private static JSONObject fixtureCup(int id) throws Exception {
        return new JSONObject().put("id", "bookoo-" + id).put("scope", SCOPE)
                .put("startedAtMs", WALL).put("elapsedMs", 250).put("doseG", 15).put("tempC", 94).put("dripper", "Dripper")
                .put("bean", bean("fixture", "Bean")).put("partial", false)
                .put("samples", new JSONArray().put(new JSONArray().put(0).put(0).put(0))
                        .put(new JSONArray().put(230).put(2).put(1)));
    }

    private void sql(String db, String sql) {
        try (SQLiteDatabase handle = ctx.openOrCreateDatabase(db, Context.MODE_PRIVATE, null)) { handle.execSQL(sql); }
    }

    private String query(String db, String sql) {
        try (SQLiteDatabase handle = ctx.openOrCreateDatabase(db, Context.MODE_PRIVATE, null);
             Cursor cursor = handle.rawQuery(sql, null)) {
            if (!cursor.moveToFirst()) throw new AssertionError("Missing fixture row");
            return cursor.getString(0);
        }
    }

    private void check(boolean passed, String label) {
        if (!passed) throw new AssertionError(label);
        checks++;
    }

    private void fails(Class<? extends Throwable> type, Checked work) throws Exception {
        try { work.run(); } catch (Throwable failure) {
            if (!type.isInstance(failure)) throw new AssertionError("Unexpected failure", failure);
            checks++;
            return;
        }
        throw new AssertionError("Expected " + type.getSimpleName());
    }

    private interface Checked { void run() throws Exception; }
}
