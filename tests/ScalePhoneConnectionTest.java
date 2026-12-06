package coffee.bookoo.brew.watch;

import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Intent;
import android.os.Looper;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

/** Host-only BLE fixtures: exercise ScaleService and Android callbacks without a radio. */
@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE, sdk=35, shadows=ScalePhoneConnectionTest.GattFixture.class)
public class ScalePhoneConnectionTest {
    @Implements(BluetoothGatt.class)
    public static class GattFixture extends ShadowBluetoothGatt {
        int mtu, discoveries, descriptorWrites;
        boolean startMtu=true;
        byte[] descriptorValue;
        boolean expectTimer;
        int timerType;
        final java.util.List<byte[]> timerWrites=new java.util.ArrayList<>();
        @Implementation @Override protected boolean requestMtu(int requested) { mtu=requested; return startMtu; }
        @Implementation @Override protected boolean discoverServices() { discoveries++; return super.discoverServices(); }
        @Implementation protected int writeDescriptor(BluetoothGattDescriptor descriptor, byte[] value) {
            descriptorWrites++;
            descriptorValue=value.clone();
            return BluetoothStatusCodes.SUCCESS;
        }
        @Implementation @Override protected int writeCharacteristic(BluetoothGattCharacteristic c, byte[] v, int type) {
            if(!expectTimer || !uuid("ff12").equals(c.getUuid())) throw new AssertionError("Unexpected characteristic write");
            timerType=type;
            timerWrites.add(v.clone());
            return BluetoothStatusCodes.SUCCESS;
        }
        @Implementation @Override protected boolean writeCharacteristic(BluetoothGattCharacteristic c) {
            throw new AssertionError("Connection must never write a characteristic");
        }
    }

    private ServiceController<ScaleService> controller;
    private BluetoothGatt liveGatt;
    private BluetoothGattCharacteristic timer;
    private BluetoothAdapter adapter;
    private ShadowBluetoothLeScanner scanner;
    private final ShadowLooper main=shadowOf(Looper.getMainLooper());
    private static UUID uuid(String id) { return UUID.fromString("0000"+id+"-0000-1000-8000-00805f9b34fb"); }
    private void waitMs(long ms) { main.idleFor(ms,TimeUnit.MILLISECONDS); }

