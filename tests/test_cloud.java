package coffee.bookoo.brew.watch;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;

/** Runs the real client and storage state machine with fake HTTPS, keystore and preferences. */
public final class test_cloud {
    private static final String ORIGIN = "https://project.example";
    private static final String KEY = "sb_publishable_synthetic-test-key";
    private static final String USER = "default_user";
    private static final String ID = "bookoo-42";
    private static final String PRIVATE = "synthetic-sensitive-response " + KEY;
    private static int checks;

    public static void main(String[] ignored) throws Exception {
        configuration();
        beanPagination();
        beanSort();
        equipmentPresets();
        beanFailures();
        uploadNewAndExisting();
        lostAndAmbiguousResponses();
        uploadCollisions();
        stockReconciliation();
        credentialsAndRedirects();
        encryptedSettings();
        System.out.println(checks + " offline cloud assertions passed");
    }

    private static void configuration() throws Exception {
        CloudClient.Config c = new CloudClient.Config("HTTPS://PROJECT.EXAMPLE:443/", KEY, USER);
        eq(ORIGIN, c.url);
        eq("ac76bba22de628d4890c938ea1b2b44f638911437647f7d227945f0ec4b1662e", c.scope);
        eq(c.scope, new CloudClient.Config(ORIGIN, KEY + "_rotated", USER).scope);
        neq(c.scope, new CloudClient.Config(ORIGIN, KEY, "Default_User").scope);
        eq("https://project.example:444", new CloudClient.Config(ORIGIN + ":444/", KEY, USER).url);
        eq("https://[::1]:8443", new CloudClient.Config("https://[::1]:8443/", KEY, "._-Az9").url);
        check(!c.isLegacy());
        for (String url : new String[]{"http://project.example", ORIGIN + "/rest/v1", ORIGIN + "//", ORIGIN + "?",
                ORIGIN + "?x=y", ORIGIN + "#", "https://user@project.example", ORIGIN + ":", ORIGIN + ":0",
                ORIGIN + ":65536", ORIGIN + "/%2e", " " + ORIGIN, "https:///project.example", "https://[]"}) {
            invalid(() -> new CloudClient.Config(url, KEY, USER));
        }
        for (String user : new String[]{"", "default_user ", "user+a", "user/1", "u\n", "用戶", repeat('a', 129)}) {
            invalid(() -> new CloudClient.Config(ORIGIN, KEY, user));
        }
        eq(repeat('a', 128), new CloudClient.Config(ORIGIN, KEY, repeat('a', 128)).userId);
        String anon = jwt("{\"iss\":\"supabase\",\"role\":\"anon\",\"ref\":\"test\"}");
        check(new CloudClient.Config(ORIGIN, anon, USER).isLegacy());
        for (String key : new String[]{"sb_secret_synthetic", "sb_publishable_", KEY + "\r\n", "test-anon", anon + ".",
                anon.substring(0, anon.lastIndexOf('.') + 1) + "AA", jwt("{\"role\":\"service_role\"}"),
                jwt("{\"role\":\"authenticated\"}"), jwt("{\"role\":\"service_role\",\"role\":\"anon\"}"),
                jwt("{\"role\":\"anon\",\"r\\u006fle\":\"service_role\"}"), jwt("{\"role\":[\"anon\"]}"),
                jwt("{'role':'anon'}"), jwt("{\"role\":\"anon\"}{}"), jwt("{}")}) {
            invalid(() -> new CloudClient.Config(ORIGIN, key, USER));
        }
        Fake legacy = new Fake().reply(200, "[]");
        new CloudClient(new CloudClient.Config(ORIGIN, anon, USER), legacy).listBeans();
        eq(anon, legacy.at(0).getRequestProperty("apikey"));
        eq("Bearer " + anon, legacy.at(0).getRequestProperty("Authorization"));
    }

