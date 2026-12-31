package coffee.bookoo.brew.watch;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Offline; run against the platform implementations of JsonReader and org.json. */
public final class Mt80OfflineTest {
    private static final long T = 1760000000000L;
    private static int checks;

    public static void main(String[] args) throws Exception {
        protocol();
        episodes();
        selection();
        journalCapacity();
        lifecycle();
        verifiedPeerReconnect();
        fallbackSnapshot();
        retryPolicy();
        System.out.println(checks + " offline MT80 assertions passed");
    }

    private static void protocol() throws Exception {
        Mt80Protocol parser = new Mt80Protocol();
        byte[][] hello = Mt80Protocol.appHello();
        eq(4, hello.length);
        byte[] joined = new byte[43];
        int n = 0;
        for (byte[] part : hello) {
            check(part.length <= 20 && part[0] == (byte) 0xa5 && part[1] == 1);
            eq(0, part[2] | part[3]);
            eq(joined.length, part[4] & 255);
            eq(n, part[6] & 255);
            System.arraycopy(part, 8, joined, n, part.length - 8);
            n += part.length - 8;
        }
        eq("{\"request\":{\"appHello\":{\"op\":\"handshake\"}}}", new String(joined, StandardCharsets.UTF_8));
        byte[] bytes = "{\"x\":\"磨豆☕\"}".getBytes(StandardCharsets.UTF_8);
        byte[] a = fragment(bytes, 65535, 0, 7), b = fragment(bytes, 65535, 7, bytes.length - 7);
        eq(null, parser.add(a, 1000));
        eq("磨豆☕", parser.add(b, 3000).getString("x"));
        eq(null, parser.add(a, 3100));
        invalid(() -> parser.add(b, 5101));
        eq(null, parser.add(a, 5200));
        byte[] badSeq = b.clone(); badSeq[2] = 0;
        invalid(() -> parser.add(badSeq, 5201));
        invalid(() -> parser.add(b, 5202));
        eq(null, parser.add(a, 5300));
        eq("磨豆☕", parser.add(fragment(bytes, 99, 0, bytes.length), 5301).getString("x"));
        for (String bad : Arrays.asList("[]", "{}{}", "{'x':1}", "{\"x\":010}", "{\"x\":1,}", "{\"x\":1,\"x\":2}")) {
            invalid(() -> message(parser, bad));
        }
        invalid(() -> parser.add(fragment(new byte[] {(byte) 0xc3, 0x28}, 0, 0, 2), 6500));
        invalid(() -> parser.add(new byte[513], 6400));
        invalid(() -> parser.add(new byte[8], 6400));
        check(Mt80Protocol.matchesName(" bookoo  mt80 01abAB23 "));
        check(Mt80Protocol.matchesName("BOOKOO MT80"));
        check(!Mt80Protocol.matchesName("BOOKOO MT80 123") && !Mt80Protocol.matchesName("BOOKOO MOTTO80"));
        eq(102190820L, Mt80Protocol.releaseVersion(message(parser, "{\"broadcast\":{\"baseInfo\":{\"releaseVer\":102190820}}}")));
        for (String gap : Arrays.asList("-1", "1000", "200.0", "2e2", "\"200\"", "true")) {
            eq(null, Mt80Protocol.sample(message(parser, period("IDLE", gap, 10, 1500)), T, 0));
        }
        check(Mt80Protocol.sample(message(parser, period("FUTURE_STATE", "999", 65, 500)), T, 0) != null);
        eq(null, Mt80Protocol.sample(message(parser, period("", "0", 65, 500)), T, 0));
        eq(null, Mt80Protocol.sample(message(parser, period("GRINDING", "0", 66, 500)), T, 0));
    }

