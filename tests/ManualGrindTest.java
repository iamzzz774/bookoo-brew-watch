package coffee.bookoo.brew.watch;

import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE)
public class ManualGrindTest {
    @Before public void setup() { MainActivity.suppressDiscoveryForFixture=true; }
    @After public void cleanup() { MainActivity.suppressDiscoveryForFixture=false; }

    @Test public void homeCentersRecipeWithoutPermanentTimerHint() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            View home=content(c.get());
            TextView recipe=home.findViewWithTag("recipe-summary");
            assertNotNull(recipe);
            assertNull(findPrefix(home,"长按左键"));
            assertTrue(recipe.getText().toString().contains("℃"));
            assertTrue(recipe.isClickable());
            for(int width:new int[]{360,400,466}) {
                int spec=View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY);
                home.measure(spec,spec); home.layout(0,0,width,width);
                assertEquals(Math.round(width*160/233f),recipe.getTop());
                assertEquals(Math.round(width*26/233f),recipe.getHeight());
                assertEquals(android.view.Gravity.CENTER_VERTICAL,recipe.getGravity() & android.view.Gravity.VERTICAL_GRAVITY_MASK);
                android.text.Layout line=recipe.getLayout();
                assertNotNull(line);
                assertEquals(1,line.getLineCount());
                assertEquals(0,line.getEllipsisCount(0));
                float inkCenter=recipe.getBaseline()+(line.getLineAscent(0)+line.getLineDescent(0))/2f;
                assertEquals(recipe.getHeight()/2f,inkCenter,1.5f);
            }
            assertTrue(home.findViewWithTag("arc-action").isLongClickable());
        }
    }

    private static void touchEnd(View v,int action,float y) {
        long now=android.os.SystemClock.uptimeMillis();
        android.view.MotionEvent e=android.view.MotionEvent.obtain(now,now,action,v.getWidth()/2f,v.getHeight()*y,0);
        try { assertTrue(v.dispatchTouchEvent(e)); } finally { e.recycle(); }
    }
    @Test public void longPressLeftWithoutScaleSavesTimerOnlyAndNeverFabricatesMeasurements() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            BrewSession session=BrewSession.get(a);
            Field dripper=MainActivity.class.getDeclaredField("dripper"); dripper.setAccessible(true);
            dripper.set(a,"Fixture V60");
            Field grinder=MainActivity.class.getDeclaredField("grinderChoice"); grinder.setAccessible(true);
            grinder.set(a,"Fixture grinder");
            View left=content(a).findViewWithTag("arc-action");
            assertNotNull(left);
            left.performClick();
            assertFalse(session.isRecording());
            assertTrue(left.performLongClick());
            assertTrue(session.isTimerOnly());
            assertNotNull(find(content(a),"仅计时",false));
            assertNull(find(content(a),"流速 · g/s",false));
            session.sample(android.os.SystemClock.elapsedRealtime()+1000,999,50);
            assertEquals(0,session.sampleCount());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(8));
            View end=find(content(a),"结束",false);
            assertTrue(end.getWidth()>0);
            org.robolectric.shadows.ShadowLooper clock=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
            android.app.Dialog before=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            for(int action:new int[]{1,2,3}) {
                touchEnd(end,0,.65f);
                clock.idleFor(java.time.Duration.ofMillis(499));
                touchEnd(end,action,action==2?0:.65f);
                clock.idleFor(java.time.Duration.ofMillis(50));
                assertSame(before,org.robolectric.shadows.ShadowDialog.getLatestDialog());
                assertTrue(session.isRecording());
            }
            touchEnd(end,0,.65f);
            clock.idleFor(java.time.Duration.ofMillis(499));
            assertSame(before,org.robolectric.shadows.ShadowDialog.getLatestDialog());
            clock.idleFor(java.time.Duration.ofMillis(1));
            assertNotSame(before,org.robolectric.shadows.ShadowDialog.getLatestDialog());
            touchEnd(end,1,.65f);
            android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            find(dialog.getWindow().getDecorView(),"保存",false).performClick();
            assertFalse(session.isRecording());
            assertFalse(session.store().hasDraft());
            assertEquals(0,session.store().pending().length());
            JSONObject cup=session.store().history().getJSONObject(0);
            assertTrue(cup.getBoolean("timerOnly"));
            assertFalse(cup.getBoolean("partial"));
            assertTrue(cup.getLong("elapsedMs")>=8000);
            assertEquals("Fixture V60",cup.getString("dripper"));
            assertEquals("Fixture grinder",cup.getString("grinderName"));
            JSONObject note=WatchNote.build(cup);
            assertEquals(10,note.getLong("totalTime")); // 8 s plus canceled gestures and the final hold
            assertFalse(note.has("image")); assertFalse(note.has("images"));
            assertFalse(note.getJSONObject("params").has("water"));
            assertFalse(note.getJSONObject("params").has("ratio"));
        }
    }

    @Test public void activeBrewDimsWithoutClearingKeepOnAndRestoresBrightness() throws Exception {
        org.robolectric.shadows.ShadowBuild.setModel("OWW261");
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            BrewSession session=BrewSession.get(a);
            Method dashboard=MainActivity.class.getDeclaredMethod("showDashboard"); dashboard.setAccessible(true);
            org.robolectric.shadows.ShadowLooper loop=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
            java.time.Duration delay=java.time.Duration.ofMillis(MainActivity.BREW_DIM_DELAY_MS);
            int keep=android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            float original=a.getWindow().getAttributes().screenBrightness;
            String originalTitle=a.getWindow().getAttributes().getTitle().toString();
            assertNotEquals(MainActivity.X3_BREW_WINDOW_TITLE,originalTitle);
            loop.idleFor(delay);
            assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
            try {
                session.begin(new String(new char[64]).replace('\0','a'),null,15,92,"V60",0,
                    System.currentTimeMillis(),android.os.SystemClock.elapsedRealtime());
                dashboard.invoke(a);
                loop.idleFor(delay.minusMillis(1000));
                assertEquals(MainActivity.X3_BREW_WINDOW_TITLE,a.getWindow().getAttributes().getTitle().toString());
                assertEquals(MainActivity.X3_BREW_WINDOW_TITLE,a.shortBrewPrompt(false,null,null)
                    .getWindow().getAttributes().getTitle().toString());
                assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
                loop.idleFor(java.time.Duration.ofMillis(1000));
                assertEquals(MainActivity.BREW_DIM_BRIGHTNESS,a.getWindow().getAttributes().screenBrightness,0f);
                assertEquals(keep,a.getWindow().getAttributes().flags & keep);
                a.onUserInteraction();
                assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
                loop.idleFor(delay);
                c.pause();
                assertEquals(originalTitle,a.getWindow().getAttributes().getTitle().toString());
                assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
                loop.idleFor(delay);
                assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
                c.resume();
                assertEquals(MainActivity.X3_BREW_WINDOW_TITLE,a.getWindow().getAttributes().getTitle().toString());
                loop.idleFor(delay);
                assertEquals(MainActivity.BREW_DIM_BRIGHTNESS,a.getWindow().getAttributes().screenBrightness,0f);
            } finally {
                if (session.isRecording()) session.discardActive();
                dashboard.invoke(a);
            }
            assertEquals(originalTitle,a.getWindow().getAttributes().getTitle().toString());
            assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
            loop.idleFor(delay);
            assertEquals(original,a.getWindow().getAttributes().screenBrightness,0f);
        }
    }

    @Test public void choosesAndRemembersEachGrinderAndCancelsDraft() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=controller.get();
            JSONObject snapshot=new JSONObject().put("kind",EquipmentPresets.KIND).put("schemaVersion",1)
                .put("dripperPresets",new JSONArray().put("V60")).put("grinderPresets",new JSONArray().put("Grinder A").put("Grinder B"))
                .put("lastDripper","V60").put("lastGrinder",JSONObject.NULL).put("mt80Enabled",true);
            Field e=MainActivity.class.getDeclaredField("equipment"); e.setAccessible(true); e.set(a,EquipmentPresets.from(snapshot));
            Method picker=MainActivity.class.getDeclaredMethod("grinderPage"); picker.setAccessible(true); picker.invoke(a);
            find(content(a),"Grinder A",false).performClick();
            assertNotNull(find(content(a),"未设置研磨度",true));
            assertTrue(find(content(a),"增加研磨度 1",true).performLongClick());
            find(content(a),"增加研磨度 0.1",true).performClick();
            assertNotNull(find(content(a),"研磨度 10.1",true));
            View recipe=content(a);
            for(int width:new int[]{360,400,466}) {
                int spec=View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY);
                recipe.measure(spec,spec); recipe.layout(0,0,width,width);
                View left=find(recipe,"减少研磨度 1",true),right=find(recipe,"增加研磨度 1",true);
                assertTrue(left.getRight()<right.getLeft()); assertTrue(left.getWidth()>=width*47/233);
            }
            find(recipe,"确认",false).performClick();
            assertNotNull(find(content(a),"磨豆机 · Grinder A\n研磨度 · 10.1",false));
            picker.invoke(a); find(content(a),"Grinder B",false).performClick();
            assertNotNull(find(content(a),"未设置研磨度",true));
            find(content(a),"增加研磨度 1",true).performClick();
            a.onBackPressed(); a.onBackPressed();
            assertNotNull(find(content(a),"磨豆机 · Grinder A\n研磨度 · 10.1",false));
            picker.invoke(a); find(content(a),"Grinder A",false).performClick();
            assertNotNull(find(content(a),"研磨度 10.1",true));
            find(content(a),"清除研磨度",true).performClick(); find(content(a),"确认",false).performClick();
            assertNotNull(find(content(a),"磨豆机 · Grinder A\n研磨度未设置",false));
        }
    }

    @Test public void noBeanChoiceIsExplicitAndSurvivesReopening() throws Exception {
        android.content.Context app=RuntimeEnvironment.getApplication();
        android.content.SharedPreferences recipe=app.getSharedPreferences("recipe",0);
        recipe.edit().clear().putString("beanScope","legacy-scope").putString("beanId","legacy-bean").commit();
        ScaleService.Snapshot original=ScaleService.snapshot;
        try {
            Telemetry.Stats stats=new Telemetry.Stats();
            stats.lastAt=android.os.SystemClock.elapsedRealtime();
            ScaleService.snapshot=new ScaleService.Snapshot("实时称重",new Telemetry.Reading(0,100,0,88),stats,new float[0]);
            try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity a=c.get();
                assertNull(find(content(a),"开始",false));
                find(content(a),"选豆",true).performClick();
                View option=find(content(a),"不使用咖啡豆",false);
                assertNotNull(option);
                option.performClick();
                assertNotNull(find(content(a),"咖啡豆，不使用咖啡豆，点击更换",true));
                assertNotNull(find(content(a),"开始",false));
                assertTrue(recipe.getBoolean("skipBean",false));
                assertFalse(recipe.contains("beanId"));
                assertFalse(recipe.contains("beanScope"));
            }
            try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity a=c.get();
                View chosen=find(content(a),"咖啡豆，不使用咖啡豆，点击更换",true);
                assertNotNull(chosen); chosen.performClick();
                assertNotNull(find(content(a),"不使用咖啡豆，已选中",true));
                Method select=MainActivity.class.getDeclaredMethod("selectBean",JSONObject.class,String.class);
                select.setAccessible(true);
                select.invoke(a,new JSONObject().put("id","next-bean").put("name","下一包豆"),"fixture-scope");
                assertFalse(recipe.contains("skipBean"));
                assertEquals("next-bean",recipe.getString("beanId",null));
                assertNotNull(find(content(a),"咖啡豆，下一包豆，点击更换",true));
            }
        } finally {
            recipe.edit().clear().commit();
            ScaleService.snapshot=original;
        }
    }

    @Test public void noBeanIsTheLastOptionWithoutReorderingBeans() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            WatchForm form=new WatchForm(a,"手冲豆单");
            JSONArray beans=new JSONArray().put(new JSONObject().put("id","b1").put("name","较早烘焙"))
                .put(new JSONObject().put("id","b2").put("name","较晚烘焙"));
            a.appendBeanOptions(form,beans,"fixture-scope");
            form.button("返回冲煮",()->{});
            java.util.ArrayList<String> actions=new java.util.ArrayList<>();
            clickableText(form.root,actions);
            assertEquals(java.util.Arrays.asList("较早烘焙","较晚烘焙","不使用咖啡豆","返回冲煮"),actions);
        }
    }

    private static void clickableText(View view,java.util.List<String> out) {
        if(view instanceof TextView && view.isClickable()) out.add(((TextView)view).getText().toString());
        if(view instanceof ViewGroup) for(int i=0;i<((ViewGroup)view).getChildCount();i++)
            clickableText(((ViewGroup)view).getChildAt(i),out);
    }

    @Test public void freezesSettingAndPreservesPhoneCompatibleNote() throws Exception {
        android.content.Context app=RuntimeEnvironment.getApplication();
        String db="manual-grind-test.db"; app.deleteDatabase(db);
        try(BrewStore store=new BrewStore(app,db)) {
            JSONObject bean=new JSONObject().put("id","fixture").put("name","Fixture");
            String scope="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
            BrewSession brew=new BrewSession(store);
            brew.begin(scope,bean,15,92,"V60","Grinder A",241,100,100000,1000);
            brew.sample(1010,100,0); brew.sample(1250,210,3); brew.sample(1920,310,0);
            JSONObject note=WatchNote.prepare(new BrewSession(store).recoverInterrupted()).note;
            assertEquals("24.1",note.getJSONObject("params").getString("grindSize"));
            assertEquals("Grinder A",note.getJSONObject("params").getString("grinder"));
            assertFalse(note.has("grinderRecord"));
            assertThrows(IllegalArgumentException.class,()->BrewStore.header("bookoo-1",scope,100000,15,92,"V60",bean,EquipmentPresets.MT80,20));
            assertThrows(IllegalArgumentException.class,()->BrewStore.header("bookoo-1",scope,100000,15,92,"V60",bean,"Grinder A",-1));
        } finally {app.deleteDatabase(db);}
    }

    @Test public void longPressConfirmationRemovesOnlyChosenLocalRecord() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            BrewSession brew=BrewSession.get(a);
            JSONObject one=new JSONObject().put("id","delete-test-one").put("name","待删测试");
            JSONObject two=new JSONObject().put("id","delete-test-two").put("name","保留测试");
            brew.begin("fixture",one,15,92,"V60",0,1773123456789L,1000);
            brew.sample(1000,0,0); brew.sample(1250,10,0);
            String removed=brew.finish(1280).getString("id");
            brew.begin("fixture",two,15,92,"V60",0,1773123456789L,1000);
            brew.sample(1000,0,0); brew.sample(1250,10,0);
            String kept=brew.finish(1280).getString("id");
            Method history=MainActivity.class.getDeclaredMethod("showHistory"); history.setAccessible(true); history.invoke(a);
            View row=findPrefix(content(a),"待删测试\n");
            assertNotNull(row); assertTrue(row.performLongClick());
            android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            assertNotNull(find(dialog.getWindow().getDecorView(),"只删除手表本地记录？",false));
            find(dialog.getWindow().getDecorView(),"取消",false).performClick();
            assertTrue(brew.store().isPending(removed));
            assertTrue(row.performLongClick());
            dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            find(dialog.getWindow().getDecorView(),"删除",false).performClick();
            assertFalse(brew.store().isPending(removed));
            assertTrue(brew.store().isPending(kept));
            assertNull(findPrefix(content(a),"待删测试\n"));
            assertNotNull(findPrefix(content(a),"保留测试\n"));
            assertNotNull(find(content(a),"已删除本地记录",false));
        }
    }

    @Test public void preparedScreenRefreshesDraftOnResumeAndAfterDiscardNotOnPulse() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            BrewStore store=BrewSession.get(a).store();
            assertNull(find(content(a),"处理草稿",false));
            store.beginDraft(BrewStore.header("bookoo-314159","fixture",1773123456789L,15,92,"V60",null));
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(1,java.util.concurrent.TimeUnit.SECONDS);
            assertNull(find(content(a),"处理草稿",false));
            c.pause().resume();
            find(content(a),"处理草稿",false).performClick();
            android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            find(dialog.getWindow().getDecorView(),"放弃",false).performClick();
            assertFalse(store.hasDraft());
            assertNull(find(content(a),"处理草稿",false));
        }
    }

    @Test public void pourRemindersCanBeEditedAndOnlyFireAtSavedStages() throws Exception {
        android.content.Context app=RuntimeEnvironment.getApplication();
        PourAlerts.settings(app).edit().clear().commit();
        MainActivity.suppressDiscoveryForFixture=true;
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            find(content(a),"菜单",true).performClick();
            find(content(a),"震动提醒",false).performClick();
            assertNotNull(find(content(a),"震动提醒",false));
            find(content(a),"添加提醒",false).performClick();
            find(content(a),"加1秒",true).performClick();
            find(content(a),"确定",false).performClick();
            find(content(a),"添加提醒",false).performClick();
            find(content(a),"确定",false).performClick();
            assertArrayEquals(new int[0],PourAlerts.read(app));
            find(content(a),"保存",false).performClick();
            assertArrayEquals(new int[]{31,61},PourAlerts.read(app));
            assertTrue(PourAlerts.settings(app).getBoolean("enabled",false));
            assertFalse(PourAlerts.save(app,true,java.util.Arrays.asList(5,5)));
            org.robolectric.shadows.ShadowVibrator vibrator=org.robolectric.Shadows.shadowOf(app.getSystemService(android.os.Vibrator.class));
            vibrator.setHasVibrator(true);
            org.robolectric.shadows.ShadowLooper looper=org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper());
            PourAlerts alerts=new PourAlerts(app);
            alerts.start(android.os.SystemClock.elapsedRealtime());
            looper.idleFor(30,java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(vibrator.isVibrating());
            looper.idleFor(1,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(vibrator.isVibrating());
            c.pause().resume(); // UI re-entry neither clears nor restarts the pending alert.
            looper.idleFor(29,java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(vibrator.isVibrating());
            looper.idleFor(1,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(vibrator.isVibrating());
            alerts.start(android.os.SystemClock.elapsedRealtime());
            alerts.stop();
            looper.idleFor(62,java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(vibrator.isVibrating());
        }
    }

    @Test public void foregroundAutomaticallyScansMt80WithBoundedRetryAndCancelsScanOnPause() throws Exception {
        android.content.Context app=RuntimeEnvironment.getApplication();
        org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            android.Manifest.permission.BLUETOOTH_SCAN,android.Manifest.permission.BLUETOOTH_CONNECT);
        android.bluetooth.BluetoothAdapter adapter=app.getSystemService(android.bluetooth.BluetoothManager.class).getAdapter();
        org.robolectric.Shadows.shadowOf(adapter).setEnabled(true);
        org.robolectric.Shadows.shadowOf(adapter).setIsMultipleAdvertisementSupported(true);
        org.robolectric.shadows.ShadowBluetoothLeScanner scanner=org.robolectric.Shadows.shadowOf(adapter.getBluetoothLeScanner());
        MainActivity.suppressDiscoveryForFixture=false;
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            assertEquals(1,scanner.getActiveScans().size());
            assertNotNull(findPrefix(content(c.get()),"磨豆机 · MT80\n查找中"));
            // Initial 10s scan + 3 bounded backoff retries (6s, 12s, 20s) complete within 80s and stop.
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(80,java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(scanner.getActiveScans().isEmpty());
            assertNotNull(findPrefix(content(c.get()),"磨豆机 · MT80\n未找到设备"));
            c.pause().resume();
            assertEquals(1,scanner.getActiveScans().size());
            c.pause();
            assertTrue(scanner.getActiveScans().isEmpty());
        }
    }

    @Test public void idleHomeNeedsTwoRightSwipesWithinWindowAndSubpageDoesNotCount() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            find(content(a),"菜单",true).performClick();
            swipe(a,true); // Menu → home does not arm exit.
            assertNotNull(find(content(a),"菜单",true));
            swipe(a,true);
            assertFalse(a.isFinishing());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(2501,java.util.concurrent.TimeUnit.MILLISECONDS);
            swipe(a,true);
            assertFalse(a.isFinishing());
            swipe(a,false); // Intervening vertical gesture cancels the confirmation.
            swipe(a,true);
            assertFalse(a.isFinishing());
            swipe(a,true);
            assertTrue(a.isFinishing());
        }
    }

    @Test public void rightSwipesNeverFinishAnActiveBrew() throws Exception {
        try(org.robolectric.android.controller.ActivityController<MainActivity> c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            BrewSession brew=BrewSession.get(a);
            brew.begin("fixture",null,15,92,"V60",0,1773123456789L,android.os.SystemClock.elapsedRealtime());
            try {
                swipe(a,true); swipe(a,true); a.onBackPressed();
                assertFalse(a.isFinishing());
                assertTrue(brew.isRecording());
            } finally { brew.discardActive(); }
        }
    }

    private static void swipe(MainActivity activity,boolean right) {
        long now=android.os.SystemClock.uptimeMillis();
        for(int i=0;i<3;i++) {
            android.view.MotionEvent e=android.view.MotionEvent.obtain(now,now,
                new int[]{android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_MOVE,android.view.MotionEvent.ACTION_UP}[i],
                right?80+i*140:80,right?100:100+i*140,0);
            try { activity.dispatchTouchEvent(e); } finally { e.recycle(); }
        }
    }

    private static View findPrefix(View v,String text) {
        if(v instanceof TextView && ((TextView)v).getText().toString().startsWith(text)) return v;
        if(v instanceof ViewGroup) for(int i=0;i<((ViewGroup)v).getChildCount();i++) {
            View hit=findPrefix(((ViewGroup)v).getChildAt(i),text); if(hit!=null) return hit;
        }
        return null;
    }

    private static View content(MainActivity a) { return ((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0); }
    private static View find(View v,String expected,boolean describe) {
        CharSequence value=describe?v.getContentDescription():v instanceof TextView?((TextView)v).getText():null;
        if(expected.contentEquals(value==null?"":value)) return v;
        if(v instanceof ViewGroup) for(int i=0;i<((ViewGroup)v).getChildCount();i++) {
            View hit=find(((ViewGroup)v).getChildAt(i),expected,describe); if(hit!=null) return hit;
        }
        return null;
    }
}