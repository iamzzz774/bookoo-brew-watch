package coffee.bookoo.brew.watch;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Independent manual MT80 session. All public instance methods and callbacks run on the main thread. */
@SuppressLint("MissingPermission")
public final class Mt80Radio implements AutoCloseable {
    public enum Status {
        IDLE("MT80 未连接"), PERMISSION_REQUIRED("MT80 需要蓝牙权限"), BLUETOOTH_OFF("蓝牙未开启"),
        SCANNING("正在查找 MT80…"), CONNECTING("MT80 连接中…"), READY("MT80 已连接"), GRINDING("MT80 正在磨豆"),
        NOT_FOUND("未发现 MT80"), MULTIPLE("发现多台 MT80，请仅开启目标磨豆机后重试"),
        UNSUPPORTED("MT80 固件未提供所需蓝牙协议"), FIRMWARE_OLD("MT80 固件需 v1.2.19.0820 或以上"),
        CONNECT_FAILED("MT80 连接未完成，请重试"), DISCONNECTED("MT80 已断开"), STALE("MT80 数据已中断");

        public final String label;
        Status(String label) { this.label = label; }
    }

    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String PREFS = "mt80-watch-v1", JOURNAL_KEY = "observations-and-bindings";
    private static final String LINK_PREFS = "mt80-link", LAST_PEER = "verified-peer";
    private static Mt80Selection sharedJournal;
    private final Context context;
    private final Handler main;
    private final Mt80Selection journal;
    private final Mt80Link link;
    private final Runnable onChanged;

    public Mt80Radio(Context context, Supplier<String> currentBeanId, Runnable onChanged) {
        requireMain();
        Context app = Objects.requireNonNull(context, "context").getApplicationContext();
        this.context = app == null ? context : app;
        this.onChanged = onChanged == null ? () -> {} : onChanged;
        main = new Handler(Looper.getMainLooper());
        journal = journal(this.context);
        link = new Mt80Link(new AndroidPort(), currentBeanId == null ? () -> null : currentBeanId, this.onChanged, journal);
    }