    private static void episodes() throws Exception {
        Mt80Detector detector = new Mt80Detector();
        eq(null, detector.add(sample(T, "GRINDING", 200), "a"));
        eq(null, detector.add(sample(T + 200, "GRINDING", 200), "a"));
        eq(null, detector.add(sample(T + 400, "IDLE", 200), "a"));
        eq(null, detector.add(sample(T + 600, "GRINDING", 201), "a"));
        eq(null, detector.add(sample(T + 800, "GRINDING", 202), "b"));
        JSONObject event = detector.add(sample(T + 1000, "IDLE", 250), "b");
        eq("a", event.getString("beanId"));
        eq(201, event.getJSONObject("parameters").getInt("bladeGap"));
        eq(202, event.getJSONArray("parameterChanges").getJSONObject(0).getJSONObject("parameters").getInt("bladeGap"));
        eq(400L, event.getLong("durationMs"));
        check(event.getString("eventId").matches("[a-f0-9]{32}"));
        for (String interruption : Arrays.asList("GAP", "CLOCK", "DUPLICATE", "UNKNOWN", "RESET")) {
            detector.interrupt();
            detector.add(sample(T, "IDLE", 200), "a");
            detector.add(sample(T + 200, "GRINDING", 200), "a");
            if ("GAP".equals(interruption)) detector.add(sample(T + 1701, "GRINDING", 200), "a");
            if ("CLOCK".equals(interruption)) detector.add(sample(T + 199, "GRINDING", 200), "a");
            if ("DUPLICATE".equals(interruption)) detector.add(sample(T + 200, "GRINDING", 200), "a");
            if ("UNKNOWN".equals(interruption)) detector.add(sample(T + 300, "CLEAN", 200), "a");
            if ("RESET".equals(interruption)) detector.interrupt();
            detector.add(sample(T + 1800, "GRINDING", 200), "a");
            eq(null, detector.add(sample(T + 2000, "IDLE", 200), "a"));
        }
        detector.add(sample(T + 2200, "GRINDING", 200), "a");
        eq(null, detector.add(sample(T + 2400, "IDLE", 200), "a"));
        for (int end : new int[]{300000, 300001}) {
            detector.interrupt();
            detector.add(sample(T - 1000, "IDLE", 200), "a");
            for (int at = 0; at < 300000; at += 1000) detector.add(sample(T + at, "GRINDING", 200), "a");
            eq(end == 300000, detector.add(sample(T + end, "IDLE", 200), "a") != null);
        }
    }

    private static void selection() throws Exception {
        Memory journal = new Memory();
        Mt80Selection ledger = new Mt80Selection(journal);
        JSONObject one = grind(T, "a", 200);
        ledger.add(one);
        JSONObject record = ledger.reserve("scope", "cup-1", T + 3000, "a", null, sample(T + 3500, "IDLE", 401), T + 3500);
        eq("motto80-phone-ble", record.getString("source"));
        eq("phone_unique_complete", record.getString("association"));
        eq(200, record.getInt("bladeGapUm"));
        eq(one.getString("eventId"), record.getString("eventId"));
        Mt80Selection restarted = new Mt80Selection(journal);
        eq(record.toString(), restarted.reserve("scope", "cup-1", T + 3000, "a", null, null, T + 10000).toString());
        eq(null, restarted.reserve("scope", "cup-2", T + 3000, "a", null, null, T + 10000));
        illegal(() -> restarted.reserve("scope", "cup-1", T + 3001, "a", null, null, T + 10000));
        restarted.add(grind(T + 4000, "a", 203));
        restarted.add(grind(T + 4100, "a", 204));
        eq(2, restarted.candidates(T + 20000, "a").size());
        JSONObject snapshot = restarted.reserve("scope", "cup-3", T + 20000, "a", null, sample(T + 21000, "FUTURE_STATE", 333), T + 24000);
        eq("motto80-phone-settings-snapshot", snapshot.getString("source"));
        eq("current_parameters_snapshot", snapshot.getString("association"));
        eq(false, snapshot.getBoolean("complete"));
        eq(333, snapshot.getInt("bladeGapUm"));
        check(!snapshot.has("eventId") && !snapshot.has("startedAtMs") && !snapshot.has("endedAtMs") && !snapshot.has("durationMs"));
        eq(snapshot.toString(), new Mt80Selection(journal).reserve("scope", "cup-3", T + 20000, "a", null, null, T + 99000).toString());
        eq(null, restarted.reserve("scope", "cup-4", T + 20000, "other", null, sample(T + 21000, "IDLE", 334), T + 24001));
        eq(null, restarted.reserve("scope", "cup-5", T + 20000, "other", null, sample(T + 21000, "IDLE", 335), T + 20999));
        JSONObject chosen = restarted.candidates(T + 20000, "a").get(0);
        JSONObject manual = restarted.reserve("scope", "cup-6", T + 20000, "a", chosen.getString("eventId"), null, T + 24001);
        eq("phone_user_confirmed", manual.getString("association"));
        eq(1, restarted.candidates(T + 20000, "a").size());
        journal.fail = true;
        illegal(() -> restarted.reserve("scope", "cup-7", T + 20000, "a", null, null, T + 24001));
        eq(1, restarted.candidates(T + 20000, "a").size());
        journal.fail = false;
        check(restarted.reserve("scope", "cup-7", T + 20000, "a", null, null, T + 24001) != null);

        Mt80Selection limits = new Mt80Selection(new Memory());
        limits.add(grind(T, null, 218));
        eq(1, limits.candidates(T - 3000, "a").size());
        eq(0, limits.candidates(T - 3001, "a").size());
        eq(1, limits.candidates(T + 600000, "a").size());
        eq(0, limits.candidates(T + 600001, "a").size());
        eq(null, limits.reserve("s", "bean-unknown", T + 3000, "a", null, null, T + 3000));
        eq(null, limits.reserve("s", "near", T + 2999, null, null, null, T + 2999));
        check(limits.reserve("s", "exact", T + 3000, null, null, null, T + 3000) != null);

        Memory corrupt = new Memory();
        corrupt.raw = "{\"events\":[],\"bindings\":[{}]}";
        illegal(() -> new Mt80Selection(corrupt).add(one));
        eq("{\"events\":[],\"bindings\":[{}]}", corrupt.raw);
    }

