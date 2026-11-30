package coffee.bookoo.brew.watch;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Network is never on the UI thread; the phone only supplies a network route. */
final class WatchCloud {
    private static WatchCloud instance;
    static synchronized WatchCloud get(Context context) {
        if (instance==null) instance=new WatchCloud(context.getApplicationContext());
        return instance;
    }
    private final Context app;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private static final long RETRY_MS=30_000L;
    private long nextAuto=0;
    private boolean busy;
    private boolean uploadAfterCurrent;
    private String message="";
    private enum Mode { AUTO, MANUAL, REFRESH, ONE }
    private WatchCloud(Context app) { this.app=app; }
    boolean busy() { return busy; }
    // Both submit and this confirmation run on the main thread. No writer can start between the check and deletion.
    BrewStore.Removal deleteLocalCup(String id) {
        if (busy) return BrewStore.Removal.SYNC_BUSY;
        return BrewSession.get(app).store().deleteLocalCup(id);
    }
    String message() { return message; }
    void autoUpload() { submit(Mode.AUTO,null,null); }
    void upload(Runnable done) { submit(Mode.MANUAL,null,done); }
    void refresh(Runnable done) { submit(Mode.REFRESH,null,done); }
    void uploadOne(String id,Runnable done) { submit(Mode.ONE,id,done); }
    void afterSave() {
        message="已保存 · 等待上传";
        if (busy) uploadAfterCurrent=true;
        else upload(null);
    }
    private void submit(Mode mode,String one,Runnable done) {
        long now=SystemClock.elapsedRealtime();
        if (busy || (mode==Mode.AUTO && now<nextAuto)) return;
        nextAuto=now+RETRY_MS;
        busy=true;
        if (mode!=Mode.AUTO) message=mode==Mode.REFRESH?"正在更新豆单…":"正在上传…";
        worker.execute(()->{
            String result=null;
            try {
                CloudClient.Config config=CloudSettings.load(app);
                if (config==null) {
                    if (mode!=Mode.AUTO) result="请先设置云连接";
                } else {
                    BrewStore store=BrewSession.get(app).store();
                    if (mode==Mode.REFRESH) {
                        JSONArray beans=new CloudClient(config).listBeans();
                        if (sameScope(config)) {
                            store.replaceBeans(config.scope,beans);
                            result="豆单已更新 · "+beans.length()+" 款";
                        } else result="云连接已切换，请重新更新";
                    } else {
                        result=syncPending(store,new CloudClient(config),config.scope,()->sameScope(config),one,mode==Mode.AUTO);
                    }
                }
            } catch (Exception failure) {
                // Credentials, URLs and server response bodies never enter UI/logs.
                if (mode!=Mode.AUTO) result=mode==Mode.REFRESH?"更新失败 · 保留原豆单":"未能同步 · 本地记录保留";
            }
            final String text=result;
            main.post(()->{
                busy=false;
                if (text!=null) message=text;
                if (done!=null) done.run();
                if (uploadAfterCurrent) { uploadAfterCurrent=false; upload(null); }
            });
        });
    }
    static String syncPending(BrewStore store,CloudClient client,String expectedScope,WatchStock.CurrentScope scope,
                              String one,boolean auto) throws Exception {
        JSONArray pending=store.pending();
        int uploaded=0, invalid=0, other=0, stockConfirmed=0, stockReview=0;
        boolean retry=false;
        for (int i=0;i<pending.length() && uploaded<5;i++) {
            JSONObject cup=pending.getJSONObject(i);
            if (one==null ? cup.optBoolean("partial") : !one.equals(cup.getString("id"))) continue;
            if (!expectedScope.equals(cup.getString("scope"))) { other++; continue; }
            if (!scope.valid()) { other++; break; }
            try {
                int status=syncCup(store,client,expectedScope,scope,cup);
                if(status==WatchStock.CONFIRMED) stockConfirmed++;
                if(status==WatchStock.REVIEW) stockReview++;
                uploaded++;
            } catch (InvalidLocalNote failure) {
                // Leave this cup pending; a local encoding failure must not spend the upload budget.
                invalid++;
            } catch (Exception failure) {
                // Stop on network/storage failures, including unsettled inventory writes.
                retry=true;
                break;
            }
        }
        if(stockConfirmed>0) try {
            if(scope.valid()) {
                JSONArray fresh=client.listBeans();
                if(scope.valid()) store.replaceBeans(expectedScope,fresh);
            }
        } catch(Exception ignored) { /* The stock write is already confirmed. Keep the last good list. */ }
        String result=uploaded>0 ? "已同步 "+uploaded+" 杯" : "";
        if(retry) result+=(result.isEmpty()?"":" · ")+"同步待重试";
        if(invalid>0) result+=(result.isEmpty()?"":" · ")+invalid+" 杯笔记无法生成，已保留";
        if(stockReview>0) result+=" · "+stockReview+" 杯库存待核对";
        if(!result.isEmpty()) return result;
        return auto?null:other>0?"记录属于另一云连接":"没有待同步记录";
    }

    private static final class InvalidLocalNote extends Exception {
        private static final long serialVersionUID=1L;
        InvalidLocalNote(org.json.JSONException cause) { super(cause); }
    }

    static int syncCup(BrewStore store,CloudClient client,String expectedScope,WatchStock.CurrentScope scope,
                       JSONObject cup) throws Exception {
        String id=cup.getString("id");
        if(!expectedScope.equals(cup.getString("scope")) || !scope.valid())
            throw new java.io.IOException("Cloud connection changed");
        if(!store.isPending(id)) throw new java.io.IOException("Cup no longer pending");
        JSONObject note;
        try { note=WatchNote.build(cup); }
        catch(org.json.JSONException failure) { throw new InvalidLocalNote(failure); }
        client.upload(note);
        int status=WatchStock.NONE;
        if(BrewStore.stockEligible(cup)) {
            status=WatchStock.reconcile(client,new WatchStock.Journal() {
                @Override public WatchStock.Attempt read() { return store.stockAttempt(id); }
                @Override public void change(int from,int to,String revision) { store.changeStockState(id,from,to,revision); }
            },scope,cup.getJSONObject("bean").getString("id"),id,
                java.math.BigDecimal.valueOf(cup.getDouble("doseG")));
        }
        // ACK only after note readback and a terminal inventory outcome.
        store.markUploaded(id);
        return status;
    }

    private boolean sameScope(CloudClient.Config cfg) throws Exception {
        CloudClient.Config current=CloudSettings.load(app);
        return current!=null && current.scope.equals(cfg.scope) && current.key.equals(cfg.key);
    }
}