    private static void beanPagination() throws Exception {
        Fake fake = new Fake().reply(206, "[{\"id\":\"a\",\"name\":\" Ethiopia \",\"roaster\":\"烘焙\",\"remaining\":\"18.25 g\"}]")
                .reply(200, "[{\"id\":\"b\",\"remaining\":\"-17\"},{\"id\":\"c\",\"remaining\":\"0\"},"
                        + "{\"id\":\"d\",\"name\":null,\"roaster\":null,\"remaining\":14.5}]")
                .reply(200, "[{\"id\":\"d\",\"remaining\":2},{\"id\":\"e\",\"remaining\":\"NaN\"},"
                        + "{\"id\":\"f\",\"remaining\":\"1e309\"},{\"id\":\"g\",\"remaining\":null},"
                        + "{\"id\":\"h\",\"remaining\":\"19weird\"}]")
                .reply(200, "[]");
        JSONArray beans = client(fake).listBeans();
        eq(2, beans.length());
        JSONObject d = beans.getJSONObject(0), a = beans.getJSONObject(1);
        eq(5, a.length());
        eq("",a.getString("process"));
        eq("a", a.getString("id"));
        eq(" Ethiopia ", a.getString("name"));
        eq("烘焙", a.getString("roaster"));
        eq(18.25, a.getDouble("remaining"));
        eq("d", d.getString("id"));
        eq("", d.getString("name"));
        eq("", d.getString("roaster"));
        eq(14.5, d.getDouble("remaining"));
        eq(4, fake.calls.size());
        String[] offsets = {"0", "1", "4", "9"};
        for (int i = 0; i < offsets.length; i++) {
            FakeConnection call = fake.at(i);
            eq("/rest/v1/coffee_beans", call.getURL().getPath());
            eq("GET", call.getRequestMethod());
            eq("eq." + USER, arg(call, "user_id"));
            eq("eq.filter", arg(call, "data->>beanType"));
            eq("is.null", arg(call, "deleted_at"));
            eq("id.asc", arg(call, "order"));
            eq("80", arg(call, "limit"));
            eq(offsets[i], arg(call, "offset"));
            eq("id,name:data->>name,roaster:data->>roaster,roastDate:data->>roastDate,remaining:data->>remaining,process:data->>process,componentProcess:data->blendComponents->0->>process", arg(call, "select"));
            eq(KEY, call.getRequestProperty("apikey"));
            eq(null, call.getRequestProperty("Authorization"));
            check(call.disconnected);
        }
    }

    private static void beanSort() throws Exception {
        Fake fake=new Fake().reply(200,"[{\"id\":\"new\",\"name\":\"A\",\"roastDate\":\"2026-11-20\",\"remaining\":10},"
            +"{\"id\":\"transit\",\"name\":\"B\",\"roastDate\":\"在途\",\"remaining\":10},"
            +"{\"id\":\"old-z\",\"name\":\"Z\",\"roastDate\":\"2026/11/3\",\"remaining\":5}]")
            .reply(200,"[{\"id\":\"old-b\",\"name\":\"B\",\"roastDate\":\"2026-11-03 12:00\",\"remaining\":10},"
            +"{\"id\":\"unknown\",\"name\":\"A\",\"roastDate\":\"unknown\",\"remaining\":10},"
            +"{\"id\":\"zero\",\"name\":\"A\",\"roastDate\":\"2026-01-01\",\"remaining\":0}]").reply(200,"[]");
        JSONArray rows=client(fake).listBeans();
        String[] expected={"old-z","old-b","new","unknown","transit"};
        eq(expected.length,rows.length());
        for(int i=0;i<expected.length;i++) eq(expected[i],rows.getJSONObject(i).getString("id"));
        eq(CloudClient.roastDate("2026-03-01"),CloudClient.roastDate("2026-02-29"));
    }