    private static void journalCapacity() throws Exception {
        Memory disk = new Memory();
        Mt80Selection journal = new Mt80Selection(disk);
        long brewAt = T + 4000, freshEnd = T + 4_000_000L, freshBrew = freshEnd + 4000;
        JSONObject bound = grind(T, "a", 400);
        journal.add(bound);
        JSONObject frozen = journal.reserve("s", "saved-cup", brewAt, "a", null, null, brewAt);
        JSONObject snapshot = journal.reserve("s", "saved-snapshot", brewAt, "b", null, sample(brewAt,"IDLE",450), brewAt);
        // Seed valid old-format data at all former count limits, without hundreds of synchronous writes.
        JSONObject seeded = new JSONObject(disk.raw);
        org.json.JSONArray events = seeded.getJSONArray("events");
        org.json.JSONArray bindings = seeded.getJSONArray("bindings");
        for (int i = 1; i < 500; i++) {
            JSONObject event = grind(T, "a", 400);
            events.put(event);
            bindings.put(new JSONObject(bindings.getJSONObject(0).toString()).put("noteId", "old-cup-" + i)
                    .put("eventId", event.getString("eventId")));
            JSONObject binding = new JSONObject(bindings.getJSONObject(1).toString()).put("noteId", "old-snapshot-" + i);
            binding.getJSONObject("record").put("snapshotId", Mt80Detector.token());
            bindings.put(binding);
        }
        eq(500, events.length());
        eq(1000, bindings.length());
        disk.raw = seeded.toString();
        journal = new Mt80Selection(disk);
        JSONObject fresh = grind(freshEnd, "a", 600);
        eq(null, journal.reserve("s", "stale", freshBrew, "b", null, sample(freshEnd, "IDLE", 450), freshBrew));
        JSONObject freshSnapshot = journal.reserve("s", "new-snapshot", freshBrew, "b", null, sample(freshBrew,"IDLE",480), freshBrew);
        journal.add(fresh);
        JSONObject freshRecord = journal.reserve("s", "new-cup", freshBrew, "a", null, null, freshBrew);
        eq(fresh.getString("eventId"), freshRecord.getString("eventId"));
        JSONObject saved = new JSONObject(disk.raw);
        eq(501, saved.getJSONArray("events").length());
        eq(1002, saved.getJSONArray("bindings").length());
        Mt80Selection reopened = new Mt80Selection(disk);
        eq(frozen.toString(), reopened.reserve("s", "saved-cup", brewAt, "a", null, null, freshEnd).toString());
        eq(snapshot.toString(), reopened.reserve("s", "saved-snapshot", brewAt, "b", null, null, freshEnd).toString());
        eq(freshRecord.toString(), reopened.reserve("s", "new-cup", freshBrew, "a", null, null, freshBrew + 60_000).toString());
        eq(freshSnapshot.toString(), reopened.reserve("s", "new-snapshot", freshBrew, "b", null, null, freshBrew + 60_000).toString());
        eq(null, reopened.reserve("other-scope", "other-cup", freshBrew, "a", null, null, freshBrew));

        // Keep a serialized-size ceiling; a rejected append must not alter a prior binding.
        JSONObject firstEvent = saved.getJSONArray("events").getJSONObject(0).put("fixturePadding", "");
        firstEvent.put("fixturePadding", new String(new char[Mt80Selection.MAX_CHARS - saved.toString().length() - 10]).replace('\0','x'));
        disk.raw = saved.toString();
        String before = disk.raw;
        Mt80Selection nearlyFull = new Mt80Selection(disk);
        illegal(() -> nearlyFull.add(grind(freshEnd + 20_000, "a", 650)));
        check(before.equals(disk.raw));
        eq(frozen.toString(), nearlyFull.reserve("s", "saved-cup", brewAt, "a", null, null, freshBrew).toString());
    }

