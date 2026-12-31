package coffee.bookoo.brew.watch;

import android.app.*;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.*;
import android.os.*;
import android.util.Log;
import java.util.*;

/** One bounded discovery attempt; only explicit brews can use the verified link's timer. */
public final class ScaleService extends Service {
    static final String TAG="BookooWatchProbe", STOP="coffee.bookoo.brew.watch.STOP";
    static final String MANUAL="manual";
    static final String PEER_PREFS="scale-link", LAST_PEER="verified-peer";
    private static final long NO_READINGS_MS=8_000;
    private static final long SCAN_MS=10_000, SETUP_MS=15_000, FIRST_FRAME_MS=5_000;
    private static final long MTU_SETTLE_MS=350;
    private static final int PHONE_MTU=512;
    private static final UUID SERVICE=uuid("0ffe"), WEIGHT=uuid("ff11"), TIMER=uuid("ff12"), CCCD=uuid("2902");
    private static final int TARE=0x01, START_TIMER=0x04, STOP_TIMER=0x05, RESET_TIMER=0x06;
    private enum Phase { SCAN, CONNECT, MTU_SETTLE, MTU, SERVICES, CCCD, FIRST_FRAME, LIVE }
    private static UUID uuid(String id) { return UUID.fromString("0000"+id+"-0000-1000-8000-00805f9b34fb"); }
    static final class Snapshot {
        final String state;
        final Telemetry.Reading reading;
        final long count, dark, lastAt;
        final float[] curve;
        Snapshot(String state, Telemetry.Reading reading, Telemetry.Stats stats, float[] curve) {
            this.state=state; this.reading=reading; count=stats.count; dark=stats.darkCount;
            lastAt=stats.lastAt; this.curve=curve;
        }
    }
    static Snapshot snapshot = new Snapshot("未连接",null,new Telemetry.Stats(),new float[0]);
    static boolean active;
    static final ScaleRetry retry=new ScaleRetry();
    private static ScaleService current;
    private static boolean discoveryVisible;
    private static String verifiedPeer;
    static void setDiscoveryVisible(boolean visible) { discoveryVisible=visible; }
    static void resumeUi() {
        discoveryVisible=true;
        if (current!=null && current.retainedWhileAsleep) {
            current.retainedWhileAsleep=false;
            current.wokeAt=SystemClock.elapsedRealtime();
            Log.i(TAG,"UI resumed on existing scale link "+current.stats.report(SystemClock.elapsedRealtime()));
        }
    }
    static void pauseUi(Context context,boolean allowWristSleep) {
        discoveryVisible=false;
        if (!BrewSession.get(context).isRecording() && current!=null) current.pauseIdleLink(allowWristSleep);
    }
    static void disconnectByUser(Context context) {
        if (BrewSession.get(context).isRecording()) return;
        retry.disconnect();
        if (current!=null) current.finish("未连接");
    }
    static void disconnectForTimerOnly() {
        if (current!=null) current.finish("未连接");
    }
    static void restartStaleLink() {
        if (current!=null && current.awaitingOrReceivingFrames() && !current.stats.fresh(SystemClock.elapsedRealtime())) {
            current.finish("未连接");
        }
    }
    static void clearPlot() {
        if (current==null) return;
        current.historyCursor=current.historySize=0;
        current.lastPoint=-1;
        current.publish(current.state);
    }
    static boolean tarePending() { return current!=null && current.tareAfter>=0; }
    static boolean canTare(Context context) {
        ScaleService s=current;
        if(s==null || !discoveryVisible || BrewSession.get(context).isRecording() || s.phase!=Phase.LIVE ||
            s.timerOwned || s.timerWrite!=0 || s.tareAfter>=0 || s.timerCharacteristic==null ||
            !s.stats.fresh(SystemClock.elapsedRealtime())) return false;
        return (s.timerCharacteristic.getProperties() & (BluetoothGattCharacteristic.PROPERTY_WRITE |
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE))!=0;
    }
    static boolean tare(Context context) {
        if(!canTare(context)) return false;
        ScaleService s=current;
        if(!s.writeScaleCommand(TARE)) return false;
        s.tareAfter=Long.MAX_VALUE;
        return true;
    }
    static boolean startCupTimer(Context context) {
        ScaleService s=current;
        if(s==null || !BrewSession.get(context).isRecording() || BrewSession.get(context).isTimerOnly() || s.timerOwned ||
                !s.stats.fresh(SystemClock.elapsedRealtime()) || !s.writeScaleCommand(RESET_TIMER)) return false;
        s.timerOwned=true;
        return true;
    }
    static void stopCupTimer(Context context) {
        ScaleService s=current;
        if(s==null || !s.timerOwned || BrewSession.get(context).isRecording()) return;
        s.timerOwned=false;
        if(s.timerWrite==START_TIMER) s.stopAfterStart=true;
        else if(s.timerWrite!=RESET_TIMER) s.writeScaleCommand(STOP_TIMER);
    }
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Map<String,BluetoothDevice> candidates=new LinkedHashMap<>();
    private final Telemetry.Stats stats=new Telemetry.Stats();
    private final float[] history=new float[72];
    private int historyCursor, historySize;
    private long lastPoint=-1;
    private boolean retainedWhileAsleep;
    private long wokeAt=-1;
    private final Object token=new Object();
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic timerCharacteristic;
    private boolean timerOwned, stopAfterStart;
    private int timerWrite;
    private long tareAfter=-1;
    private String candidatePeer;
    private String requiredPeer;
    private String preferredPeer;
    private long scanStartedAt;
    private boolean reconnectingBrew;
    private volatile PowerManager power;
    private boolean scanning, finishing;
    private Phase phase=Phase.SCAN;
    private int advertisements, matchingAdvertisements, nonConnectable, earlyNotifications, notifications;
    private Telemetry.Reading reading;
    private String state="未连接";
    private final Runnable setupTimeout=()->finish("连接／订阅超时");
    private final Runnable scanTimeout=()->scanDone(false);
    private final Runnable firstFrameTimeout=()->finish("未收到有效称重数据");
    private final Runnable timerTimeout=()->{
        // Do not issue Start from a late reset callback, or attribute an old callback to a new operation.
        timerOwned=false;
        stopAfterStart=false;
        Log.w(TAG,"scale command did not complete; will not retry");
        if(timerWrite==TARE) {
            tareWarning();
            finish("去皮未确认");
        } else timerWarning();
    };
    private void tareWarning() {
        if(discoveryVisible) android.widget.Toast.makeText(this,"去皮未确认，请检查秤显示",android.widget.Toast.LENGTH_SHORT).show();
    }
    private void timerWarning() {
        if(discoveryVisible && BrewSession.get(this).isRecording()) android.widget.Toast.makeText(this,
            "秤计时未确认 · 手表继续记录",android.widget.Toast.LENGTH_SHORT).show();
    }
    private boolean awaitingOrReceivingFrames() { return phase==Phase.FIRST_FRAME || phase==Phase.LIVE; }
    private void pauseIdleLink(boolean allowWristSleep) {
        if (allowWristSleep && phase==Phase.LIVE && (retainedWhileAsleep || (power!=null && !power.isInteractive()))) {
            if(!retainedWhileAsleep) Log.i(TAG,"idle live link retained during wrist sleep");
            retainedWhileAsleep=true;
            return;
        }
        Log.i(TAG,"idle link released on UI exit or incomplete setup");
        finish("未连接");
    }
    private final Runnable pulse=new Runnable() {
        @Override public void run() {
            if (finishing) return;
            long now=SystemClock.elapsedRealtime();
            if (awaitingOrReceivingFrames()) {
                if (!retainedWhileAsleep && (power==null || power.isInteractive())
                        && stats.lastAt>=0 && now-Math.max(stats.lastAt,wokeAt)>NO_READINGS_MS) {
                    Log.i(TAG,"live link released after telemetry silence");
                    finish("未连接"); return;
                }
                publish(stats.fresh(now) ? "实时称重" : (stats.lastAt>=0 ? "等待新读数" : "已订阅，等待读数"));
                Log.i(TAG,stats.report(now));
            }
            main.postDelayed(this,5000);
        }
    };
    @Override public android.os.IBinder onBind(Intent i) { return null; }
    @Override public int onStartCommand(Intent i,int flags,int id) {
        if (i!=null && STOP.equals(i.getAction())) { disconnectByUser(this); if (!active) stopSelf(); return START_NOT_STICKY; }
        if (active || finishing) return START_NOT_STICKY;
        if (i==null || !discoveryVisible || retry.paused() || BrewSession.get(this).isTimerOnly()) { stopSelf(); return START_NOT_STICKY; }
        active=true;
        current=this;
        try {
            startForeground(101,notification());
            power=getSystemService(PowerManager.class);
            begin(i.getBooleanExtra(MANUAL,false));
        } catch (RuntimeException ex) { finish("蓝牙不可用或未授权"); }
        return START_NOT_STICKY;
    }
    private Notification notification() {
        String channel="scale_probe";
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(channel,"咖啡秤连接",NotificationManager.IMPORTANCE_LOW));
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,1,new Intent(this,ScaleService.class).setAction(STOP),PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,channel).setSmallIcon(R.drawable.watch_icon)
            .setContentTitle("BOOKOO Brew · 咖啡秤").setContentText("连接咖啡秤采集读数")
            .setContentIntent(open).setOngoing(true).setLocalOnly(true)
            .addAction(new Notification.Action.Builder(null,"断开",stop).build()).build();
    }
    private void begin(boolean manual) {
        reconnectingBrew=BrewSession.get(this).isRecording();
        requiredPeer=reconnectingBrew?verifiedPeer:null;
        preferredPeer=reconnectingBrew ? requiredPeer : getSharedPreferences(PEER_PREFS,MODE_PRIVATE).getString(LAST_PEER,null);
        BluetoothManager manager=getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter=manager==null?null:manager.getAdapter();
        if (adapter==null || !adapter.isEnabled()) { finish("请在手表打开蓝牙"); return; }
        scanner=adapter.getBluetoothLeScanner();
        if (scanner==null) { finish("无法启用蓝牙扫描"); return; }
        scanning=true;
        scanStartedAt=SystemClock.elapsedRealtime();
        publish("正在查找 BOOKOO 秤");
        Log.i(TAG, manual?"manual discovery":"foreground auto discovery");
        // Unknown peers still need the full candidate window. A known peer must advertise in this scan.
        // During brew reconnect we only accept requiredPeer, so let the BT controller filter in hardware.
        List<ScanFilter> filters = (reconnectingBrew && requiredPeer != null)
            ? Collections.singletonList(new ScanFilter.Builder().setDeviceAddress(requiredPeer).build())
            : Collections.emptyList();
        scanner.startScan(filters,new ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
            .setLegacy(!adapter.isLeExtendedAdvertisingSupported()).build(),scanCallback);
        main.postDelayed(scanTimeout,SCAN_MS);

        main.postDelayed(pulse,5000);
    }
    private final ScanCallback scanCallback=new ScanCallback() {
        @Override public void onScanResult(int type,ScanResult r) {
            if (!isPotentialScale(r)) return;
            dispatch(()->advertisement(r));
        }
        @Override public void onBatchScanResults(List<ScanResult> rs) {
            for (ScanResult r:rs) {
                if (!isPotentialScale(r)) continue;
                dispatch(()->advertisement(r));
            }
        }
        @Override public void onScanFailed(int error) {
            dispatch(()->{ if (scanning) finish("蓝牙扫描失败 · "+error); });
        }
    };
    private static boolean isPotentialScale(ScanResult result) {
        if (result==null) return false;
        BluetoothDevice device=result.getDevice();
        if (device==null) return false;
        ScanRecord record=result.getScanRecord();
        List<ParcelUuid> uuids=record==null?null:record.getServiceUuids();
        String name=record==null?null:record.getDeviceName();
        if (name==null || name.isEmpty()) {
            try { name=device.getName(); } catch (SecurityException ignored) {}
        }
        String normalized=name==null?"":name.trim().toUpperCase(Locale.ROOT);
        if (normalized.contains("MT80") || normalized.contains("MOTTO")) return false;
        boolean knownScaleName=normalized.equals("BOOKOO_SC") || normalized.startsWith("BOOKOO_SC ") || normalized.startsWith("BOOKOO_SC_");
        return knownScaleName || Telemetry.isScaleCandidate(uuids!=null && uuids.contains(new ParcelUuid(SERVICE)),normalized);
    }
    private void dispatch(Runnable action) {
        dispatchAfter(action,0);
    }
    private void dispatchAfter(Runnable action,long delayMs) {
        main.postAtTime(()->{
            if (finishing) return;
            try { action.run(); } catch (RuntimeException ex) { finish("蓝牙操作未完成"); }
        },token,SystemClock.uptimeMillis()+delayMs);
    }
    private void advertisement(ScanResult result) {
        if (!scanning || result==null) return;
        advertisements++;
        ScanRecord record=result.getScanRecord();
        BluetoothDevice device=result.getDevice();
        if (device==null) return;
        List<ParcelUuid> uuids=record==null?null:record.getServiceUuids();
        String name=record==null?null:record.getDeviceName();
        if (name==null || name.isEmpty()) name=device.getName();
        String normalized=name==null?"":name.trim().toUpperCase(Locale.ROOT);
        if (normalized.contains("MT80") || normalized.contains("MOTTO")) return;
        // Published Mini/Ultra names may be present without the service UUID.
        boolean knownScaleName=normalized.equals("BOOKOO_SC") || normalized.startsWith("BOOKOO_SC ") || normalized.startsWith("BOOKOO_SC_");
        if (!knownScaleName &&
                !Telemetry.isScaleCandidate(uuids!=null && uuids.contains(new ParcelUuid(SERVICE)),normalized)) return;
        matchingAdvertisements++;
        if (!result.isConnectable()) { nonConnectable++; return; }
        if (reconnectingBrew && !device.getAddress().equals(requiredPeer)) return;
        candidates.put(device.getAddress(),device);
        if (candidates.size()==1 && device.getAddress().equals(preferredPeer)) scanDone(true);
    }
    private void stopScan() {
        if (!scanning) return;
        scanning=false;
        if (scanner!=null) try { scanner.stopScan(scanCallback); } catch (RuntimeException ignored) {}
    }
    private void scanDone(boolean expedited) {
        if (finishing || !scanning) return;
        main.removeCallbacks(scanTimeout);
        stopScan();
        if (candidates.isEmpty()) { finish("未连接"); return; }
        if (candidates.size()!=1) { finish("发现多台秤，本次未连接"); return; }
        Log.i(TAG,"scale scan completed ms="+(SystemClock.elapsedRealtime()-scanStartedAt)+" verifiedPeer="+expedited);
        publish("正在验证咖啡秤");
        try {
            BluetoothDevice device=candidates.values().iterator().next();
            candidatePeer=device.getAddress();
            phase=Phase.CONNECT;
            gatt=device.connectGatt(this,false,callback,BluetoothDevice.TRANSPORT_LE);
            if (gatt==null) { finish("连接未建立"); return; }
            main.postDelayed(setupTimeout,SETUP_MS);
        } catch (RuntimeException ex) { finish("连接未建立"); }
    }
    private void requestPhoneMtu(BluetoothGatt g) {
        if (finishing || g!=gatt || phase!=Phase.MTU_SETTLE) return;
        phase=Phase.MTU;
        if (g.requestMtu(PHONE_MTU)) return;
        // A rejected request leaves enough room at the default MTU for FF11.
        Log.i(TAG,"mtu request not started; using existing MTU");
        discoverServices(g);
    }
    private void discoverServices(BluetoothGatt g) {
        phase=Phase.SERVICES;
        if (!g.discoverServices()) finish("无法读取服务");
    }
    private final BluetoothGattCallback callback=new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g,int status,int next) {
            dispatch(()->{
                if (g!=gatt) return;
                if (status!=BluetoothGatt.GATT_SUCCESS || next==BluetoothProfile.STATE_DISCONNECTED) finish("咖啡秤已断开 · "+status);
                else if (next==BluetoothProfile.STATE_CONNECTED && phase==Phase.CONNECT) {
                    Log.i(TAG,"gatt connected");
                    phase=Phase.MTU_SETTLE;
                    dispatchAfter(()->requestPhoneMtu(g),MTU_SETTLE_MS);
                }
            });
        }
        @Override public void onMtuChanged(BluetoothGatt g,int mtu,int status) {
            dispatch(()->{
                if (g!=gatt || phase!=Phase.MTU) return;
                Log.i(TAG,"mtu status="+status+" value="+mtu);
                discoverServices(g);
            });
        }
        @Override public void onServicesDiscovered(BluetoothGatt g,int status) { dispatch(()->verify(g,status)); }
        @Override public void onDescriptorWrite(BluetoothGatt g,BluetoothGattDescriptor d,int status) {
            dispatch(()->{
                if (g!=gatt || phase!=Phase.CCCD || !CCCD.equals(d.getUuid()) ||
                    !isWeightCharacteristic(d.getCharacteristic())) return;
                if (status!=BluetoothGatt.GATT_SUCCESS) { finish("通知订阅失败 · "+status); return; }
                Log.i(TAG,"ff11 cccd acknowledged");
                phase=Phase.FIRST_FRAME;
                main.removeCallbacks(setupTimeout);
                main.postDelayed(firstFrameTimeout,FIRST_FRAME_MS);
                publish("已订阅，等待读数");
            });
        }
        @Override public void onCharacteristicWrite(BluetoothGatt g,BluetoothGattCharacteristic c,int status) {
            dispatch(()->{
                if(g!=gatt || c!=timerCharacteristic || timerWrite==0) return;
                main.removeCallbacks(timerTimeout);
                int finished=timerWrite;
                timerWrite=0;
                Log.i(TAG,"scale command="+finished+" GATT status="+status);
                if(finished==TARE) {
                    // Avoid taking the old, pre-tare notification as the virtual-tare baseline.
                    tareAfter=SystemClock.elapsedRealtime()+250;
                    if(status!=BluetoothGatt.GATT_SUCCESS) tareWarning();
                } else if(finished==RESET_TIMER) {
                    if(timerOwned && (status!=BluetoothGatt.GATT_SUCCESS || !BrewSession.get(ScaleService.this).isRecording() ||
                        !stats.fresh(SystemClock.elapsedRealtime()) || !writeScaleCommand(START_TIMER))) { timerOwned=false; timerWarning(); }
                } else if(finished==START_TIMER) {
                    boolean stop=stopAfterStart;
                    stopAfterStart=false;
                    if(status!=BluetoothGatt.GATT_SUCCESS) { timerOwned=false; timerWarning(); }
                    else if(stop && !BrewSession.get(ScaleService.this).isRecording()) writeScaleCommand(STOP_TIMER);
                }
            });
        }
        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c) {
            if (Build.VERSION.SDK_INT>=33) return;
            byte[] value=c.getValue();
            enqueueReading(g,c,value);
        }
        @Override public void onCharacteristicChanged(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value) {
            enqueueReading(g,c,value);
        }
    };
    @SuppressWarnings("deprecation")
    private void verify(BluetoothGatt g,int status) {
        if (g!=gatt || phase!=Phase.SERVICES) return;
        BluetoothGattService s=status==BluetoothGatt.GATT_SUCCESS?g.getService(SERVICE):null;
        BluetoothGattCharacteristic c=s==null?null:s.getCharacteristic(WEIGHT);
        BluetoothGattDescriptor d=c==null?null:c.getDescriptor(CCCD);
        if (d==null || (c.getProperties()&BluetoothGattCharacteristic.PROPERTY_NOTIFY)==0) { finish("不是支持的 BOOKOO 秤"); return; }
        if (!g.setCharacteristicNotification(c,true)) { finish("无法启用重量通知"); return; }
        timerCharacteristic=s.getCharacteristic(TIMER);
        // Discovery only subscribes; FF12 stays untouched until an explicit Start or Tare.
        boolean ok;
        phase=Phase.CCCD;
        if (Build.VERSION.SDK_INT>=33) ok=g.writeDescriptor(d,BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)==BluetoothStatusCodes.SUCCESS;
        else { d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE); ok=g.writeDescriptor(d); }
        if (!ok) finish("无法订阅重量通知");
    }
    @SuppressWarnings("deprecation")
    private boolean writeScaleCommand(int command) {
        if(finishing || gatt==null || phase!=Phase.LIVE || timerCharacteristic==null || timerWrite!=0 ||
                (command!=TARE && command!=START_TIMER && command!=STOP_TIMER && command!=RESET_TIMER) ||
                candidatePeer==null || !candidatePeer.equals(verifiedPeer)) return false;
        int props=timerCharacteristic.getProperties();
        int type=(props&BluetoothGattCharacteristic.PROPERTY_WRITE)!=0?BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT:
            (props&BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)!=0?BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE:0;
        if(type==0) return false;
        byte[] frame={3,10,(byte)command,0,0,(byte)(3^10^command)};
        try {
            boolean started;
            if(Build.VERSION.SDK_INT>=33) started=gatt.writeCharacteristic(timerCharacteristic,frame,type)==BluetoothStatusCodes.SUCCESS;
            else {
                timerCharacteristic.setWriteType(type);
                started=timerCharacteristic.setValue(frame) && gatt.writeCharacteristic(timerCharacteristic);
            }
            if(started) {
                timerWrite=command;
                // A lost callback must not permit a new operation to consume a stale completion.
                main.postDelayed(timerTimeout,4000);
            }
            return started;
        } catch(RuntimeException failure) { return false; }
    }
    private static boolean isWeightCharacteristic(BluetoothGattCharacteristic c) {
        return c!=null && WEIGHT.equals(c.getUuid()) && c.getService()!=null && SERVICE.equals(c.getService().getUuid());
    }
    private void enqueueReading(BluetoothGatt g,BluetoothGattCharacteristic c,byte[] value) {
        if (!isWeightCharacteristic(c) || value==null) return;
        byte[] copy=value.clone();
        long at=SystemClock.elapsedRealtime();
        boolean dark=power!=null && !power.isInteractive();
        dispatch(()->{
            if (g!=gatt) return;
            if (!awaitingOrReceivingFrames()) { earlyNotifications++; return; }
            notifications++;
            Telemetry.Reading sample=Telemetry.decode(copy);
            if (sample==null) {
                if (copy.length>=2 && copy[0]==3 && copy[1]==11) stats.bad++;
                return;
            }
            if (stats.count==0) {
                phase=Phase.LIVE;
                Log.i(TAG,"first valid weight notification");
                verifiedPeer=candidatePeer;
                if (!candidatePeer.equals(preferredPeer)) getSharedPreferences(PEER_PREFS,MODE_PRIVATE)
                    .edit().putString(LAST_PEER,candidatePeer).apply();
                retry.linked();
                main.removeCallbacks(firstFrameTimeout);
            }
            if (stats.count>0 && stats.wasDark!=dark) Log.i(TAG,"interactive="+!dark+" "+stats.report(at));
            stats.accept(at,dark);
            reading=sample;
            if(tareAfter>=0 && at>=tareAfter) tareAfter=-1;
            try { BrewSession.get(this).sample(at,sample.grams,sample.flow); }
            catch (Exception saveFailure) { MainActivity.sampleWriteFailed=true; }
            if (lastPoint>=0 && at-lastPoint>Telemetry.STALE_MS) appendPoint(Float.NaN);
            if (lastPoint<0 || at-lastPoint>=250) {
                appendPoint((float)sample.flow);
                lastPoint=at;
            }
            publish("实时称重");
        });
    }
    private void appendPoint(float value) {
        history[historyCursor]=value;
        historyCursor=(historyCursor+1)%history.length;
        historySize=Math.min(historySize+1,history.length);
    }
    private void publish(String s) {
        state=s;
        float[] chart=new float[historySize];
        for (int i=0;i<historySize;i++) chart[i]=history[(historyCursor-historySize+i+history.length)%history.length];
        snapshot=new Snapshot(s,reading,stats,chart);
    }
    private void finish(String summary) {
        if (finishing) return;
        finishing=true;
        if (stats.count>0) retry.disconnectedAt(SystemClock.elapsedRealtime());
        active=false;
        if (current==this) current=null;
        main.removeCallbacksAndMessages(null);
        stopScan();
        if (gatt!=null) {
            try { gatt.disconnect(); } catch (RuntimeException ignored) {}
            try { gatt.close(); } catch (RuntimeException ignored) {}
            gatt=null;
        }
        reading=null;
        publish(summary);
        Log.i(TAG,"end="+summary+" phase="+phase+" scanResults="+advertisements+
            " matched="+matchingAdvertisements+" nonConnectable="+nonConnectable+" candidates="+candidates.size()+
            " ff11BeforeCccd="+earlyNotifications+" ff11AfterCccd="+notifications+" "+stats.report(SystemClock.elapsedRealtime()));
        stopForeground(true);
        stopSelf();
    }
    @Override public void onDestroy() { if (!finishing && current==this) finish("未连接"); super.onDestroy(); }
}