    private static void equipmentPresets() throws Exception {
        CloudClient.Config config=new CloudClient.Config(ORIGIN,KEY,USER);
        String id=EquipmentPresets.ROW_PREFIX+config.scope;
        String data="{\"kind\":\"bookoo-native-equipment\",\"schemaVersion\":1,\"dripperPresets\":[\"GX2\",\"RF\"],"
            +"\"lastDripper\":\"RF\",\"grinderPresets\":[\"K-Ultra\"],\"lastGrinder\":\"BOOKOO MT80\",\"mt80Enabled\":true}";
        String row="{\"id\":\""+id+"\",\"user_id\":\""+USER+"\",\"data\":"+data+"}";
        Fake fake=new Fake().reply(200,"["+row+"]").reply(200,"[]");
        EquipmentPresets result=client(fake).equipmentPresets();
        eq("RF",result.lastDripper); eq("GX2",result.drippers.get(0));
        eq("K-Ultra",result.grinders.get(0)); eq("BOOKOO MT80",result.lastGrinder); check(result.mt80Enabled);
        eq("GET",fake.at(0).getRequestMethod()); eq("/rest/v1/user_settings",fake.at(0).getURL().getPath());
        eq("eq."+id,arg(fake.at(0),"id")); eq("eq."+USER,arg(fake.at(0),"user_id"));
        eq(null,client(new Fake().reply(200,"[]")).equipmentPresets());
        eq(null,result.preferredDripper("水洗"));
        eq(0,result.preferredDoseTicks("水洗"));
        String extended=row.replace(id,EquipmentPresets.PREFERENCES_PREFIX+config.scope)
            .replace("\"schemaVersion\":1","\"schemaVersion\":2,\"dripperByProcess\":{\"水洗\":\"GX2\"},\"doseTicksByDripper\":{\"GX2\":31,\"RF\":36}");
        EquipmentPresets preferences=client(new Fake().reply(200,"["+row+"]").reply(200,"["+extended+"]")).equipmentPresets();
        eq("GX2",preferences.preferredDripper("水洗"));
        eq(31,preferences.preferredDoseTicks("GX2"));
        eq(36,preferences.preferredDoseTicks("RF"));
        eq(0,preferences.preferredDoseTicks("水洗"));
        eq(0,preferences.preferredDoseTicks("V60"));
        EquipmentPresets stale=client(new Fake().reply(200,"["+row+"]")
            .reply(200,"["+extended.replace("\"lastDripper\":\"RF\"","\"lastDripper\":\"GX2\"")+"]")).equipmentPresets();
        eq("RF",stale.lastDripper);
        eq(0,stale.preferredDoseTicks("水洗"));
        ioFailure(() -> client(new Fake().reply(200,"["+row+"]")
            .reply(200,"["+extended.replace(":31",":201")+"]")).equipmentPresets(), "Invalid equipment preset snapshot");
        eq("水洗",CloudClient.beanProcess(" 水洗 ","日晒"));
        eq("日晒",CloudClient.beanProcess("  ","日晒"));
        for(String bad:new String[]{"["+row+","+row+"]","["+row.replace(id,"app_settings")+"]",
                "["+row.replace("\"mt80Enabled\":true","\"mt80Enabled\":false")+"]",
                "["+row.replace("\"GX2\",\"RF\"","\"RF\",\"RF\"")+"]"}) {
            try { client(new Fake().reply(200,bad)).equipmentPresets(); throw new AssertionError("invalid equipment accepted"); }
            catch(IOException expected) { check(true); }
        }
    }

    private static void beanFailures() throws Exception {
        String row = "[{\"id\":\"same-page\",\"remaining\":\"0\"}]";
        Fake repeated = new Fake().reply(200, row).reply(200, row);
        ioFailure(() -> client(repeated).listBeans(), "pagination did not advance");
        eq(2, repeated.calls.size());
        Fake pages = new Fake();
        for (int i = 0; i < 64; i++) pages.reply(200, "[{\"id\":\"" + i + "\"}]");
        ioFailure(() -> client(pages).listBeans(), "page limit");
        eq(64, pages.calls.size());
        Fake rows = new Fake();
        for (int i = 0; i < 26; i++) {
            JSONArray array = new JSONArray();
            for (int j = 0; j < 80; j++) array.put(new JSONObject().put("id", "x-" + i + "-" + j));
            rows.reply(200, array.toString());
        }
        ioFailure(() -> client(rows).listBeans(), "bean limit");
        eq(26, rows.calls.size());
        for (String malformed : new String[]{"{}", "[null]", "[{}]", "[{'id':'x'}]", "[] []",
                "[{\"id\":\"x\",\"id\":\"y\"}]", "[{\"id\":3}]", "[{\"id\":\"x\",\"remaining\":[]}]"}) {
            ioFailure(() -> client(new Fake().reply(200, malformed)).listBeans(), "Invalid cloud response");
        }
        ioFailure(() -> client(new Fake().reply(200, repeat('x', 262145))).listBeans(), "exceeded its limits");
        ioFailure(() -> client(new Fake().reply(200, new byte[]{'[', (byte) 0xff, ']'})).listBeans(), "Invalid cloud response");
        ioFailure(() -> client(new Fake().reply(204, PRIVATE)).listBeans(), "HTTP 204");
    }