    private static void lifecycle() throws Exception {
        FakePort port = new FakePort();
        Mt80Selection ledger = new Mt80Selection(new Memory());
        List<Mt80Radio.Status> changes = new ArrayList<>();
        Mt80Link[] handle = new Mt80Link[1];
        Mt80Link link = handle[0] = new Mt80Link(port, () -> "bean", () -> changes.add(handle[0].status()), ledger);
        eq(Mt80Radio.Status.IDLE, link.status());
        eq(0, port.scans);
        link.start();
        long old = port.generation;
        Runnable oldTimer = port.timer;
        link.start();
        eq(1, port.scans);
        link.stop(Mt80Radio.Status.IDLE);
        eq(1, port.releases);
        link.start();
        long token = port.generation;
        oldTimer.run();
        link.found(old, "old", "BOOKOO MT80");
        link.found(token, "scale", "BOOKOO SCALE");
        link.found(token, "chosen", "BOOKOO MT80");
        link.found(token, "chosen", "BOOKOO MT80 0123abcd");
        port.advance(9999);
        eq(0, port.connects);
        port.advance(1);
        eq(1, port.connects);
        eq("chosen", port.address);
        eq(Mt80Radio.Status.CONNECTING, link.status());
        link.connection(old, true, true);
        eq(0, port.discoveries);
        link.connection(token, true, true);
        eq(1, port.discoveries);
        link.services(token, true);
        eq(1, port.subscriptions);
        eq(0, port.writes.size());
        link.subscribed(token, true);
        eq(1, port.writes.size());
        link.written(old, true);
        eq(1, port.writes.size());
        notify(link, port, token, "IDLE", 200);
        eq(null, link.sample());
        for (int i = 1; i <= 3; i++) {
            link.written(token, true);
            eq(i + 1, port.writes.size());
        }
        notify(link, port, token, "IDLE", 200); // Valid period may arrive before final write ACK.
        eq(null, link.sample());
        link.written(token, true);
        eq(4, port.writes.size());
        for (int i = 0; i < 4; i++) check(Arrays.equals(Mt80Protocol.appHello()[i], port.writes.get(i)));
        eq(Mt80Radio.Status.READY, link.status());
        eq(200, link.sample().bladeGapUm);
        port.advance(200);
        notify(link, port, token, "GRINDING", 205);
        eq(Mt80Radio.Status.GRINDING, link.status());
        port.advance(200);
        notify(link, port, token, "GRINDING", 205);
        port.advance(200);
        notify(link, port, token, "IDLE", 205);
        eq(1, ledger.candidates(T + port.time, "bean").size());
        port.advance(3000);
        check(link.sample() != null);
        port.advance(1);
        eq(Mt80Radio.Status.STALE, link.status());
        eq(null, link.sample());
        port.advance(120000);
        eq(2, port.scans); // No automatic radio acquisition after loss.
        eq(2, port.releases);

        link.start();
        token = port.generation;
        link.found(token, "one", "BOOKOO MT80");
        link.found(token, "two", "BOOKOO MT80");
        port.advance(10000);
        eq(Mt80Radio.Status.MULTIPLE, link.status());
        eq(1, port.connects);

        link.start();
        token = enterHandshake(link, port);
        sendHello(link, token);
        notifyJson(link, port, token, "{\"broadcast\":{\"baseInfo\":{\"releaseVer\":102190819},"
                + "\"periodInfo\":{\"devState\":\"IDLE\",\"bladeGap\":200,\"feedingRpm\":40,\"grindRpm\":900}}}");
        eq(Mt80Radio.Status.FIRMWARE_OLD, link.status());
        eq(null, link.sample());

        link.start();
        token = enterHandshake(link, port);
        for (int i = 0; i < 3; i++) link.written(token, true);
        notify(link, port, token, "IDLE", 210);
        link.notification(token, new byte[8], T + port.time, port.time);
        link.written(token, true);
        notifyJson(link, port, token, "{\"response\":{}}");
        eq(null, link.sample());
        port.advance(5000);
        eq(Mt80Radio.Status.CONNECT_FAILED, link.status());
        check(!link.active());
        link.start();
        port.advance(10000);
        eq(Mt80Radio.Status.NOT_FOUND, link.status());
        link.start();
        token = enterHandshake(link, port);
        sendHello(link, token);
        notify(link, port, token, "IDLE", 205);
        link.connection(token, true, false);
        eq(Mt80Radio.Status.DISCONNECTED, link.status());
        notify(link, port, token, "IDLE", 206);
        eq(null, link.sample());
        check(changes.contains(Mt80Radio.Status.READY));
    }

