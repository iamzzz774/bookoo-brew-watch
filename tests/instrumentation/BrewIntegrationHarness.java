package coffee.bookoo.brew.watch;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/** Separate same-signed install-time tool. Never makes a production POST. */
public final class BrewIntegrationHarness extends Instrumentation {
    private String mode;
    @Override public void onCreate(Bundle args) { super.onCreate(args); mode=args.getString("mode","fixture"); start(); }
    @Override public void onStart() {
        Bundle out=new Bundle();
        Context app=getTargetContext();
        String stage="initialization";
        try {
            if ("setup".equals(mode)) {
                stage="secure input";
                JSONObject raw;
                try (InputStream in=new ParcelFileDescriptor.AutoCloseInputStream(getUiAutomation().executeShellCommand("cat /data/local/tmp/bookoo-watch-setup.json"))) {
                    ByteArrayOutputStream data=new ByteArrayOutputStream(); byte[] buffer=new byte[512]; int n;
                    while ((n=in.read(buffer))!=-1) { if (data.size()+n>8192) throw new IllegalArgumentException(); data.write(buffer,0,n); }
                    raw=new JSONObject(new String(data.toByteArray(),StandardCharsets.UTF_8));
                }
                CloudClient.Config config=new CloudClient.Config(raw.getString("url"),raw.getString("anonKey"),raw.getString("userId"));
                if (config.isLegacy()) throw new IllegalArgumentException();
                CloudClient.Config existing=CloudSettings.load(app);
                if (existing!=null && (!existing.scope.equals(config.scope) || !existing.key.equals(config.key))) throw new IllegalStateException();
                stage="real read-only HTTPS bean list";
                JSONArray beans=new CloudClient(config).listBeans();
                stage="local cache and encrypted setup";
                BrewSession.get(app).store().replaceBeans(config.scope,beans);
                CloudSettings.save(app,config);
                out.putString("stream","\nWatch GET and encrypted setup passed; cached beans="+beans.length()+"; production POSTs=0.\n");
            } else if ("verify".equals(mode)) {
                stage="cold process keystore/cache readback";
                CloudClient.Config config=CloudSettings.load(app);
                if (config==null || config.isLegacy()) throw new IllegalStateException();
                int count=BrewSession.get(app).store().beans(config.scope).length();
                out.putString("stream","\nCold process: encrypted configuration and bean cache readable; cached beans="+count+".\n");
            } else if ("historyCheck".equals(mode)) {
                stage="local history readback";
                BrewStore store=BrewSession.get(app).store();
                JSONArray history=store.history();
                byte[] digest=java.security.MessageDigest.getInstance("SHA-256")
                    .digest(history.toString().getBytes(StandardCharsets.UTF_8));
                StringBuilder hash=new StringBuilder();
                for(byte b:digest) hash.append(String.format(java.util.Locale.ROOT,"%02x",b&255));
                out.putString("stream","\nHistory readback: cups="+history.length()+" pending="+store.pending().length()
                    +" draft="+store.hasDraft()+" sha256="+hash+". No network.\n");
            } else if ("activeProtection".equals(mode)) {
                stage="isolated active protection";
                final String name="brew-protection-fixture.db";
                if(!"OWW261".equals(android.os.Build.MODEL)) throw new AssertionError("wrong target");
                if(!app.getSystemService(android.os.PowerManager.class).isInteractive()) throw new AssertionError("display not interactive");
                java.lang.reflect.Field lock=BrewSession.class.getDeclaredField("brewScreen");
                lock.setAccessible(true);
                Throwable[] failure={null};
                try(BrewStore store=new BrewStore(app,name)) {
                    BrewSession session=new BrewSession(store);
                    runOnMainSync(()->{
                        try {
                            long start=android.os.SystemClock.elapsedRealtime();
                            session.begin(new String(new char[64]).replace('\0','a'),null,15,92,"V60",0,1795740300000L,start);
                            session.armPourAlerts(app,start);
                            android.os.PowerManager.WakeLock held=(android.os.PowerManager.WakeLock)lock.get(session);
                            if(held==null || !held.isHeld()) throw new AssertionError("brew wakelock not held");
                            session.discardActive();
                            if(held.isHeld() || lock.get(session)!=null || store.hasDraft()) throw new AssertionError("brew protection not released");
                            if(!app.getSystemService(android.os.Vibrator.class).hasVibrator()) throw new AssertionError("no vibrator");
                            PourAlerts.vibrate(app);
                        } catch(Throwable e) { failure[0]=e; }
                        finally { if(session.isRecording()) session.discardActive(); }
                    });
                    if(failure[0]!=null) throw failure[0];
                } finally { app.deleteDatabase(name); }
                out.putString("stream","\nX3 active screen lock acquired and released; vibrator available, preview requested. No scale commands, network, or production brew data.\n");
            } else if ("preferencesCheck".equals(mode)) {
                stage="isolated v2 preference wire and bean cache";
                final String fixture="bookoo-preferences-fixture.db";
                JSONObject legacy=new JSONObject().put("kind",EquipmentPresets.KIND).put("schemaVersion",1)
                    .put("dripperPresets",new JSONArray().put("GX2").put("RF")).put("lastDripper","RF")
                    .put("grinderPresets",new JSONArray()).put("lastGrinder",JSONObject.NULL).put("mt80Enabled",false);
                EquipmentPresets base=EquipmentPresets.from(legacy);
                if(base.extended || base.preferredDoseTicks("GX2")!=0) throw new AssertionError();
                JSONObject v2=new JSONObject(legacy.toString()).put("schemaVersion",2)
                    .put("dripperByProcess",new JSONObject().put("水洗","GX2"))
                    .put("doseTicksByDripper",new JSONObject().put("GX2",31).put("RF",36));
                EquipmentPresets decoded=EquipmentPresets.from(v2);
                try(BrewStore store=new BrewStore(app,fixture)) {
                    String scope="fixture";
                    store.replaceBeans(scope,new JSONArray().put(new JSONObject().put("id","fixture-a")
                        .put("name","测试").put("remaining",80).put("process","水洗")));
                    String process=store.beans(scope).getJSONObject(0).getString("process");
                    if(!decoded.sameEquipment(base) || !"GX2".equals(decoded.preferredDripper(process))
                       || decoded.preferredDoseTicks(decoded.preferredDripper(process))!=31
                       || decoded.preferredDoseTicks("RF")!=36 || decoded.preferredDoseTicks(process)!=0
                       || decoded.preferredDoseTicks("V60")!=0)
                        throw new AssertionError();
                } finally { app.deleteDatabase(fixture); }
                out.putString("stream","\nPASS: Android v1 fallback and v2 dripper doses: GX2 15.5 g, RF 18 g; no dose for process or unconfigured dripper. No production writes.\n");
            } else if ("verifyEquipment".equals(mode)) {
                stage="read-only equipment endpoint";
                CloudClient.Config config=CloudSettings.load(app);
                if(config==null) throw new IllegalStateException();
                try {
                    EquipmentPresets snapshot=new CloudClient(config).equipmentPresets();
                    out.putString("stream","\nEquipment endpoint GET: "+(snapshot==null?"scope has no published snapshot":"valid scoped snapshot")+". No writes.\n");
                } catch(java.io.IOException error) {
                    String sanitized=error.getMessage();
                    if(sanitized==null || !sanitized.matches("Cloud HTTP \\d{3}")) sanitized="request or schema validation failed";
                    out.putString("stream","\nEquipment endpoint GET: "+sanitized+". No writes.\n");
                }
            } else if ("fixture".equals(mode)) {
                stage="isolated local capture + PNG";
                final String fixture="brew-integration-fixture.db";
                app.deleteDatabase(fixture);
                try (BrewStore store = new BrewStore(app, fixture)) {
                    BrewSession session=new BrewSession(store);
                    String scope=new String(new char[64]).replace('\0','a');
                    JSONObject bean=new JSONObject().put("id","fixture-bean").put("name","Synthetic bean").put("roaster","Fixture").put("remaining",99.0);
                    store.replaceBeans(scope,new JSONArray().put(bean));
                    session.begin(scope,store.beans(scope).getJSONObject(0),15,92,"V60",EquipmentPresets.MT80,100,1795740300000L,10000);
                    for (int t=0;t<=93000;t+=200) session.sample(10000+t,100+Math.min(225,t/300.0),t<67500?3.3:0);
                    JSONObject cup=session.finish(103000,(actualScope,id,at,beanId)->{
                        if(!scope.equals(actualScope) || !id.startsWith("bookoo-") || at!=1795740300000L || !"fixture-bean".equals(beanId)) throw new AssertionError();
                        try {
                            return new JSONObject().put("schemaVersion",1).put("model",Mt80Selection.MODEL)
                                .put("source",Mt80Selection.SNAPSHOT_SOURCE).put("bladeGapUm",260)
                                .put("feedingRpm",40).put("grindRpm",850);
                        } catch(org.json.JSONException e) { throw new AssertionError(e); }
                    });
                    if (cup.getBoolean("partial") || store.pending().length()!=1) throw new AssertionError();
                    JSONObject note=WatchNote.build(store.pending().getJSONObject(0));
                    if(!EquipmentPresets.MT80.equals(note.getJSONObject("params").getString("grinder"))) throw new AssertionError("selected grinder lost");
                    if(note.getJSONObject("grinderRecord").getInt("bladeGapUm")!=260 || !"40 rpm".equals(note.getJSONObject("params").getString("feedingRpm"))) throw new AssertionError();
                    if(!cup.getString("id").equals(note.getJSONObject("bookoo").getString("watchCupId")) || !"225 g".equals(note.getJSONObject("params").getString("water"))) throw new AssertionError();
                    byte[] png=android.util.Base64.decode(note.getString("image").split(",",2)[1],android.util.Base64.DEFAULT);
                    BitmapFactory.Options size=new BitmapFactory.Options(); size.inJustDecodeBounds=true;
                    BitmapFactory.decodeByteArray(png,0,png.length,size);
                    if(size.outWidth!=900 || size.outHeight!=520) throw new AssertionError();
                    store.markUploaded(cup.getString("id"));
                    if(store.pending().length()!=0 || !store.history().getJSONObject(0).getBoolean("uploaded")) throw new AssertionError();
                    stage="isolated no-yield PNG";
                    session.begin(scope,bean,15,92,"V60",100,1795740300003L,150000);
                    session.sample(150000,100,0); session.sample(150200,132,1.5); session.sample(150400,135,1.5);
                    JSONObject dripping=WatchNote.build(session.finish(150450));
                    JSONObject params=dripping.getJSONObject("params");
                    if(dripping.getJSONObject("bookoo").getBoolean("partial") || params.has("water") || params.has("ratio")
                        || !"15 g".equals(params.getString("coffee")) || !dripping.getString("notes").contains("出液未确认")) throw new AssertionError();
                    png=android.util.Base64.decode(dripping.getString("image").split(",",2)[1],android.util.Base64.DEFAULT);
                    BitmapFactory.decodeByteArray(png,0,png.length,size);
                    if(size.outWidth!=900 || size.outHeight!=520) throw new AssertionError();
                    stage="isolated interrupted brew and recovery";
                    // An interrupted middle, even with a fresh end, must not auto-publish.
                    session.begin(scope,bean,15,92,"V60",100,1795740300001L,200000);
                    session.sample(200050,100,0); session.sample(204000,250,0); session.sample(204300,251,0);
                    JSONObject partial=session.finish(204500);
                    if(!partial.getBoolean("partial") || partial.has("grinderRecord")) throw new AssertionError();
                    if(WatchNote.prepare(partial).note.getJSONObject("params").has("grinder")) throw new AssertionError("legacy data defaulted to a grinder");
                    session.begin(scope,bean,15,92,"V60","手摇磨豆机",241,100,1795740300002L,300000);
                    session.sample(300050,100,0); session.sample(300400,110,0); session.sample(300950,120,0);
                    BrewSession recovered=new BrewSession(store);
                    JSONObject manual=WatchNote.prepare(recovered.recoverInterrupted()).note;
                    if(!"手摇磨豆机".equals(manual.getJSONObject("params").getString("grinder")) || manual.has("grinderRecord")
                        || !"24.1".equals(manual.getJSONObject("params").getString("grindSize"))) throw new AssertionError("manual grinder setting not restored from draft");
                } finally { app.deleteDatabase(fixture); }
                out.putString("stream","\nIsolated X3 capture/database/stable and no-yield PNG/MT80 note/ACK bookkeeping and draft recovery passed. No BLE commands or network.\n");
            } else throw new IllegalArgumentException();
            finish(Activity.RESULT_OK,out);
        } catch(Throwable failure) {
            if("fixture".equals(mode)) android.util.Log.e("BookooWatchTest","Isolated fixture failed",failure);
            out.putString("stream","\nFailed at "+stage+" ("+failure.getClass().getSimpleName()+").\n");
            finish(Activity.RESULT_CANCELED,out);
        }
    }
}