    private static void uploadNewAndExisting() throws Exception {
        JSONObject note = note(ID, ID);
        Fake creation = new Fake().reply(200, "[]").reply(201, "").reply(200, matchingRow());
        client(creation).upload(note);
        eq(3, creation.calls.size());
        assertLookup(creation.at(0));
        assertLookup(creation.at(2));
        FakeConnection post = creation.at(1);
        eq("POST", post.getRequestMethod());
        eq("/rest/v1/brewing_notes", post.getURL().getPath());
        eq(null, post.getURL().getQuery());
        eq(KEY, post.getRequestProperty("apikey"));
        eq("resolution=ignore-duplicates,return=minimal", post.getRequestProperty("Prefer"));
        JSONObject sent = new JSONObject(new String(post.out.toByteArray(), StandardCharsets.UTF_8));
        eq(5, sent.length());
        eq(ID, sent.getString("id"));
        eq(USER, sent.getString("user_id"));
        check(sent.has("deleted_at") && sent.isNull("deleted_at"));
        check(sent.getString("updated_at").endsWith("Z"));
        eq(note.toString(), sent.getJSONObject("data").toString());
        Fake already = new Fake().reply(200, matchingRow());
        client(already).upload(note);
        eq(1, already.calls.size());
        assertLookup(already.at(0));
        Fake badNote = new Fake();
        for (JSONObject candidate : new JSONObject[]{null, new JSONObject(), note(ID, "bookoo-43"),
                note("bookoo-1e2", "bookoo-1e2"), note("bookoo-+1", "bookoo-+1"), note("bookoo-0042", "bookoo-0042"),
                note(ID, 42), note(ID, ID).put("image", repeat('x', 2 * 1024 * 1024))}) {
            ioFailure(() -> client(badNote).upload(candidate), "Invalid watch note");
        }
        eq(0, badNote.calls.size());
    }

    private static void lostAndAmbiguousResponses() throws Exception {
        JSONObject note = note(ID, ID);
        Fake lost = new Fake().reply(200, "[]").loseResponse().reply(200, matchingRow());
        client(lost).upload(note);
        eq(3, lost.calls.size());
        eq("POST", lost.at(1).getRequestMethod());
        check(lost.at(1).out.size() > 0);
        Fake lostAbsent = new Fake().reply(200, "[]").loseResponse().reply(200, "[]");
        ioFailure(() -> client(lostAbsent).upload(note), "Cloud request failed");
        eq(3, lostAbsent.calls.size());
        Fake falseSuccess = new Fake().reply(200, "[]").reply(201, "").reply(200, "[]");
        ioFailure(() -> client(falseSuccess).upload(note), "not confirmed");
        eq(3, falseSuccess.calls.size());
        Fake failedRead = new Fake().reply(200, "[]").reply(201, "").reply(403, PRIVATE);
        ioFailure(() -> client(failedRead).upload(note), "HTTP 403");
        eq(3, failedRead.calls.size());
        for (int status : new int[]{200, 204, 409, 502}) {
            Fake race = new Fake().reply(200, "[]").reply(status, "").reply(200, matchingRow());
            client(race).upload(note);
            eq(3, race.calls.size());
            assertLookup(race.at(2));
        }
        Fake unconfirmedServerError = new Fake().reply(200, "[]").reply(503, PRIVATE).reply(200, "[]");
        ioFailure(() -> client(unconfirmedServerError).upload(note), "HTTP 503");
        Fake unexpectedStatus = new Fake().reply(200, "[]").reply(202, PRIVATE);
        ioFailure(() -> client(unexpectedStatus).upload(note), "HTTP 202");
    }

    private static void uploadCollisions() throws Exception {
        JSONObject note = note(ID, ID);
        for (String row : Arrays.asList(row("bookoo-41", USER, ID, JSONObject.NULL),
                row(ID, "other_user", ID, JSONObject.NULL), row(ID, USER, "bookoo-41", JSONObject.NULL),
                row(ID, USER, ID, "2026-01-01T00:00:00Z"), row(ID, USER, ID, null),
                row(ID, USER, null, JSONObject.NULL))) {
            Fake preexisting = new Fake().reply(200, row);
            ioFailure(() -> client(preexisting).upload(note), "identity conflict");
            eq(1, preexisting.calls.size());
            assertLookup(preexisting.at(0));
            Fake concurrent = new Fake().reply(200, "[]").reply(201, "").reply(200, row);
            ioFailure(() -> client(concurrent).upload(note), "identity conflict");
            eq(3, concurrent.calls.size());
        }
        String duplicateRows = new JSONArray(matchingRow()).put(new JSONArray(matchingRow()).getJSONObject(0)).toString();
        Fake duplicate = new Fake().reply(200, duplicateRows);
        ioFailure(() -> client(duplicate).upload(note), "identity conflict");
        eq(1, duplicate.calls.size());
    }