    private static void verifiedPeerReconnect() throws Exception {
        FakePort port = new FakePort();
        Mt80Link link = new Mt80Link(port, () -> null, () -> {}, new Mt80Selection(new Memory()));
        link.start();
        long token = enterHandshake(link, port);
        eq(null, port.verified);
        sendHello(link, token);
        eq(null, port.verified);
        notify(link, port, token, "IDLE", 210);
        eq("one", port.verified);
        link.stop(Mt80Radio.Status.IDLE);
        link.start();
        port.advance(800);
        link.found(token,"one","BOOKOO MT80"); // Previous scan cannot accelerate the new attempt.
        eq(1,port.connects);
        link.found(port.generation,"one","BOOKOO MT80");
        eq(2,port.connects);
        eq(800L,port.scanMs);
        eq(true,port.expedited);
        eq(null,link.sample());
        link.stop(Mt80Radio.Status.IDLE);
        link.start();
        link.found(port.generation,"two","BOOKOO MT80");
        link.found(port.generation,"one","BOOKOO MT80");
        port.advance(10000);
        eq(Mt80Radio.Status.MULTIPLE,link.status());
        eq(2,port.connects);
        link.start();
        link.found(port.generation,"two","BOOKOO MT80");
        port.advance(9999);
        eq(2,port.connects);
        port.advance(1);
        eq(3,port.connects);
        eq(false,port.expedited);
        eq("one",port.verified); // New advertising address is not remembered until verified.
    }

