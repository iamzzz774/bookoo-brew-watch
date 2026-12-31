package coffee.bookoo.brew.watch;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Watch is a read-only consumer; no network request before an explicit sync action. */
final class WatchEquipment {
    private static WatchEquipment singleton;
    static synchronized WatchEquipment get(Context c) {
        if(singleton==null) singleton=new WatchEquipment(c.getApplicationContext());
        return singleton;
    }
    private final Context app;
    private final SharedPreferences cache;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService net=Executors.newSingleThreadExecutor();
    private boolean running;
    enum Result { SYNCED, MISSING, NO_CONNECTION, FAILED }
    private WatchEquipment(Context app) { this.app=app; cache=app.getSharedPreferences("phone-equipment-v1",Context.MODE_PRIVATE); }
    EquipmentPresets cached() {
        try {
            CloudClient.Config cfg=CloudSettings.load(app);
            String raw=cache.getString("snapshot",null);
            if(cfg==null || raw==null || raw.length()>131072) return null;
            JSONObject envelope=new JSONObject(raw);
            return cfg.scope.equals(envelope.optString("scope"))?EquipmentPresets.from(envelope.getJSONObject("data")):null;
        } catch(Exception ignored) { return null; }
    }
    boolean refresh(java.util.function.Consumer<Result> done) {
        if(running) return false;
        running=true;
        net.execute(()->{
            Result outcome=Result.FAILED;
            try {
                CloudClient.Config cfg=CloudSettings.load(app);
                if(cfg==null) outcome=Result.NO_CONNECTION;
                else {
                    CloudClient client=new CloudClient(cfg);
                    EquipmentPresets found=client.equipmentPresets();
                    if(found!=null && found.needsBeanProcess()) try {
                        BrewStore store=BrewSession.get(app).store();
                        org.json.JSONArray cachedBeans=store.beans(cfg.scope);
                        boolean missing=cachedBeans.length()==0;
                        for(int i=0;i<cachedBeans.length() && !missing;i++) missing=!cachedBeans.getJSONObject(i).has("process");
                        if(missing) {
                            org.json.JSONArray fresh=client.listBeans();
                            CloudClient.Config active=CloudSettings.load(app);
                            if(active!=null && active.scope.equals(cfg.scope) && active.key.equals(cfg.key)) store.replaceBeans(cfg.scope,fresh);
                        }
                    } catch(Exception ignored) { /* Presets can still sync without a fresh bean list. */ }
                    CloudClient.Config current=CloudSettings.load(app);
                    if(current!=null && current.scope.equals(cfg.scope) && current.key.equals(cfg.key)) {
                        if(found==null) outcome=Result.MISSING;
                        else {
                            String snapshot=new JSONObject().put("scope",cfg.scope).put("data",new JSONObject(found.encoded)).toString();
                            if(snapshot.equals(cache.getString("snapshot",null)) || cache.edit().putString("snapshot",snapshot).commit()) outcome=Result.SYNCED;
                        }
                    }
                }
            } catch(Exception ignored) { /* Empty, offline and invalid responses never replace a good cache. */ }
            Result result=outcome;
            main.post(()->{ running=false; done.accept(result); });
        });
        return true;
    }
}