    /** Request in the owning activity, then start only in response to that explicit connection action. */
    public static String[] requiredPermissions() {
        return Build.VERSION.SDK_INT >= 31 ? new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    public static boolean hasPermissions(Context context) {
        for (String permission : requiredPermissions()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    public void start() {
        requireMain();
        if (link.active()) return;
        if (!hasPermissions(context)) { link.stop(Status.PERMISSION_REQUIRED); return; }
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            if (adapter == null || !adapter.isEnabled()) { link.stop(Status.BLUETOOTH_OFF); return; }
            link.start();
        } catch (SecurityException e) { link.stop(Status.PERMISSION_REQUIRED); }
    }

    /** No retry, scan, or connection is ever triggered by a getter or a cup save. */
    public Status status() { requireMain(); return link.status(); }
    public boolean isActive() { requireMain(); return link.active(); }
    public Mt80Protocol.Sample sample() { requireMain(); return link.sample(); }
    public boolean journalFailed() { requireMain(); return link.journalFailed(); }

    /** Immutable for the same scope/note/brew/bean, including retries and process recreation. */
    public JSONObject recordForCup(String scope, String noteId, long brewAtMs, String beanId) {
        return recordForCup(scope, noteId, brewAtMs, beanId, null);
    }

    public JSONObject recordForCup(String scope, String noteId, long brewAtMs, String beanId,
                                   Mt80Protocol.Sample fallback) {
        requireMain();
        try {
            return journal.reserve(scope, noteId, brewAtMs, beanId, null, link.sample(), fallback,
                    System.currentTimeMillis());
        } catch (Mt80Selection.JournalException e) {
            if (link.noteJournalError()) onChanged.run();
            return null; // The cup may still be saved, but no unjournaled MT80 record is offered.
        }
    }


    /** Stops only the watch's MT80 scan and GATT; can be followed by another explicit start. */
    @Override public void close() { requireMain(); link.stop(Status.IDLE); }

    private static void requireMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("MT80 radio requires main thread");
    }

    private static synchronized Mt80Selection journal(Context context) {
        if (sharedJournal == null) {
            SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            sharedJournal = new Mt80Selection(new Mt80Selection.Persistence() {
                @Override public String read() { return prefs.getString(JOURNAL_KEY, null); }
                @Override public boolean write(String raw) { return prefs.edit().putString(JOURNAL_KEY, raw).commit(); }
            });
        }
        return sharedJournal;
    }

    /** The only two remote writes are TX's CCCD enable and RX's serialized appHello fragments. */
    private final class AndroidPort implements Mt80Link.Port {
        private BluetoothLeScanner scanner;
        private ScanCallback scan;
        private BluetoothGatt gatt;
        private BluetoothGattCharacteristic rx, tx;
        private final Map<String, BluetoothDevice> candidates = new HashMap<>();
        private int writeType;

        @Override public String lastVerifiedPeer() {
            return context.getSharedPreferences(LINK_PREFS,Context.MODE_PRIVATE).getString(LAST_PEER,null);
        }

        @Override public void rememberVerifiedPeer(String address) {
            context.getSharedPreferences(LINK_PREFS,Context.MODE_PRIVATE).edit().putString(LAST_PEER,address).apply();
        }

        @Override public void scanTiming(long ms, boolean expedited) {
            android.util.Log.i("BookooWatchMT80","scan completed ms="+ms+" verifiedPeer="+expedited);
        }

        private BluetoothAdapter adapter() {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            return manager == null ? null : manager.getAdapter();
        }

        @Override public boolean scan(long token) {
            try {
                candidates.clear();
                BluetoothAdapter adapter = adapter();
                scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
                if (scanner == null) return false;
                scan = new ScanCallback() {
                    @Override public void onScanResult(int type, ScanResult result) { observe(result); }
                    @Override public void onBatchScanResults(List<ScanResult> results) {
                        for (ScanResult result : results) observe(result);
                    }
                    @Override public void onScanFailed(int reason) { main.post(() -> link.scanFailed(token)); }
                    private void observe(ScanResult result) {
                        try {
                            if (result == null || !result.isConnectable() || result.getDevice() == null) return;
                            ScanRecord record = result.getScanRecord();
                            String advertised = record == null ? null : record.getDeviceName();
                            String name = advertised == null || advertised.isEmpty() ? result.getDevice().getName() : advertised;
                            if (!Mt80Protocol.matchesName(name)) return;
                            BluetoothDevice device = result.getDevice();
                            String address = device.getAddress();
                            main.post(() -> {
                                if (scan != this || candidates.size() >= 2) return;
                                candidates.put(address, device);
                                link.found(token, address, name);
                            });
                        } catch (SecurityException e) { main.post(() -> link.scanFailed(token)); }
                    }
                };
                // Match the phone: discover by advertised name without assuming a service UUID is advertised.
                scanner.startScan(Collections.emptyList(), new ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scan);
                return true;
            } catch (IllegalStateException | SecurityException e) { return false; }
        }

        @Override public void stopScan() {
            BluetoothLeScanner owned = scanner;
            ScanCallback callback = scan;
            scanner = null;
            scan = null;
            if (owned != null && callback != null) {
                try { owned.stopScan(callback); }
                catch (IllegalStateException | SecurityException ignored) { /* Adapter/permission already gone. */ }
            }
        }

        @Override public boolean connect(long token, String address) {
            try {
                BluetoothDevice device = candidates.get(address);
                candidates.clear();
                if (device == null) return false;
                gatt = device.connectGatt(context, false, callback(token), BluetoothDevice.TRANSPORT_LE);
                return gatt != null;
            } catch (IllegalArgumentException | IllegalStateException | SecurityException e) { return false; }
        }

        @Override public boolean discover() {
            try { return gatt != null && gatt.discoverServices(); }
            catch (SecurityException e) { return false; }
        }

        @Override public Status subscribe() {
            try {
                if (gatt == null) return Status.CONNECT_FAILED;
                BluetoothGattService service = gatt.getService(Mt80Protocol.SERVICE);
                if (service == null) return Status.UNSUPPORTED;
                rx = service.getCharacteristic(Mt80Protocol.RX);
                tx = service.getCharacteristic(Mt80Protocol.TX);
                if (rx == null || tx == null) return Status.UNSUPPORTED;
                int rxProperties = rx.getProperties(), txProperties = tx.getProperties();
                if ((rxProperties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
                else if ((rxProperties & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
                else return Status.UNSUPPORTED;
                byte[] enable;
                if ((txProperties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
                else if ((txProperties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) enable = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
                else return Status.UNSUPPORTED;
                BluetoothGattDescriptor descriptor = tx.getDescriptor(CCCD);
                if (descriptor == null) return Status.UNSUPPORTED;
                if (!gatt.setCharacteristicNotification(tx, true)) return Status.CONNECT_FAILED;
                return writeCccd(gatt, descriptor, enable) ? null : Status.CONNECT_FAILED;
            } catch (SecurityException e) { return Status.PERMISSION_REQUIRED; }
        }

        @SuppressWarnings("deprecation")
        private boolean writeCccd(BluetoothGatt owner, BluetoothGattDescriptor descriptor, byte[] enable) {
            if (Build.VERSION.SDK_INT >= 33) return owner.writeDescriptor(descriptor, enable) == BluetoothStatusCodes.SUCCESS;
            return descriptor.setValue(enable) && owner.writeDescriptor(descriptor);
        }

        @SuppressWarnings("deprecation")
        @Override public boolean helloFragment(byte[] bytes) {
            try {
                if (gatt == null || rx == null) return false;
                if (Build.VERSION.SDK_INT >= 33) return gatt.writeCharacteristic(rx, bytes, writeType) == BluetoothStatusCodes.SUCCESS;
                rx.setWriteType(writeType);
                return rx.setValue(bytes) && gatt.writeCharacteristic(rx);
            } catch (SecurityException e) { return false; }
        }

        @Override public void release() {
            stopScan();
            candidates.clear();
            BluetoothGatt owned = gatt;
            gatt = null;
            rx = null;
            tx = null;
            if (owned != null) {
                try { owned.disconnect(); } catch (SecurityException ignored) {}
                try { owned.close(); } catch (SecurityException ignored) {}
            }
        }

        @Override public void schedule(Runnable task, long delayMs) { main.postDelayed(task, delayMs); }
        @Override public void cancel(Runnable task) { main.removeCallbacks(task); }
        @Override public long elapsed() { return SystemClock.elapsedRealtime(); }
        @Override public void diagnostic(String stage, Status result, int count) {
            android.util.Log.i("BookooWatchMT80","phase="+stage+" result="+result+" candidates="+count);
        }

        private BluetoothGattCallback callback(long token) {
            return new BluetoothGattCallback() {
                @Override public void onConnectionStateChange(BluetoothGatt cb, int code, int newState) {
                    if (code == BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED
                            && newState != BluetoothProfile.STATE_DISCONNECTED) return;
                    main.post(() -> { if (gatt == cb) link.connection(token, code == BluetoothGatt.GATT_SUCCESS,
                            newState == BluetoothProfile.STATE_CONNECTED); });
                }
                @Override public void onServicesDiscovered(BluetoothGatt cb, int status) {
                    main.post(() -> { if (gatt == cb) link.services(token, status == BluetoothGatt.GATT_SUCCESS); });
                }
                @Override public void onDescriptorWrite(BluetoothGatt cb, BluetoothGattDescriptor d, int status) {
                    main.post(() -> { if (gatt == cb && CCCD.equals(d.getUuid()) && d.getCharacteristic() == tx)
                        link.subscribed(token, status == BluetoothGatt.GATT_SUCCESS); });
                }
                @Override public void onCharacteristicWrite(BluetoothGatt cb, BluetoothGattCharacteristic c, int status) {
                    main.post(() -> { if (gatt == cb && c == rx) link.written(token, status == BluetoothGatt.GATT_SUCCESS); });
                }
                @Override public void onCharacteristicChanged(BluetoothGatt cb, BluetoothGattCharacteristic c, byte[] value) {
                    capture(cb, c, value);
                }
                @SuppressWarnings("deprecation")
                @Override public void onCharacteristicChanged(BluetoothGatt cb, BluetoothGattCharacteristic c) {
                    if (Build.VERSION.SDK_INT < 33) capture(cb, c, c.getValue());
                }
                private void capture(BluetoothGatt cb, BluetoothGattCharacteristic c, byte[] value) {
                    if (!Mt80Protocol.TX.equals(c.getUuid())) return;
                    long wallMs = System.currentTimeMillis(), elapsedMs = SystemClock.elapsedRealtime();
                    byte[] copy = value == null || value.length > 512 ? null : value.clone();
                    main.post(() -> { if (gatt == cb && c == tx) link.notification(token, copy, wallMs, elapsedMs); });
                }
            };
        }
    }
}