    private static void fallbackSnapshot() throws Exception {
        Memory disk = new Memory();
        Mt80Selection journal = new Mt80Selection(disk);
        long brewAt = T + 60_000;
        long finishAt = brewAt + 180_000; // 3 minutes later, MT80 disconnected during brew.
        Mt80Protocol.Sample preBrew = sample(brewAt - 10_000, "IDLE", 820);
        JSONObject record = journal.reserve("scope", "cup-fb-1", brewAt, "bean-a", null, null, preBrew, finishAt);
        check(record != null);
        eq("motto80-phone-settings-snapshot", record.getString("source"));
        eq("current_parameters_snapshot", record.getString("association"));
        eq(820, record.getInt("bladeGapUm"));
        eq(preBrew.atMs, record.getLong("capturedAtMs"));
        eq(finishAt, record.getLong("recordedAtMs"));
        // Reload from persistence to ensure validSnapshot accepts multi-minute fallback snapshots.
        eq(record.toString(), new Mt80Selection(disk).reserve("scope", "cup-fb-1", brewAt, "bean-a", null, null, null, finishAt + 5000).toString());

        // Fresh current sample still takes precedence over fallback.
        Mt80Protocol.Sample live = sample(finishAt - 1000, "IDLE", 830);
        JSONObject liveWins = journal.reserve("scope", "cup-fb-2", brewAt, "bean-a", null, live, preBrew, finishAt);
        eq(830, liveWins.getInt("bladeGapUm"));

        // Complete grind episode still takes precedence over fallback.
        journal.add(grind(brewAt - 5000, "bean-b", 780));
        JSONObject eventWins = journal.reserve("scope", "cup-fb-3", brewAt, "bean-b", null, null, preBrew, finishAt);
        eq("motto80-phone-ble", eventWins.getString("source"));
        eq(780, eventWins.getInt("bladeGapUm"));

        // Too-old fallback (before brewAt - LOOKBACK_MS) or >1h age is rejected.
        Mt80Protocol.Sample tooEarly = sample(brewAt - 600_001, "IDLE", 700);
        eq(null, journal.reserve("scope", "cup-fb-4", brewAt, "bean-a", null, null, tooEarly, finishAt));
        eq(null, journal.reserve("scope", "cup-fb-5", brewAt, "bean-a", null, null, preBrew, preBrew.atMs + 3600_001L));
    }

    private static void retryPolicy() {
        Mt80Retry r = new Mt80Retry();
        check(r.ready(1000, true, true, true, false, Mt80Radio.Status.IDLE));
        r.stagger(1000);
        check(!r.ready(1449, true, true, true, false, Mt80Radio.Status.IDLE));
        check(r.ready(1450, true, true, true, false, Mt80Radio.Status.IDLE));

        r.onLoss(2000); // retry #1 after 6s
        check(!r.ready(7999, true, true, true, false, Mt80Radio.Status.NOT_FOUND));
        check(r.ready(8000, true, true, true, false, Mt80Radio.Status.NOT_FOUND));
        r.onLoss(8000); // retry #2 after 12s
        check(!r.ready(19999, true, true, true, false, Mt80Radio.Status.CONNECT_FAILED));
        check(r.ready(20000, true, true, true, false, Mt80Radio.Status.CONNECT_FAILED));
        r.onLoss(20000); // retry #3 after 20s
        check(!r.ready(39999, true, true, true, false, Mt80Radio.Status.DISCONNECTED));
        check(r.ready(40000, true, true, true, false, Mt80Radio.Status.DISCONNECTED));
        r.onLoss(40000); // exhausted
        check(!r.ready(999_999, true, true, true, false, Mt80Radio.Status.STALE));

        // Non-retryable terminal statuses never auto-retry.
        r.onResume();
        check(r.ready(40001, true, true, true, false, Mt80Radio.Status.NOT_FOUND));
        check(!r.ready(40001, true, true, true, false, Mt80Radio.Status.MULTIPLE));
        check(!r.ready(40001, true, true, true, false, Mt80Radio.Status.FIRMWARE_OLD));
        check(!r.ready(40001, true, true, true, false, Mt80Radio.Status.BLUETOOTH_OFF));

        // Linked resets backoff; disconnect pauses even across onResume until manual retryNow.
        r.linked();
        r.disconnect();
        r.onResume();
        check(r.paused());
        check(!r.ready(50000, true, true, true, false, Mt80Radio.Status.IDLE));
        r.retryNow();
        check(!r.paused());
        check(r.ready(50000, true, true, true, false, Mt80Radio.Status.IDLE));
    }

    private static long enterHandshake(Mt80Link link, FakePort port) {
        long token = port.generation;
        link.found(token, "one", "BOOKOO MT80");
        port.advance(10000);
        link.connection(token, true, true);
        link.services(token, true);
        link.subscribed(token, true);
        return token;
    }

    private static void sendHello(Mt80Link link, long token) {
        for (int i = 0; i < 4; i++) link.written(token, true);
    }

    private static void notify(Mt80Link link, FakePort port, long token, String state, int gap) {
        notifyJson(link, port, token, period(state, String.valueOf(gap), 31, 811));
    }