    private static void credentialsAndRedirects() throws Exception {
        Fake badKey = new Fake().reply(401, PRIVATE);
        CloudClient wrongProject = new CloudClient(new CloudClient.Config(ORIGIN, KEY + "_wrong_project", USER), badKey);
        ioFailure(() -> wrongProject.upload(note(ID, ID)), "HTTP 401");
        eq(1, badKey.calls.size());
        eq(KEY + "_wrong_project", badKey.at(0).getRequestProperty("apikey"));
        check(!badKey.at(0).readInput);
        Fake postUnauthorized = new Fake().reply(200, "[]").reply(401, PRIVATE);
        ioFailure(() -> client(postUnauthorized).upload(note(ID, ID)), "HTTP 401");
        eq(2, postUnauthorized.calls.size());
        check(!postUnauthorized.at(1).readInput);
        for (int code : new int[]{301, 302, 303, 307, 308}) {
            Fake get = new Fake().reply(code, PRIVATE);
            ioFailure(() -> client(get).listBeans(), "HTTP " + code);
            eq(1, get.calls.size());
            check(get.at(0).disconnected && !get.at(0).readInput);
            Fake post = new Fake().reply(200, "[]").reply(code, PRIVATE);
            ioFailure(() -> client(post).upload(note(ID, ID)), "HTTP " + code);
            eq(2, post.calls.size());
            check(post.at(1).disconnected && !post.at(1).readInput);
        }
        Fake malformed = new Fake().reply(200, "[" + PRIVATE + "]");
        ioFailure(() -> client(malformed).listBeans(), "Invalid cloud response");
        Fake failedTransport = new Fake().loseResponse();
        ioFailure(() -> client(failedTransport).listBeans(), "Cloud request failed");
        check(failedTransport.at(0).disconnected);
    }

    private static void encryptedSettings() throws Exception {
        MemoryPrefs prefs = new MemoryPrefs();
        MemoryKeys keys = new MemoryKeys();
        CloudSettings.Store settings = new CloudSettings.Store(keys);
        CloudClient.Config config = new CloudClient.Config(ORIGIN, KEY, USER);
        eq(null, settings.load(prefs.proxy));
        eq(0, keys.creations);
        settings.save(prefs.proxy, config);
        eq(1, keys.creations);
        eq(1, prefs.commits);
        eq(1, prefs.data.size());
        String first = (String) prefs.data.get("config");
        byte[] envelope = Base64.getDecoder().decode(first);
        eq((byte) 1, envelope[0]);
        String raw = new String(envelope, StandardCharsets.ISO_8859_1);
        check(!raw.contains(ORIGIN) && !raw.contains(KEY) && !raw.contains(USER));
        CloudClient.Config loaded = new CloudSettings.Store(keys).load(prefs.proxy);
        eq(ORIGIN, loaded.url);
        eq(KEY, loaded.key);
        eq(USER, loaded.userId);
        eq(config.scope, loaded.scope);
        settings.save(prefs.proxy, config);
        eq(1, keys.creations);
        neq(first, prefs.data.get("config"));
        byte[] second = Base64.getDecoder().decode((String) prefs.data.get("config"));
        check(!Arrays.equals(Arrays.copyOfRange(envelope, 1, 13), Arrays.copyOfRange(second, 1, 13)));
        for (int index : new int[]{0, 3, second.length - 1}) {
            byte[] corrupted = second.clone();
            corrupted[index] ^= 1;
            String bad = Base64.getEncoder().encodeToString(corrupted);
            prefs.data.put("config", bad);
            ioFailure(() -> settings.load(prefs.proxy), "could not be read");
            ioFailure(() -> settings.save(prefs.proxy, config), "could not be saved");
            eq(2, prefs.commits);
            eq(bad, prefs.data.get("config"));
        }
        prefs.data.put("config", Integer.valueOf(3));
        ioFailure(() -> settings.load(prefs.proxy), "could not be read");
        prefs.data.clear();
        ioFailure(() -> settings.load(prefs.proxy), "could not be read");
        prefs.data.put("config", first);
        ioFailure(() -> new CloudSettings.Store(new MemoryKeys()).load(prefs.proxy), "could not be read");
        MemoryKeys wrong = new MemoryKeys();
        wrong.create();
        ioFailure(() -> new CloudSettings.Store(wrong).load(prefs.proxy), "could not be read");
        prefs.data.put("config", first);
        prefs.failCommit = true;
        ioFailure(() -> settings.save(prefs.proxy, new CloudClient.Config(ORIGIN, KEY, "other")), "could not be saved");
        check(!first.equals(prefs.data.get("config"))); // Simulated Android memory publication on disk failure.
        ioFailure(() -> settings.load(prefs.proxy), "could not be read");
        eq(3, prefs.commits);
    }

