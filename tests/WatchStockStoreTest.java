package coffee.bookoo.brew.watch;

import android.content.ContentValues;
import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import org.robolectric.RuntimeEnvironment;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.json.JSONArray;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import org.robolectric.annotation.SQLiteMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, manifest=Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class WatchStockStoreTest {
    private static final String SCOPE="fixture-only", REV="2026-11-16T05:42:29.895588+00:00";
    private static final long WALL=1773123456789L, START=40000;

    private static BrewSession session(BrewStore store, boolean apply, long offset) throws Exception {
        BrewSession brew=new BrewSession(store);
        JSONObject bean=new JSONObject().put("id","fixture").put("name","Test bean").put("remaining",35);
        brew.begin(SCOPE,bean,15,93,"Test dripper",null,null,0,WALL+offset,START,apply);
        brew.sample(START,0,0);
        brew.sample(START+230,25,1.5);
        return brew;
    }

    @Test public void completeCupPersistsFrozenIntentAcrossCloseAndReopen() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        String db="stock-intent-test.db", id;
        try(BrewStore store=new BrewStore(ctx,db)) {
            JSONObject cup=session(store,true,0).finish(START+251);
            id=cup.getString("id");
            assertTrue(BrewStore.stockEligible(cup));
            assertTrue(BrewStore.stockEligible(store.pending().getJSONObject(0)));
            assertThrows(IllegalStateException.class,()->store.markUploaded(id));
            store.changeStockState(id,WatchStock.NONE,WatchStock.SENT,REV);
        }
        try(BrewStore store=new BrewStore(ctx,db)) {
            assertEquals(WatchStock.SENT,store.stockAttempt(id).state);
            assertEquals(REV,store.stockAttempt(id).revision);
            assertThrows(IllegalStateException.class,()->store.changeStockState(id,WatchStock.NONE,WatchStock.SENT,REV));
            store.changeStockState(id,WatchStock.SENT,WatchStock.CONFIRMED,null);
            store.markUploaded(id);
            assertEquals(0,store.pending().length());
            JSONObject seen=store.history().getJSONObject(0);
            assertTrue(seen.getBoolean("uploaded"));
            assertEquals(WatchStock.CONFIRMED,seen.getInt("stockState"));
        }
    }

    @Test public void gapRecoveredAndDiscardedCupsCannotSpend() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        String db="stock-incomplete-test.db";
        try(BrewStore store=new BrewStore(ctx,db)) {
            BrewSession continued=session(store,true,1);
            assertEquals(0,store.pending().length());
            continued.discardActive();
            assertEquals(0,store.history().length());
            JSONObject gap=session(store,true,2).finish(START+3000);
            assertTrue(gap.getBoolean("partial"));
            assertFalse(BrewStore.stockEligible(gap));
            assertThrows(IllegalStateException.class,()->store.changeStockState(gap.getString("id"),WatchStock.NONE,WatchStock.SENT,REV));
            BrewSession brew=session(store,true,3);
            brew.sample(START+810,40,1.5); // durable checkpoint for the restart fixture
        }
        try(BrewStore store=new BrewStore(ctx,db)) {
            JSONObject recovered=new BrewSession(store).recoverInterrupted();
            assertTrue(recovered.getBoolean("partial"));
            assertFalse(BrewStore.stockEligible(recovered));
            store.markUploaded(recovered.getString("id")); // explicit partial upload may still ACK
        }
    }

    @Test public void openingV1DoesNotMakeExistingPendingOrUploadedCupsSpend() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        String db="stock-schema-v1-test.db";
        JSONObject pending,uploaded;
        try(BrewStore seed=new BrewStore(ctx,"stock-schema-fixture.db")) {
            pending=session(seed,false,10).finish(START+251);
            uploaded=session(seed,false,11).finish(START+251);
        }
        try(SQLiteDatabase v1=ctx.openOrCreateDatabase(db,Context.MODE_PRIVATE,null)) {
            v1.execSQL("CREATE TABLE cups (seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL,payload TEXT NOT NULL,uploaded INTEGER NOT NULL)");
            writeLegacy(v1,pending,0);
            writeLegacy(v1,uploaded,1);
            v1.setVersion(1);
        }
        try(BrewStore migrated=new BrewStore(ctx,db)) {
            assertEquals(2,migrated.history().length());
            assertEquals(1,migrated.pending().length());
            JSONObject old=migrated.pending().getJSONObject(0);
            assertEquals(pending.toString(),old.toString());
            assertFalse(BrewStore.stockEligible(old));
            assertFalse(BrewStore.stockEligible(migrated.history().getJSONObject(0)));
            assertThrows(IllegalStateException.class,
                ()->migrated.changeStockState(old.getString("id"),WatchStock.NONE,WatchStock.SENT,REV));
            migrated.markUploaded(old.getString("id"));
            assertEquals(0,migrated.pending().length());
        }
    }

    @Test public void realSyncPathCommitsOneNoteAndOneDebitAfterBothResponsesAreLost() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        String db="stock-sync-test.db";
        FakeCloud cloud=new FakeCloud();
        CloudClient client=new CloudClient(new CloudClient.Config("https://isolated.example",
            "sb_publishable_stock_fixture","fixture_user"),cloud);
        try(BrewStore store=new BrewStore(ctx,db)) {
            BrewSession brew=session(store,true,20);
            brew.sample(START+430,26.0,1.5);
            brew.sample(START+630,28.0,1.5);
            JSONObject cup=brew.finish(START+651);
            assertThrows(IOException.class,()->WatchCloud.syncCup(store,client,"different",()->true,cup));
            assertEquals(0,cloud.calls);
            assertThrows(IOException.class,()->WatchCloud.syncCup(store,client,SCOPE,()->true,cup));
            assertEquals(1,cloud.noteWrites);
            assertEquals(1,cloud.stockWrites);
            assertEquals(20,cloud.beanData.getInt("remaining"));
            assertEquals(WatchStock.SENT,store.stockAttempt(cup.getString("id")).state);
            assertEquals(1,store.pending().length());
        }
        try(BrewStore store=new BrewStore(ctx,db)) {
            JSONObject cup=store.pending().getJSONObject(0);
            assertEquals(WatchStock.CONFIRMED,WatchCloud.syncCup(store,client,SCOPE,()->true,cup));
            assertEquals(0,store.pending().length());
            assertEquals(1,cloud.noteWrites);
            assertEquals(1,cloud.stockWrites);
            assertEquals(20,cloud.beanData.getInt("remaining"));
            assertEquals("15 g",cloud.note.getJSONObject("data").getJSONObject("params").getString("coffee"));
            assertFalse(cloud.note.getJSONObject("data").getJSONObject("params").has("water"));
            assertFalse(cloud.note.getJSONObject("data").getJSONObject("params").has("ratio"));
            assertTrue(cloud.note.getJSONObject("data").getString("notes").contains("出液未确认"));
            assertFalse(cloud.note.getJSONObject("data").has("scope"));
            assertFalse(cloud.note.getJSONObject("data").has("deductStock"));
        }
    }

    @Test public void beanlessCupKeepsRecipeAndUploadsOnlyItsNote() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        FakeCloud cloud=new FakeCloud();
        CloudClient client=new CloudClient(new CloudClient.Config("https://isolated.example",
            "sb_publishable_stock_fixture","fixture_user"),cloud);
        String db="stock-beanless-test.db";
        try(BrewStore store=new BrewStore(ctx,db)) {
            BrewSession brew=new BrewSession(store);
            assertThrows(IllegalArgumentException.class,()->brew.begin(SCOPE,null,15,93,"V60",null,null,100,WALL,START,true));
            assertFalse(store.hasDraft());
            brew.begin(SCOPE,null,15,93,"V60",null,null,100,WALL,START,false);
            assertTrue(store.readDraft().header.isNull("bean"));
            brew.sample(START,100,0);
            brew.sample(START+230,125,1.5);
            brew.sample(START+430,125,0);
            brew.sample(START+630,125,0);
            final boolean[] callback={false};
            JSONObject captured=brew.finish(START+651,(scope,id,at,beanId)->{
                assertNull(beanId); callback[0]=true; return null;
            });
            assertTrue(callback[0]);
            assertNull(captured.optJSONObject("bean"));
            assertFalse(BrewStore.stockEligible(captured));
            assertThrows(IllegalArgumentException.class,()->store.saveCup(new JSONObject(captured.toString()).put("deductStock",true)));
        }
        try(BrewStore store=new BrewStore(ctx,db)) {
            JSONObject saved=store.pending().getJSONObject(0);
            assertTrue(saved.isNull("bean"));
            assertEquals(WatchStock.NONE,WatchCloud.syncCup(store,client,SCOPE,()->true,saved));
            JSONObject note=cloud.note.getJSONObject("data");
            assertFalse(note.has("beanId")); assertFalse(note.has("coffeeBeanInfo"));
            assertEquals("15 g",note.getJSONObject("params").getString("coffee"));
            assertTrue(note.getJSONObject("params").has("ratio"));
            assertEquals(3,cloud.calls); assertEquals(1,cloud.noteWrites); assertEquals(0,cloud.stockWrites);
            assertEquals(35,cloud.beanData.getInt("remaining"));
            assertTrue(store.history().getJSONObject(0).getBoolean("uploaded"));
        }
    }

    @Test public void localDeleteReservesIdDoesNotUploadAndKeepsUncertainStock() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        String db="local-delete-test.db";
        FakeCloud cloud=new FakeCloud();
        CloudClient client=new CloudClient(new CloudClient.Config("https://isolated.example",
            "sb_publishable_stock_fixture","fixture_user"),cloud);
        JSONObject uploaded,pending,uncertain;
        try(BrewStore store=new BrewStore(ctx,db)) {
            uploaded=session(store,false,25).finish(START+251);
            pending=session(store,false,26).finish(START+251);
            uncertain=session(store,true,27).finish(START+251);
            store.markUploaded(uploaded.getString("id"));
            store.changeStockState(uncertain.getString("id"),WatchStock.NONE,WatchStock.SENT,REV);
            assertEquals(BrewStore.Removal.STOCK_PENDING,store.deleteLocalCup(uncertain.getString("id")));
            assertEquals(BrewStore.Removal.DELETED,store.deleteLocalCup(uploaded.getString("id")));
            assertEquals(BrewStore.Removal.DELETED,store.deleteLocalCup(pending.getString("id")));
            assertEquals(BrewStore.Removal.MISSING,store.deleteLocalCup(pending.getString("id")));
        }
        try(BrewStore store=new BrewStore(ctx,db)) {
            assertEquals(1,store.history().length());
            assertEquals(uncertain.getString("id"),store.pending().getJSONObject(0).getString("id"));
            assertThrows(IllegalArgumentException.class,()->store.saveCup(uploaded));
            assertThrows(IllegalArgumentException.class,()->store.saveCup(pending));
            assertThrows(IOException.class,()->WatchCloud.syncCup(store,client,SCOPE,()->true,pending));
            assertEquals(0,cloud.calls);
            store.markUploaded(pending.getString("id"));
            assertEquals(1,store.history().length());
        }
    }

    @Test public void migrationFromV2PreservesRowsAndAddsRemovalTombstones() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        String db="stock-schema-v2-delete-test.db";
        JSONObject cup;
        try(BrewStore seed=new BrewStore(ctx,"stock-schema-v2-fixture.db")) {
            cup=session(seed,false,28).finish(START+251);
        }
        try(SQLiteDatabase v2=ctx.openOrCreateDatabase(db,Context.MODE_PRIVATE,null)) {
            v2.execSQL("CREATE TABLE cups (seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL,payload TEXT NOT NULL,uploaded INTEGER NOT NULL,stock_state INTEGER NOT NULL DEFAULT 0,stock_revision TEXT)");
            writeLegacy(v2,cup,1);
            v2.setVersion(2);
        }
        try(BrewStore upgraded=new BrewStore(ctx,db)) {
            assertTrue(upgraded.history().getJSONObject(0).getBoolean("uploaded"));
            assertEquals(BrewStore.Removal.DELETED,upgraded.deleteLocalCup(cup.getString("id")));
            assertEquals(0,upgraded.history().length());
            assertThrows(IllegalArgumentException.class,()->upgraded.saveCup(cup));
        }
    }

    @Test public void incompleteYieldDoesNotBlockTheNextCup() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        FakeCloud fake=new FakeCloud();
        CloudClient client=new CloudClient(new CloudClient.Config("https://isolated.example",
            "sb_publishable_stock_fixture","fixture_user"),fake);
        try(BrewStore store=new BrewStore(ctx,"sync-queue-test.db")) {
            JSONObject uncertain=session(store,false,11).finish(START+251);
            BrewSession brew=session(store,false,12);
            brew.sample(START+430,25,0);
            brew.sample(START+630,25,0);
            JSONObject stable=brew.finish(START+651);
            fake.failNoteLookup=true;
            assertEquals("同步待重试",WatchCloud.syncPending(store,client,SCOPE,()->true,null,false));
            assertEquals(1,fake.calls);
            assertEquals(2,store.pending().length());
            fake.failNoteLookup=false;
            assertEquals("已同步 2 杯",WatchCloud.syncPending(store,client,SCOPE,()->true,null,false));
            assertEquals(0,store.pending().length());
            assertFalse(fake.notes.get(uncertain.getString("id")).getJSONObject("data").getJSONObject("params").has("water"));
            assertEquals("25 g",fake.notes.get(stable.getString("id")).getJSONObject("data").getJSONObject("params").getString("water"));
            assertEquals(2,fake.noteWrites);
        }
    }

    @org.robolectric.annotation.Implements(value=android.graphics.Bitmap.class, minSdk=35)
    public static class FailOnePng extends org.robolectric.shadows.ShadowLegacyBitmap {
        static int failures;
        @org.robolectric.annotation.Implementation
        protected boolean compress(android.graphics.Bitmap.CompressFormat format,int quality,OutputStream stream) {
            if(failures>0) { failures--; return false; }
            try {
                stream.write(java.util.Base64.getDecoder().decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j0X0AAAAASUVORK5CYII="));
                return true;
            } catch(IOException e) { throw new AssertionError(e); }
        }
    }

    @Test @Config(shadows=FailOnePng.class)
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    public void localEncodingFailureLeavesOnlyThatCupPending() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        FakeCloud fake=new FakeCloud();
        CloudClient client=new CloudClient(new CloudClient.Config("https://isolated.example",
            "sb_publishable_stock_fixture","fixture_user"),fake);
        try(BrewStore store=new BrewStore(ctx,"sync-encoding-test.db")) {
            JSONObject bad=session(store,true,13).finish(START+251);
            JSONObject good=session(store,false,14).finish(START+251);
            FailOnePng.failures=1;
            assertEquals("已同步 1 杯 · 1 杯笔记无法生成，已保留",WatchCloud.syncPending(store,client,SCOPE,()->true,null,false));
            assertEquals(3,fake.calls);
            assertEquals(0,fake.stockWrites);
            assertTrue(store.isPending(bad.getString("id")));
            assertFalse(store.isPending(good.getString("id")));
            assertEquals(good.getString("id"),fake.note.getString("id"));
        }
    }

    private static final class FakeCloud implements CloudClient.ConnectionFactory {
        JSONObject note,beanData;
        final java.util.Map<String,JSONObject> notes=new java.util.HashMap<>();
        String revision=REV;
        boolean loseNextRead, failNoteLookup;
        int calls,noteWrites,stockWrites;
        FakeCloud() throws Exception { beanData=new JSONObject().put("remaining","35").put("beanType","filter"); }
        @Override public HttpsURLConnection open(URL url) {
            assertEquals("isolated.example",url.getHost()); calls++;
            return new HttpsURLConnection(url) {
                final ByteArrayOutputStream out=new ByteArrayOutputStream();
                String result;
                @Override public void setRequestMethod(String verb) { method=verb; }
                @Override public OutputStream getOutputStream() { return out; }
                @Override public int getResponseCode() throws IOException {
                    try {
                        assertEquals("sb_publishable_stock_fixture",getRequestProperty("apikey"));
                        assertFalse(getInstanceFollowRedirects());
                        if(url.getPath().endsWith("/brewing_notes")) {
                            if(method.equals("POST")) {
                                note=new JSONObject(out.toString("UTF-8"));
                                assertNull(notes.put(note.getString("id"),note));
                                noteWrites++; throw new IOException("note ACK lost");
                            }
                            assertEquals("GET",method);
                            if(failNoteLookup) throw new IOException("unreachable fixture");
                            String query=URLDecoder.decode(url.getQuery(),"UTF-8");
                            String id=query.substring(query.indexOf("&id=eq.")+7).split("&",2)[0];
                            JSONObject found=notes.get(id);
                            JSONArray rows=new JSONArray();
                            if(found!=null) rows.put(new JSONObject().put("id",found.getString("id"))
                                .put("watchCupId",found.getString("id")).put("user_id","fixture_user")
                                .put("deleted_at",JSONObject.NULL));
                            result=rows.toString();
                        } else {
                            assertEquals("/rest/v1/coffee_beans",url.getPath());
                            String query=URLDecoder.decode(url.getQuery(),"UTF-8");
                            assertTrue(query.contains("id=eq.fixture&") && query.contains("user_id=eq.fixture_user&"));
                            if(method.equals("PATCH")) {
                                assertNotNull(note);
                                assertTrue(query.endsWith("&updated_at=eq."+revision));
                                JSONObject written=new JSONObject(out.toString("UTF-8"));
                                beanData=written.getJSONObject("data"); revision=written.getString("updated_at");
                                stockWrites++; loseNextRead=true; throw new IOException("stock ACK lost");
                            }
                            assertEquals("GET",method);
                            if(loseNextRead) { loseNextRead=false; throw new IOException("readback lost"); }
                            result=new JSONArray().put(new JSONObject().put("id","fixture").put("user_id","fixture_user")
                                .put("data",beanData).put("updated_at",revision)).toString();
                        }
                        return 200;
                    } catch(org.json.JSONException malformed) { throw new AssertionError(malformed); }
                }
                @Override public InputStream getInputStream() { return new ByteArrayInputStream(result.getBytes(StandardCharsets.UTF_8)); }
                @Override public void connect() { throw new AssertionError("No real connection"); }
                @Override public void disconnect() {}
                @Override public boolean usingProxy() { return false; }
                @Override public String getCipherSuite() { return null; }
                @Override public Certificate[] getLocalCertificates() { return null; }
                @Override public Certificate[] getServerCertificates() { return null; }
            };
        }
    }

    private static void writeLegacy(SQLiteDatabase db,JSONObject cup,int uploaded) throws Exception {
        ContentValues v=new ContentValues();
        v.put("id",cup.getString("id")); v.put("payload",cup.toString()); v.put("uploaded",uploaded);
        db.insertOrThrow("cups",null,v);
    }
}