    private static void notifyJson(Mt80Link link, FakePort port, long token, String raw) {
        byte[] encoded = raw.getBytes(StandardCharsets.UTF_8);
        for (int at = 0; at < encoded.length; at += 12) {
            link.notification(token, fragment(encoded, 0, at, Math.min(12, encoded.length - at)), T + port.time, port.time);
        }
    }

    private static final class FakePort implements Mt80Link.Port {
        long time, deadline, generation;
        long scanMs;
        String verified;
        boolean expedited;
        int scans, connects, discoveries, subscriptions, releases;
        @Override public String lastVerifiedPeer() { return verified; }
        @Override public void rememberVerifiedPeer(String peer) { verified=peer; }
        @Override public void scanTiming(long ms,boolean fast) { scanMs=ms; expedited=fast; }
        String address;
        Runnable timer;
        final List<byte[]> writes = new ArrayList<>();
        @Override public boolean scan(long token) { scans++; generation = token; return true; }
        @Override public void stopScan() {}
        @Override public boolean connect(long token, String address) { connects++; this.address = address; return true; }
        @Override public boolean discover() { discoveries++; return true; }
        @Override public Mt80Radio.Status subscribe() { subscriptions++; return null; }
        @Override public boolean helloFragment(byte[] bytes) { writes.add(bytes.clone()); return true; }
        @Override public void release() { releases++; }
        @Override public void schedule(Runnable task, long delayMs) { timer = task; deadline = time + delayMs; }
        @Override public void cancel(Runnable task) { if (timer == task) timer = null; }
        @Override public long elapsed() { return time; }
        void advance(long by) {
            long target = time + by;
            while (timer != null && deadline <= target) {
                Runnable next = timer;
                time = deadline;
                timer = null;
                next.run();
            }
            time = target;
        }
    }

    private static JSONObject grind(long end, String bean, int gap) throws Exception {
        Mt80Detector d = new Mt80Detector();
        d.add(sample(end - 600, "IDLE", gap), bean);
        d.add(sample(end - 400, "GRINDING", gap), bean);
        d.add(sample(end - 200, "GRINDING", gap), bean);
        return d.add(sample(end, "IDLE", gap), bean);
    }

    private static Mt80Protocol.Sample sample(long at, String state, int gap) throws Exception {
        return Mt80Protocol.sample(message(new Mt80Protocol(), period(state, String.valueOf(gap), 31, 811)), at, at);
    }

    private static String period(String state, String gap, int feed, int grind) {
        return "{\"response\":{},\"broadcast\":{\"periodInfo\":{\"bladeGap\":" + gap
                + ",\"feedingRpm\":" + feed + ",\"grindRpm\":" + grind + ",\"devState\":\"" + state + "\"}}}";
    }

    private static JSONObject message(Mt80Protocol parser, String raw) throws Exception {
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        return parser.add(fragment(bytes, 0, 0, bytes.length), 7000);
    }

    private static byte[] fragment(byte[] bytes, int seq, int offset, int count) {
        byte[] result = new byte[8 + count];
        result[0] = (byte) 0xa5; result[1] = 1;
        for (int i = 0; i < 2; i++) {
            result[2 + i] = (byte) (seq >> (8 * i));
            result[4 + i] = (byte) (bytes.length >> (8 * i));
            result[6 + i] = (byte) (offset >> (8 * i));
        }
        System.arraycopy(bytes, offset, result, 8, count);
        return result;
    }

    private static final class Memory implements Mt80Selection.Persistence {
        String raw;
        boolean fail;
        public String read() { return raw; }
        public boolean write(String next) { if (fail) return false; raw = next; return true; }
    }

    private interface Action { void run() throws Exception; }
    private static void invalid(Action run) throws Exception {
        try { run.run(); } catch (Mt80Protocol.FormatException expected) { checks++; return; }
        throw new AssertionError("Expected frame format failure");
    }
    private static void illegal(Action run) throws Exception {
        try { run.run(); } catch (IllegalStateException expected) { checks++; return; }
        throw new AssertionError("Expected journal state failure");
    }
    private static void check(boolean good) {
        if (!good) throw new AssertionError("Check " + checks);
        checks++;
    }
    private static void eq(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
        checks++;
    }
}