    private static final String REV="2026-11-16T05:42:29.895588+00:00";
    private static final String NEW_REV="2026-11-16T05:42:29.895589+00:00";
    private static final String BEAN="example-bean";
    private static final java.math.BigDecimal DOSE=java.math.BigDecimal.valueOf(15);

    private static String stockRow(String revision,String remaining,String receipt) throws Exception {
        JSONObject data=new JSONObject().put("beanType","filter").put("remaining",remaining)
            .put("mt80PresetRequest",new JSONObject().put("status","pending")).put("name","保留任意字段");
        if(receipt!=null) data.put("bookooWatchStockReceiptV1",new JSONObject().put("cup",receipt).put("dose","15"));
        return new JSONArray().put(new JSONObject().put("id",BEAN).put("user_id",USER)
            .put("updated_at",revision).put("data",data)).toString();
    }

    private static final class StockJournal implements WatchStock.Journal {
        WatchStock.Attempt attempt=new WatchStock.Attempt(WatchStock.NONE,null);
        @Override public WatchStock.Attempt read() { return attempt; }
        @Override public void change(int from,int to,String rev) {
            eq(from,attempt.state);
            attempt=new WatchStock.Attempt(to,rev);
        }
    }

    private static void stockReconciliation() throws Exception {
        String before=stockRow(REV,"35 g",null), verified=stockRow(NEW_REV,"20",ID);
        String patchReply="[{\"id\":\"example-bean\"}]";
        StockJournal journal=new StockJournal();
        Fake good=new Fake().reply(200,before).reply(200,patchReply).reply(200,verified);
        eq(WatchStock.CONFIRMED,WatchStock.reconcile(client(good),journal,()->true,BEAN,ID,DOSE));
        eq(3,good.calls.size());
        FakeConnection write=good.at(1);
        eq("/rest/v1/coffee_beans",write.getURL().getPath());
        eq("PATCH",write.getRequestMethod());
        eq("eq."+BEAN,arg(write,"id"));
        eq("eq."+USER,arg(write,"user_id"));
        eq("is.null",arg(write,"deleted_at"));
        eq("eq."+REV,arg(write,"updated_at"));
        eq("return=representation",write.getRequestProperty("Prefer"));
        JSONObject payload=new JSONObject(new String(write.out.toByteArray(),StandardCharsets.UTF_8));
        JSONObject data=payload.getJSONObject("data");
        eq("20",data.getString("remaining"));
        eq("pending",data.getJSONObject("mt80PresetRequest").getString("status"));
        eq("保留任意字段",data.getString("name"));
        eq(ID,data.getJSONObject("bookooWatchStockReceiptV1").getString("cup"));
        check(java.time.Instant.parse(payload.getString("updated_at")).isAfter(java.time.OffsetDateTime.parse(REV).toInstant()));
        eq(WatchStock.CONFIRMED,WatchStock.reconcile(client(new Fake()),journal,()->true,BEAN,ID,DOSE));

        // Lost write acknowledgement and failed verification: on restart only the proof is read.
        StockJournal lost=new StockJournal();
        Fake drop=new Fake().reply(200,before).loseResponse().loseResponse();
        try { WatchStock.reconcile(client(drop),lost,()->true,BEAN,ID,DOSE); throw new AssertionError("unverified debit"); }
        catch(IOException expected) { eq(WatchStock.SENT,lost.attempt.state); eq(REV,lost.attempt.revision); }
        Fake restart=new Fake().reply(200,verified);
        eq(WatchStock.CONFIRMED,WatchStock.reconcile(client(restart),lost,()->true,BEAN,ID,DOSE));
        eq(1,restart.calls.size());

        // A changed row with no matching receipt isn't permission to debit a second time.
        StockJournal contested=new StockJournal();
        contested.attempt=new WatchStock.Attempt(WatchStock.SENT,REV);
        Fake changed=new Fake().reply(200,stockRow(NEW_REV,"25",null));
        eq(WatchStock.REVIEW,WatchStock.reconcile(client(changed),contested,()->true,BEAN,ID,DOSE));
        eq(1,changed.calls.size());
        eq(WatchStock.REVIEW,WatchStock.reconcile(client(new Fake()),contested,()->true,BEAN,ID,DOSE));

        StockJournal unsent=new StockJournal();
        unsent.attempt=new WatchStock.Attempt(WatchStock.SENT,REV);
        Fake same=new Fake().reply(200,before).reply(200,patchReply).reply(200,verified);
        eq(WatchStock.CONFIRMED,WatchStock.reconcile(client(same),unsent,()->true,BEAN,ID,DOSE));
        eq("eq."+REV,arg(same.at(1),"updated_at"));
        Fake depleted=new Fake().reply(200,stockRow(REV,"7.5 g",null));
        eq("0",new JSONObject(new String(client(depleted).prepareStock(BEAN,ID,DOSE).body,StandardCharsets.UTF_8))
            .getJSONObject("data").getString("remaining"));
        StockJournal missing=new StockJournal();
        eq(WatchStock.REVIEW,WatchStock.reconcile(client(new Fake().reply(200,"[]")),missing,()->true,BEAN,ID,DOSE));
        StockJournal switched=new StockJournal();
        try { WatchStock.reconcile(client(new Fake()),switched,()->false,BEAN,ID,DOSE); throw new AssertionError("wrong scope"); }
        catch(IOException expected) { eq(WatchStock.NONE,switched.attempt.state); }
        StockJournal lostBeforePatch=new StockJournal();
        Fake scopeChanged=new Fake().reply(200,before);
        try { WatchStock.reconcile(client(scopeChanged),lostBeforePatch,()->lostBeforePatch.attempt.state==WatchStock.NONE,BEAN,ID,DOSE);
            throw new AssertionError("scope changed before PATCH"); }
        catch(IOException expected) { eq(WatchStock.SENT,lostBeforePatch.attempt.state); eq(1,scopeChanged.calls.size()); }
    }