    @Before public void prepare() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT");
        adapter=RuntimeEnvironment.getApplication().getSystemService(BluetoothManager.class).getAdapter();
        shadowOf(adapter).setEnabled(true);
        shadowOf(adapter).setIsMultipleAdvertisementSupported(true);
        scanner=shadowOf(adapter.getBluetoothLeScanner());
        ScaleService.retry.retryNow();
        ScaleService.setDiscoveryVisible(true);
    }
    @After public void close() {
        if (controller!=null) controller.destroy();
        ScaleService.setDiscoveryVisible(false);
    }
    private void start() { controller=Robolectric.buildService(ScaleService.class,new Intent().putExtra(ScaleService.MANUAL,false)).create().startCommand(0,1); }
    private BluetoothDevice peer(int suffix) { return adapter.getRemoteDevice(String.format("02:00:00:00:00:%02X",suffix)); }
    private void advertise(BluetoothDevice peer,String name,boolean connectable) {
        byte[] chars=name.getBytes(StandardCharsets.US_ASCII);
        byte[] ad=new byte[chars.length+3];
        ad[0]=(byte)(chars.length+1); ad[1]=9;
        System.arraycopy(chars,0,ad,2,chars.length);
        // The fixture contains a name only (no advertised service UUID).
        ScanResult r=new ScanResult(peer,connectable?1:0,1,0,0,0,-65,0,ScanRecord.parseFromBytes(ad),0);
        scanner.getActiveScans().get(0).scanCallback().onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES,r);
        main.idle();
    }
    private BluetoothGatt scanForPeer() {
        start();
        BluetoothDevice target=peer(1), grinder=peer(3);
        int existing=shadowOf(target).getBluetoothGatts().size();
        advertise(target,"BOOKOO_SC U 1234",true);
        if (!scanner.getActiveScans().isEmpty()) {
            advertise(target,"BOOKOO_SC U 1234",true);
            advertise(grinder,"BOOKOO MT80 test",true);
            waitMs(10_000);
        }
        assertEquals(existing+1,shadowOf(target).getBluetoothGatts().size());
        assertTrue(shadowOf(grinder).getBluetoothGatts().isEmpty());
        return shadowOf(target).getBluetoothGatts().get(existing);
    }
    private static BluetoothGattCharacteristic service(GattFixture fake) {
        BluetoothGattService scale=new BluetoothGattService(uuid("0ffe"),BluetoothGattService.SERVICE_TYPE_PRIMARY);
        BluetoothGattCharacteristic weight=new BluetoothGattCharacteristic(uuid("ff11"),BluetoothGattCharacteristic.PROPERTY_NOTIFY,0);
        weight.addDescriptor(new BluetoothGattDescriptor(uuid("2902"),BluetoothGattDescriptor.PERMISSION_WRITE));
        scale.addCharacteristic(weight);
        fake.allowCharacteristicNotification(weight);
        fake.addDiscoverableService(scale);
        return weight;
    }
    private static void connected(BluetoothGatt g,GattFixture fake) {
        fake.getGattCallback().onConnectionStateChange(g,BluetoothGatt.GATT_SUCCESS,BluetoothProfile.STATE_CONNECTED);
    }
    private static byte[] validFrame() {
        byte[] frame=new byte[20];
        frame[0]=3; frame[1]=11; frame[5]=1; frame[9]=100; frame[13]=75;
        for (int i=0;i<19;i++) frame[19]^=frame[i];
        return frame;
    }
    private static boolean logged(String text) {
        return ShadowLog.getLogsForTag(ScaleService.TAG).stream().anyMatch(log->log.msg.contains(text));
    }

    private Runnable runningScale() {
        BluetoothGatt g=scanForPeer();
        GattFixture fake=Shadow.extract(g);
        BluetoothGattCharacteristic weight=service(fake);
        liveGatt=g;
        timer=new BluetoothGattCharacteristic(uuid("ff12"),BluetoothGattCharacteristic.PROPERTY_WRITE |
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,0);
        weight.getService().addCharacteristic(timer);
        connected(g,fake);
        waitMs(350);
        fake.getGattCallback().onMtuChanged(g,185,BluetoothGatt.GATT_SUCCESS);
        main.idle();
        fake.getGattCallback().onDescriptorWrite(g,weight.getDescriptor(uuid("2902")),BluetoothGatt.GATT_SUCCESS);
        main.idle();
        Runnable frame=()->{
            fake.getGattCallback().onCharacteristicChanged(g,weight,validFrame());
            main.idle();
        };
        frame.run();
        assertEquals(1,ScaleService.snapshot.count);
        return frame;
    }
    @Test public void timerWritesOnlyForExplicitBrewAndSerializesResetStartStop() {
        runningScale();
        GattFixture fake=Shadow.extract(liveGatt);
        ScaleService svc=controller.get();
        assertFalse(ScaleService.startCupTimer(svc));
        ScaleService.stopCupTimer(svc);
        assertTrue(fake.timerWrites.isEmpty());
        fake.expectTimer=true;
        BrewSession brew=BrewSession.get(svc);
        brew.begin(new String(new char[64]).replace('\0','a'),null,15,92,"V60",0,1_790_000_000_000L,android.os.SystemClock.elapsedRealtime());
        try {
            assertTrue(ScaleService.startCupTimer(svc));
            assertFalse(ScaleService.startCupTimer(svc));
            ScaleService.stopCupTimer(svc);
            assertEquals(1,fake.timerWrites.size());
            assertEquals(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,fake.timerType);
            assertArrayEquals(new byte[]{3,10,6,0,0,15},fake.timerWrites.get(0));
            fake.getGattCallback().onCharacteristicWrite(liveGatt,timer,BluetoothGatt.GATT_SUCCESS);
            main.idle();
            assertEquals(2,fake.timerWrites.size());
            assertArrayEquals(new byte[]{3,10,4,0,0,13},fake.timerWrites.get(1));
            brew.discardActive();
            ScaleService.stopCupTimer(svc);
            assertEquals(2,fake.timerWrites.size());
            fake.getGattCallback().onCharacteristicWrite(liveGatt,timer,BluetoothGatt.GATT_SUCCESS);
            main.idle();
            assertEquals(3,fake.timerWrites.size());
            assertArrayEquals(new byte[]{3,10,5,0,0,12},fake.timerWrites.get(2));
            fake.getGattCallback().onCharacteristicWrite(liveGatt,timer,BluetoothGatt.GATT_SUCCESS);
            main.idle();
            ScaleService.stopCupTimer(svc);
            assertEquals(3,fake.timerWrites.size());
        } finally { brew.discardActive(); }
    }
    @Test public void timerOnlyReleasesTheScaleWithoutSendingCommands() {
        Runnable lateFrame=runningScale();
        GattFixture fake=Shadow.extract(liveGatt);
        ScaleService svc=controller.get();
        BrewSession brew=BrewSession.get(svc);
        long begin=android.os.SystemClock.elapsedRealtime();
        brew.begin(BrewStore.LOCAL_TIMER_SCOPE,null,15,92,"V60","手摇磨豆机",123,0,1_790_000_000_000L,begin,false,true);
        try {
            assertFalse(ScaleService.startCupTimer(svc));
            assertFalse(ScaleService.canTare(svc));
            ScaleService.disconnectForTimerOnly();
            lateFrame.run();
            assertFalse(ScaleService.active);
            assertEquals(0,brew.sampleCount());
            assertTrue(brew.finish(begin+1200).optBoolean("timerOnly"));
            ScaleService.stopCupTimer(svc);
            assertTrue(fake.timerWrites.isEmpty());
        } finally { brew.discardActive(); }
    }
    @Test public void tareOnlyOnFreshIdleLinkAndWaitsForPostTareTelemetry() {
        Runnable frame=runningScale();
        GattFixture fake=Shadow.extract(liveGatt);
        ScaleService svc=controller.get();
        assertTrue(fake.timerWrites.isEmpty());
        assertTrue(ScaleService.canTare(svc));
        fake.expectTimer=true;
        assertTrue(ScaleService.tare(svc));
        assertTrue(ScaleService.tarePending());
        assertFalse(ScaleService.tare(svc));
        assertEquals(1,fake.timerWrites.size());
        assertArrayEquals(new byte[]{3,10,1,0,0,8},fake.timerWrites.get(0));
        fake.getGattCallback().onCharacteristicWrite(liveGatt,timer,BluetoothGatt.GATT_SUCCESS);
        main.idle();
        waitMs(249); frame.run();
        assertTrue(ScaleService.tarePending());
        waitMs(1); frame.run();
        assertFalse(ScaleService.tarePending());
        BrewSession brew=BrewSession.get(svc);
        brew.begin(new String(new char[64]).replace('\0','a'),null,15,92,"V60",0,1_790_000_000_000L,android.os.SystemClock.elapsedRealtime());
        try { assertFalse(ScaleService.tare(svc)); }
        finally { brew.discardActive(); }
        waitMs(Telemetry.STALE_MS+1);
        assertFalse(ScaleService.tare(svc));
        assertEquals(1,fake.timerWrites.size());
    }
    @Test public void unacknowledgedTareClosesLinkAndDoesNotRetryOrStartTimer() {
        runningScale();
        GattFixture fake=Shadow.extract(liveGatt);
        fake.expectTimer=true;
        ScaleService svc=controller.get();
        assertTrue(ScaleService.tare(svc));
        waitMs(4001);
        assertFalse(ScaleService.active);
        assertFalse(ScaleService.tarePending());
        assertNull(ScaleService.snapshot.reading);
        assertFalse(ScaleService.tare(svc));
        assertEquals(1,fake.timerWrites.size());
    }
    private void interactive(boolean value) {
        shadowOf(controller.get().getSystemService(android.os.PowerManager.class)).setIsInteractive(value);
    }

    @Test public void preservesSameLiveLinkThroughScreenOffThenResumesWithoutDiscovery() {
        Runnable frame=runningScale();
        interactive(false);
        ScaleService.pauseUi(controller.get(),true);
        waitMs(1500); frame.run();
        assertTrue(ScaleService.active);
        assertTrue(logged("idle live link retained during wrist sleep"));
        interactive(true);
        ScaleService.resumeUi();
        waitMs(1200); frame.run();
        assertEquals(3,ScaleService.snapshot.count);
        assertEquals(1,ScaleService.snapshot.dark);
        assertTrue(scanner.getActiveScans().isEmpty());
        assertTrue(logged("UI resumed on existing scale link"));
        ScaleService.pauseUi(controller.get(),true);
        assertFalse(ScaleService.active); // interactive exit has no grace
    }

    @Test public void longScreenOffKeepsLinkEvenIfNotificationsPause() {
        Runnable frame=runningScale();
        interactive(false);
        ScaleService.pauseUi(controller.get(),true);
        waitMs(60_000);
        assertTrue(ScaleService.active);
        assertEquals(1,ScaleService.snapshot.count);
        assertTrue(scanner.getActiveScans().isEmpty());
        interactive(true);
        ScaleService.resumeUi();
        waitMs(5000); // give the existing subscription a chance to send again
        assertTrue(ScaleService.active);
        frame.run();
        assertEquals(2,ScaleService.snapshot.count);
        assertTrue(scanner.getActiveScans().isEmpty());
    }

    @Test public void explicitExitAndDisconnectReleaseWhileScreenOffAndScanDoesNotLinger() {
        runningScale();
        interactive(false);
        ScaleService.pauseUi(controller.get(),false);
        assertFalse(ScaleService.active);
        controller.destroy();
        ScaleService.resumeUi(); ScaleService.retry.retryNow();
        runningScale(); interactive(false);
        ScaleService.pauseUi(controller.get(),true);
        ScaleService.disconnectByUser(controller.get());
        assertFalse(ScaleService.active);
        assertTrue(ScaleService.retry.paused());
        controller.destroy();
        ScaleService.resumeUi(); ScaleService.retry.retryNow();
        start(); interactive(false);
        ScaleService.pauseUi(controller.get(),true);
        assertFalse(ScaleService.active);
        assertTrue(scanner.getActiveScans().isEmpty());
    }

    @Test public void scansFullPhoneWindowAndKeepsAmbiguityGuard() {
        start();
        ScanSettings settings=scanner.getActiveScans().get(0).scanSettings();
        assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY,settings.getScanMode());
        assertEquals(ScanSettings.PHY_LE_ALL_SUPPORTED,settings.getPhy());
        assertEquals(!adapter.isLeExtendedAdvertisingSupported(),settings.getLegacy());
        BluetoothDevice first=peer(1), second=peer(2);
        advertise(first,"BOOKOO_SC 1234",true);
        waitMs(9_999);
        assertTrue(shadowOf(first).getBluetoothGatts().isEmpty());
        advertise(second,"BOOKOO N",true);
        waitMs(1);
        assertFalse(ScaleService.active);
        assertEquals("发现多台秤，本次未连接",ScaleService.snapshot.state);
        assertTrue(shadowOf(first).getBluetoothGatts().isEmpty());
        assertTrue(shadowOf(second).getBluetoothGatts().isEmpty());
        assertTrue(scanner.getActiveScans().isEmpty());
    }

    @Test public void noConnectableAdvertisementDoesNotCreateGatt() {
        start();
        BluetoothDevice target=peer(1);
        advertise(target,"BOOKOO_SC_U_1234",false);
        advertise(peer(2),"ordinary device",true);
        waitMs(10_000);
        assertTrue(shadowOf(target).getBluetoothGatts().isEmpty());
        assertFalse(ScaleService.active);
        assertTrue(logged("phase=SCAN scanResults=2 matched=1 nonConnectable=1 candidates=0"));
    }

    @Test public void verifiedPeerAcceleratesOnlyWithFreshConnectableAdvertisement() {
        runningScale();
        BluetoothDevice known=peer(1), other=peer(2);
        assertEquals(known.getAddress(),controller.get().getSharedPreferences(ScaleService.PEER_PREFS,0)
            .getString(ScaleService.LAST_PEER,null));
        ScaleService.pauseUi(controller.get(),false);
        controller.destroy();
        ScaleService.resumeUi(); ScaleService.retry.retryNow();
        int connected=shadowOf(known).getBluetoothGatts().size();
        start();
        waitMs(900);
        advertise(known,"BOOKOO_SC U 1234",false);
        assertEquals(connected,shadowOf(known).getBluetoothGatts().size());
        advertise(known,"BOOKOO_SC U 1234",true);
        assertEquals(connected+1,shadowOf(known).getBluetoothGatts().size());
        assertTrue(scanner.getActiveScans().isEmpty());
        assertTrue(logged("scale scan completed ms=900 verifiedPeer=true"));
        assertNull(ScaleService.snapshot.reading);
        ScaleService.pauseUi(controller.get(),false);
        controller.destroy();
        ScaleService.resumeUi(); ScaleService.retry.retryNow();
        start();
        advertise(other,"BOOKOO_SC OTHER",true);
        advertise(known,"BOOKOO_SC U 1234",true);
        waitMs(10_000);
        assertEquals("发现多台秤，本次未连接",ScaleService.snapshot.state);
        assertEquals(connected+1,shadowOf(known).getBluetoothGatts().size());
        assertTrue(shadowOf(other).getBluetoothGatts().isEmpty());
    }

    @Test public void serializesMtuAndCccdAndRequiresValidPostSubscriptionFrame() {
        BluetoothGatt g=scanForPeer();
        GattFixture fake=Shadow.extract(g);
        BluetoothGattCharacteristic weight=service(fake);
        BluetoothGattDescriptor cccd=weight.getDescriptor(uuid("2902"));
        connected(g,fake);
        fake.getGattCallback().onMtuChanged(g,100,BluetoothGatt.GATT_SUCCESS); // unsolicited before request
        waitMs(349);
        assertEquals(0,fake.mtu);
        assertEquals(0,fake.discoveries);
        waitMs(1);
        assertEquals(512,fake.mtu);
        assertEquals(0,fake.discoveries);
        fake.getGattCallback().onMtuChanged(g,185,BluetoothGatt.GATT_SUCCESS);
        main.idle();
        assertEquals(1,fake.discoveries);
        assertEquals(1,fake.descriptorWrites);
        assertArrayEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,fake.descriptorValue);
        fake.getGattCallback().onCharacteristicChanged(g,weight,validFrame());
        main.idle();
        assertNull(ScaleService.snapshot.reading);
        fake.getGattCallback().onDescriptorWrite(g,cccd,BluetoothGatt.GATT_SUCCESS);
        byte[] bad=Arrays.copyOf(validFrame(),14);
        fake.getGattCallback().onCharacteristicChanged(g,weight,bad);
        main.idle();
        assertNull(ScaleService.snapshot.reading);
        assertEquals("已订阅，等待读数",ScaleService.snapshot.state);
        waitMs(4_999);
        fake.getGattCallback().onCharacteristicChanged(g,weight,validFrame());
        main.idle();
        waitMs(1);
        assertTrue(ScaleService.active);
        assertEquals(1.0,ScaleService.snapshot.reading.grams,0.0);
        assertEquals(1,ScaleService.snapshot.count);
        assertEquals("实时称重",ScaleService.snapshot.state);
        assertFalse(fake.isClosed());
        ScaleService.pauseUi(controller.get(),false);
        assertTrue(fake.isClosed());
        assertTrue(logged("idle link released on UI exit or incomplete setup"));
        assertTrue(logged("ff11BeforeCccd=1 ff11AfterCccd=2"));
        assertTrue(logged("invalidWeightFrames=1"));
    }

    @Test public void rejectedMtuStillSubscribesAndFirstFrameTimeoutIsDistinct() {
        BluetoothGatt g=scanForPeer();
        GattFixture fake=Shadow.extract(g);
        fake.startMtu=false;
        BluetoothGattCharacteristic weight=service(fake);
        connected(g,fake);
        waitMs(350);
        assertEquals(1,fake.discoveries);
        fake.getGattCallback().onDescriptorWrite(g,weight.getDescriptor(uuid("2902")),BluetoothGatt.GATT_SUCCESS);
        main.idle();
        waitMs(5_000);
        assertFalse(ScaleService.active);
        assertTrue(fake.isClosed());
        assertEquals("未收到有效称重数据",ScaleService.snapshot.state);
        assertTrue(logged("phase=FIRST_FRAME"));
        assertTrue(logged("ff11BeforeCccd=0 ff11AfterCccd=0"));
    }

    @Test public void missingMtuCallbackTimesOutWithoutSendingAnotherGattOperation() {
        BluetoothGatt g=scanForPeer();
        GattFixture fake=Shadow.extract(g);
        service(fake);
        connected(g,fake);
        waitMs(15_000);
        assertEquals(512,fake.mtu);
        assertEquals(0,fake.discoveries);
        assertTrue(fake.isClosed());
        assertTrue(logged("phase=MTU"));
        fake.getGattCallback().onMtuChanged(g,185,BluetoothGatt.GATT_SUCCESS);
        main.idle();
        assertEquals(0,fake.discoveries);
        assertEquals(0,fake.descriptorWrites);
    }
}