    private static CloudClient client(Fake fake) { return new CloudClient(new CloudClient.Config(ORIGIN, KEY, USER), fake); }
    private static JSONObject note(String id, Object binding) throws Exception {
        return new JSONObject().put("id", id).put("bookoo", new JSONObject().put("watchCupId", binding))
                .put("image", "data:image/png;base64,synthetic");
    }
    private static String matchingRow() throws Exception { return row(ID, USER, ID, JSONObject.NULL); }
    private static String row(String id, String user, String binding, Object deleted) throws Exception {
        return new JSONArray().put(new JSONObject().put("id", id).put("user_id", user).put("watchCupId", binding)
                .put("deleted_at", deleted)).toString();
    }
    private static void assertLookup(FakeConnection lookup) throws Exception {
        eq("GET", lookup.getRequestMethod());
        eq("/rest/v1/brewing_notes", lookup.getURL().getPath());
        eq("id,user_id,deleted_at,watchCupId:data->bookoo->>watchCupId", arg(lookup, "select"));
        eq("eq." + ID, arg(lookup, "id"));
        eq("eq." + USER, arg(lookup, "user_id"));
        eq(null, arg(lookup, "deleted_at"));
        eq("2", arg(lookup, "limit"));
    }
    private static String arg(FakeConnection request, String key) throws Exception {
        for (String part : request.getURL().getQuery().split("&")) {
            String[] pair = part.split("=", 2);
            if (URLDecoder.decode(pair[0], "UTF-8").equals(key)) return URLDecoder.decode(pair[1], "UTF-8");
        }
        return null;
    }
    private static String jwt(String claims) throws Exception {
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        String data = b64.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8))
                + "." + b64.encodeToString(claims.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("fixture-secret-not-a-real-api-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return data + "." + b64.encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }
    private static String repeat(char value, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    private interface Action { void run() throws Exception; }
    private static void invalid(Action action) throws Exception {
        try { action.run(); } catch (IllegalArgumentException expected) {
            check(expected.getCause() == null && !expected.getMessage().contains(KEY));
            return;
        }
        throw new AssertionError("expected configuration rejection");
    }
    private static void ioFailure(Action action, String expected) throws Exception {
        try { action.run(); } catch (IOException error) {
            check(error.getMessage().contains(expected), error.getMessage());
            check(!error.getMessage().contains(KEY) && !error.getMessage().contains(PRIVATE)
                    && error.getCause() == null && error.getSuppressed().length == 0);
            return;
        }
        throw new AssertionError("expected failure: " + expected);
    }
    private static void check(boolean yes) { check(yes, "check failed"); }
    private static void check(boolean yes, String description) {
        if (!yes) throw new AssertionError(description);
        checks++;
    }
    private static void eq(Object expected, Object found) { check(java.util.Objects.equals(expected, found),
            "expected " + expected + "; got " + found); }
    private static void neq(Object one, Object two) { check(!java.util.Objects.equals(one, two)); }

    private static final class Fake implements CloudClient.ConnectionFactory {
        private static final class Response {
            final int code;
            final byte[] body;
            Response(int code, byte[] body) { this.code = code; this.body = body; }
        }
        private final Queue<Response> queue = new ArrayDeque<>();
        final List<FakeConnection> calls = new ArrayList<>();
        Fake reply(int code, String body) { return reply(code, body.getBytes(StandardCharsets.UTF_8)); }
        Fake reply(int code, byte[] body) { queue.add(new Response(code, body)); return this; }
        Fake loseResponse() { return reply(-1, ""); }
        FakeConnection at(int i) { return calls.get(i); }
        @Override public HttpsURLConnection open(URL url) {
            eq("https", url.getProtocol());
            eq("project.example", url.getHost());
            Response response = queue.poll();
            if (response == null) throw new AssertionError("unexpected network call");
            FakeConnection connection = new FakeConnection(url, response);
            calls.add(connection);
            return connection;
        }
    }
    private static final class FakeConnection extends HttpsURLConnection {
        private final Fake.Response reply;
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean disconnected, readInput;
        FakeConnection(URL url, Fake.Response reply) { super(url); this.reply = reply; }
        @Override public void connect() { throw new AssertionError("network is forbidden"); }
        @Override public boolean usingProxy() { return false; }
        @Override public void disconnect() { disconnected = true; }
        @Override public String getCipherSuite() { return null; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
        @Override public void setRequestMethod(String value) throws java.net.ProtocolException {
            if("PATCH".equals(value)) method=value; // Supported by the Android HTTP stack, unlike the desktop stub.
            else super.setRequestMethod(value);
        }
        @Override public OutputStream getOutputStream() { return out; }
        @Override public String getHeaderField(String name) {
            return "Location".equalsIgnoreCase(name) ? "https://untrusted.example/" : null;
        }
        @Override public int getResponseCode() throws IOException {
            check(!getInstanceFollowRedirects(), "credential-bearing redirects must be disabled");
            check(!getUseCaches());
            if (reply.code == -1) throw new IOException(PRIVATE);
            return reply.code;
        }
        @Override public InputStream getInputStream() {
            readInput = true;
            check((getRequestMethod().equals("GET") || getRequestMethod().equals("PATCH"))
                    && (reply.code == 200 || reply.code == 206), "must not read POST or error bodies");
            return new ByteArrayInputStream(reply.body);
        }
        @Override public InputStream getErrorStream() { throw new AssertionError("must not read HTTP error bodies"); }
    }
    private static final class MemoryKeys implements CloudSettings.Keys {
        SecretKey key;
        int creations;
        @Override public SecretKey find() { return key; }
        @Override public SecretKey create() throws Exception {
            creations++;
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            key = generator.generateKey();
            return key;
        }
    }
    private static final class MemoryPrefs {
        final Map<String, Object> data = new HashMap<>();
        int commits;
        boolean failCommit;
        final SharedPreferences proxy = (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{SharedPreferences.class}, (p, m, a) -> {
                    switch (m.getName()) {
                        case "getAll": return new HashMap<>(data);
                        case "edit": return Proxy.newProxyInstance(getClass().getClassLoader(),
                                new Class<?>[]{SharedPreferences.Editor.class}, (editor, method, args) -> {
                                    switch (method.getName()) {
                                        case "putString": data.put((String) args[0], args[1]); return editor;
                                        case "commit": commits++; return !failCommit;
                                        default: throw new AssertionError(method.getName());
                                    }
                                });
                        default: throw new AssertionError(m.getName());
                    }
                });
    }
}
