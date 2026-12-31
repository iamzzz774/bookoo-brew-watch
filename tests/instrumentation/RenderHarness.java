package coffee.bookoo.brew.watch;

import android.app.*;
import android.content.Intent;
import android.graphics.*;
import android.os.*;
import android.view.*;
import android.widget.TextView;
import java.io.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import org.json.JSONObject;

/** Local-only instrumented render; fixtures never touch BLE, notes or persistence. */
public final class RenderHarness extends Instrumentation {
    private boolean endHoldOnly, holdModal, exitOnly, reminderLabelOnly, brewDimOnly;
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        endHoldOnly="true".equals(args.getString("endHoldOnly"));
        holdModal=args.getBoolean("holdModal") || "true".equals(args.getString("holdModal"));
        exitOnly="true".equals(args.getString("exitOnly"));
        reminderLabelOnly="true".equals(args.getString("reminderLabelOnly"));
        brewDimOnly="true".equals(args.getString("brewDimOnly"));
        start();
    }
    @Override public void onStart() {
        Bundle result=new Bundle();
        Throwable[] failure={null};
        MainActivity.suppressDiscoveryForFixture=true;
        try {
            Intent i=new Intent(getTargetContext(),MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            MainActivity a=(MainActivity) startActivitySync(i);
            if (endHoldOnly) {
                verifyBrewDim(a);
                result.putString("stream","PASS: scale fixture: short release and slide out kept recording; hold opened 采样不足 before release.");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if (brewDimOnly) {
                verifyBrewDim(a);
                result.putString("stream","\nPASS: X3 focused with dim brightness and keep-on beyond system timeout; touch and finish restore brightness and title. Isolated database.\n");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if (reminderLabelOnly) {
                runOnMainSync(()->{
                    try {
                        ViewGroup host=a.findViewById(android.R.id.content);
                        ArrayList<View> views=new ArrayList<>();
                        host.findViewsWithText(views,"菜单",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
                        if(views.size()!=1 || !views.get(0).performClick()) throw new AssertionError("menu missing");
                        views.clear();
                        host.findViewsWithText(views,"震动提醒",View.FIND_VIEWS_WITH_TEXT);
                        if(views.size()!=1 || !views.get(0).performClick()) throw new AssertionError("reminder entry missing");
                        List<String> text=labels(host);
                        if(!text.contains("震动提醒") || !text.contains("添加提醒") && !text.contains("试一下震动"))
                            throw new AssertionError("reminder page title missing");
                    } catch(Throwable e) { failure[0]=e; }
                    finally { a.finish(); }
                });
                if(failure[0]!=null) throw failure[0];
                result.putString("stream","\nPASS: 震动提醒 menu and page title. No Bluetooth or settings writes.\n");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if (exitOnly) {
                runOnMainSync(()->{
                    if (BrewSession.get(a).isRecording()) throw new AssertionError("Live brew");
                    dispatchRight(a);
                    if (a.isFinishing()) throw new AssertionError("First swipe exited");
                    dispatchRight(a);
                    if (!a.isFinishing()) throw new AssertionError("Second swipe did not exit");
                });
                result.putString("stream","\nPASS: X3 application touch dispatch: first right swipe stays, second right swipe exits.\n");
                finish(Activity.RESULT_OK,result);
                return;
            }
            if (holdModal) {
                verifyModalAfterTimeout(a);
                result.putString("stream","\nPASS: short-brew dialog remained focused and interactive beyond the device timeout. No live brew or note was created.\n");
                finish(Activity.RESULT_OK,result);
                return;
            }
            runOnMainSync(()->{
                ScaleService.Snapshot prior=ScaleService.snapshot;
                boolean wasActive=ScaleService.active;
                try {
                    if (wasActive) throw new IllegalStateException("Refusing test during a BLE session");
                    assertForegroundScreenPolicy(a);
                    if(MainActivity.ratioSweep(Double.NaN)!=0 || MainActivity.ratioSweep(-1)!=0
                        || MainActivity.ratioSweep(0)!=0 || MainActivity.ratioSweep(10)!=90
                        || MainActivity.ratioSweep(15)!=135 || MainActivity.ratioSweep(25)!=180)
                        throw new AssertionError("ratio gauge scale");
                    View content=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
                    Method update=MainActivity.class.getDeclaredMethod("update");
                    update.setAccessible(true);
                    if (labels(content).contains("流速 · g/s") || labels(content).stream().noneMatch(s->s.startsWith("滤杯 · "))) throw new AssertionError("prep screen");
                    if(labels(content).stream().anyMatch(s->s.equalsIgnoreCase("BOOKOO BREW"))) throw new AssertionError("brand header");
                    assertGrinderPicker(a,content,update);
                    assertRecipeStepper(a,content,update);
                    View retry=content.findViewWithTag("arc-action");
                    View tare=content.findViewWithTag("tare-action");
                    if (!retry.isClickable() || !"连接咖啡秤".contentEquals(retry.getContentDescription()) || !labels(content).contains("连秤") || tare.isEnabled())
                        throw new AssertionError("prep reconnect / disabled tare");
                    for(int px:new int[]{360,400,466}) render(a,content,px,"idle",WatchPalette.OUTLINE);
                    Field chosen=MainActivity.class.getDeclaredField("chosen");
                    chosen.setAccessible(true);
                    chosen.set(a,new JSONObject().put("name","测试手冲豆"));
                    Telemetry.Stats stats=new Telemetry.Stats();
                    long now=SystemClock.elapsedRealtime();
                    for (int n=0;n<100;n++) stats.accept(now-1000+n*10,false);
                    stats.darkCount=54;
                    ScaleService.snapshot=new ScaleService.Snapshot("实时称重",new Telemetry.Reading(145000,224.5,2.4,88),stats,
                        new float[]{0,0.2f,1.1f,2.1f,3f,2.5f,0.6f,Float.NaN,0.1f,1.9f,3.2f,2.3f,2.4f,3.3f,2.5f});
                    ScaleService.active=true;
                    update.invoke(a);
                    if (!tare.isEnabled()) throw new AssertionError("fresh fixture should show enabled tare");
                    for (int px:new int[]{360,400,466}) render(a,content,px,px==466?"fixture":null);
                    if (!labels(content).containsAll(Arrays.asList("开始","测试手冲豆")) || labels(content).stream().anyMatch(s->s.startsWith("秤已连接") || s.equals("流速 · g/s"))) throw new AssertionError(labels(content));
                    ScaleService.snapshot=new ScaleService.Snapshot("实时称重",new Telemetry.Reading(145000,224.5,2.4,88),new Telemetry.Stats(),new float[0]);
                    update.invoke(a);
                    if (!labels(content).contains("连接中") || labels(content).contains("开始") || tare.isEnabled()) throw new AssertionError("stale not hidden");
                    render(a,content,466,"stale",WatchPalette.OUTLINE);
                    if (labels(content).contains("流速曲线")) throw new AssertionError("redundant graph label");
                    assertShortBrewPrompt(a);
                    assertSwipeBack(a);
                } catch(Throwable ex) { failure[0]=ex; }
                finally { ScaleService.snapshot=prior; ScaleService.active=wasActive; a.finish(); }
            });
            if(failure[0]!=null) throw failure[0];
            verifyLiveRaster((MainActivity) startActivitySync(i));
            result.putString("stream","\nPASS: 360/400/466 layouts; live raster, screen flags, compact status, short-brew actions and swipe/recording guards. Sample values are fixtures.\n");
            finish(Activity.RESULT_OK,result);
        } catch(Throwable ex) {
            result.putString("stream","\nRound layout failed: "+ex+"\n"); finish(Activity.RESULT_CANCELED,result);
        }
    }
    private void assertGrinderPicker(MainActivity a,View content,Method update) throws Exception {
        Field data=MainActivity.class.getDeclaredField("equipment"), value=MainActivity.class.getDeclaredField("grinderChoice");
        data.setAccessible(true); value.setAccessible(true);
        Object original=data.get(a), previous=value.get(a);
        EquipmentPresets fixture=EquipmentPresets.from(new JSONObject().put("kind",EquipmentPresets.KIND).put("schemaVersion",1)
            .put("dripperPresets",new org.json.JSONArray().put("V60")).put("grinderPresets",new org.json.JSONArray().put("手摇磨豆机"))
            .put("lastDripper","V60").put("lastGrinder",EquipmentPresets.MT80).put("mt80Enabled",true));
        try {
            data.set(a,fixture); value.set(a,MainActivity.defaultGrinder(fixture,null)); update.invoke(a);
            ArrayList<View> selectors=new ArrayList<>(); content.findViewsWithText(selectors,"磨豆机，",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
            if(selectors.size()!=1 || !selectors.get(0).performClick()) throw new AssertionError("missing grinder selector");
            View picker=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            android.widget.Button manual=button(picker,"手摇磨豆机");
            if(manual==null || !manual.performClick()) throw new AssertionError("cannot select manual grinder");
            View grind=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            if(!labels(grind).contains("研磨度")) throw new AssertionError("manual grind editor missing");
            byDescription(grind,"增加研磨度 1").performLongClick();
            byDescription(grind,"增加研磨度 0.1").performClick();
            if(!labels(grind).contains("10.1")) throw new AssertionError("wrong manual grind steps");
            for(int px:new int[]{360,400,466}) render(a,grind,px,px==466?"manual-grind":null);
            grind.findViewWithTag("arc-action").performClick();
            TextView selector=(TextView)selectors.get(0);
            if(!selector.getText().toString().contains("\n研磨度 · 10.1")) throw new AssertionError("missing homepage manual grind");
            selector.performClick(); picker=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            button(picker,"手摇磨豆机").performClick(); grind=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            if(!labels(grind).contains("10.1")) throw new AssertionError("last manual grinder setting not retained");
            byDescription(grind,"清除研磨度").performClick(); a.onBackPressed();
            picker=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            button(picker,"手摇磨豆机").performClick(); grind=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            if(!labels(grind).contains("10.1")) throw new AssertionError("Back committed manual change");
            a.onBackPressed(); a.onBackPressed();
            if(!"手摇磨豆机".equals(MainActivity.defaultGrinder(fixture,"手摇磨豆机"))) throw new AssertionError("sync overrides valid watch choice");
            selectors.get(0).performClick(); picker=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            android.widget.Button mt80=button(picker,EquipmentPresets.MT80);
            if(mt80==null || !mt80.performClick() || !"磨豆机 · MT80\n未连接".contentEquals(selector.getText())) throw new AssertionError("cannot select MT80");
            if(labels(content).contains("连接 MT80")) throw new AssertionError("duplicate MT80 action");
            MainActivity.renderGrinderRow(selector,EquipmentPresets.MT80,Mt80Radio.Status.CONNECTING,null,false,null);
            if(!"磨豆机 · MT80\n连接中…".contentEquals(selector.getText())) throw new AssertionError("connection state not on row");
            java.lang.reflect.Constructor<Mt80Protocol.Sample> make=Mt80Protocol.Sample.class.getDeclaredConstructor(long.class,long.class,int.class,int.class,int.class,String.class);
            make.setAccessible(true);
            Mt80Protocol.Sample sample=make.newInstance(1L,1L,650,65,2560,"IDLE");
            MainActivity.renderGrinderRow(selector,EquipmentPresets.MT80,Mt80Radio.Status.READY,sample,false,null);
            if(!"磨豆机 · MT80\n650 μm · 65/2560".contentEquals(selector.getText())) throw new AssertionError("missing live status params");
            for(int px:new int[]{360,400,466}) {
                render(a,content,px,px==466?"grinder":null,WatchPalette.OUTLINE);
                if(selector.getLayout().getLineCount()!=2 || selector.getLayout().getEllipsisCount(1)>0) throw new AssertionError("MT80 details clipped @"+px+" lines="+selector.getLayout().getLineCount()+" text="+selector.getText());
            }
        } finally { data.set(a,original); value.set(a,previous); update.invoke(a); }
    }
    private void assertRecipeStepper(MainActivity a,View content,Method update) throws Exception {
        Field dose=MainActivity.class.getDeclaredField("dose"), temp=MainActivity.class.getDeclaredField("temperature");
        dose.setAccessible(true); temp.setAccessible(true);
        double originalDose=dose.getDouble(a); int originalTemp=temp.getInt(a);
        Method open=MainActivity.class.getDeclaredMethod("recipePage"); open.setAccessible(true);
        try {
            dose.setDouble(a,15); temp.setInt(a,92); open.invoke(a);
            View recipe=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            View minus=byDescription(recipe,"减少粉量"), plus=byDescription(recipe,"增加粉量"), cooler=byDescription(recipe,"降低水温"), warmer=byDescription(recipe,"提高水温");
            if(!minus.performClick() || !warmer.performClick() || !labels(recipe).containsAll(Arrays.asList("14.5 g","93 ℃"))) throw new AssertionError("wrong step size");
            if(!plus.performClick() || !cooler.performClick() || !labels(recipe).containsAll(Arrays.asList("15.0 g","92 ℃"))) throw new AssertionError("wrong direction");
            for(int px:new int[]{360,400,466}) {
                render(a,recipe,px,px==466?"recipe":null);
                if(minus.getLeft()>=plus.getLeft() || cooler.getLeft()>=warmer.getLeft() || minus.getWidth()<Math.round(px*47f/233)) throw new AssertionError("bad step zones");
            }
            plus.performClick(); cooler.performClick(); a.onBackPressed();
            if(dose.getDouble(a)!=15 || temp.getInt(a)!=92) throw new AssertionError("Back committed change");
            dose.setDouble(a,100); temp.setInt(a,50); open.invoke(a);
            recipe=((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0);
            if(byDescription(recipe,"增加粉量").isEnabled() || byDescription(recipe,"降低水温").isEnabled()) throw new AssertionError("limit controls enabled");
            byDescription(recipe,"减少粉量").performClick(); byDescription(recipe,"提高水温").performClick();
            ((View)recipe.findViewWithTag("arc-action")).performClick();
            if(dose.getDouble(a)!=99.5 || temp.getInt(a)!=51 || !labels(content).contains("粉量 99.5 g   /   51 ℃")) throw new AssertionError("confirmed values missing on home");
        } finally { dose.setDouble(a,originalDose); temp.setInt(a,originalTemp); update.invoke(a); }
    }
    private View byDescription(View root,String description) {
        ArrayList<View> matches=new ArrayList<>(); root.findViewsWithText(matches,description,View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        if(matches.size()!=1) throw new AssertionError("not one control: "+description);
        return matches.get(0);
    }
    private static void dispatchRight(MainActivity a) {
        long time=SystemClock.uptimeMillis();
        int[] actions={MotionEvent.ACTION_DOWN,MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP};
        for (int i=0;i<actions.length;i++) {
            MotionEvent event=MotionEvent.obtain(time,time,actions[i],90+130*i,235,0);
            try { a.dispatchTouchEvent(event); } finally { event.recycle(); }
        }
    }

    private void verifyModalAfterTimeout(MainActivity a) throws Exception {
        int timeout=android.provider.Settings.System.getInt(a.getContentResolver(),android.provider.Settings.System.SCREEN_OFF_TIMEOUT);
        if(timeout<1 || timeout>70000) throw new AssertionError("unexpected screen timeout");
        PowerManager power=a.getSystemService(PowerManager.class);
        Dialog[] dialog={null};
        try {
            runOnMainSync(()->{
                dialog[0]=a.shortBrewPrompt(true,null,null);
                WatchForm.showPrompt(a,dialog[0]);
            });
            SystemClock.sleep(1500);
            for(int n=0;n<=timeout+2500;n+=500) {
                boolean[] focused={false};
                runOnMainSync(()-> focused[0]=dialog[0].getWindow().getDecorView().hasWindowFocus());
                if(!focused[0] || !power.isInteractive()) throw new AssertionError("dialog lost focus or display after "+n+" ms");
                SystemClock.sleep(500);
            }
        } finally { runOnMainSync(()->{if(dialog[0]!=null)dialog[0].dismiss();a.finish();}); }
    }
    private void injectEnd(long down,int action,int x,int y) {
        MotionEvent event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,y,0);
        try { sendPointerSync(event); } finally { event.recycle(); }
    }
    private void verifyBrewDim(MainActivity a) throws Throwable {
        boolean[] focused={false};
        for (int i=0;i<24 && !focused[0];i++) {
            runOnMainSync(()->focused[0]=a.hasWindowFocus());
            if (!focused[0]) SystemClock.sleep(250);
        }
        if (!focused[0]) { runOnMainSync(a::finish); throw new AssertionError("watch UI blocked the test window"); }
        String db="brew-dim-instrumentation-fixture.db";
        Field field=MainActivity.class.getDeclaredField("session"); field.setAccessible(true);
        Method dashboard=MainActivity.class.getDeclaredMethod("showDashboard"); dashboard.setAccessible(true);
        BrewSession prior=(BrewSession)field.get(a);
        if (prior.isRecording() || prior.store().hasDraft() || ScaleService.active) throw new AssertionError("busy");
        Throwable[] failure={null};
        float[] brightness={-1f};
        String[] title={null};
        try (BrewStore store=new BrewStore(a,db)) {
            BrewSession fixture=new BrewSession(store);
            try {
                runOnMainSync(()->{
                    try {
                        brightness[0]=a.getWindow().getAttributes().screenBrightness;
                        title[0]=a.getWindow().getAttributes().getTitle().toString();
                        field.set(a,fixture);
                        fixture.begin(new String(new char[64]).replace('\0','a'), null,15,92,"V60",0,
                            System.currentTimeMillis(),SystemClock.elapsedRealtime());
                        dashboard.invoke(a);
                    } catch(Throwable ex) { failure[0]=ex; }
                });
                if (failure[0]!=null) throw failure[0];
                if(endHoldOnly) {
                    waitForIdleSync();
                    int[] pos=new int[2];
                    runOnMainSync(()->{
                        View end=a.findViewById(android.R.id.content).findViewWithTag("arc-action");
                        end.getLocationOnScreen(pos);
                        pos[0]+=end.getWidth()/2; pos[1]+=end.getHeight()*2/3;
                    });
                    for(int mode=0;mode<3;mode++) {
                        long down=SystemClock.uptimeMillis();
                        injectEnd(down,MotionEvent.ACTION_DOWN,pos[0],pos[1]);
                        if(mode==0) { SystemClock.sleep(250); injectEnd(down,MotionEvent.ACTION_UP,pos[0],pos[1]); }
                        if(mode==1) injectEnd(down,MotionEvent.ACTION_MOVE,pos[0],pos[1]-120);
                        SystemClock.sleep(750);
                        boolean prompt=getUiAutomation().getRootInActiveWindow().findAccessibilityNodeInfosByText("采样不足").size()>0;
                        if(mode!=0) injectEnd(down,MotionEvent.ACTION_UP,pos[0],pos[1]-(mode==1?120:0));
                        if(prompt!=(mode==2) || !fixture.isRecording() || store.history().length()!=0) throw new AssertionError("end mode="+mode+" prompt="+prompt);
                    }
                    sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
                    waitForIdleSync();
                    return;
                }
                SystemClock.sleep(MainActivity.BREW_DIM_DELAY_MS+2000);
                runOnMainSync(()->{
                    try {
                        WindowManager.LayoutParams attrs=a.getWindow().getAttributes();
                        if (!a.hasWindowFocus() || !a.getSystemService(PowerManager.class).isInteractive()
                            || (attrs.flags & WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)==0
                            || attrs.screenBrightness!=MainActivity.BREW_DIM_BRIGHTNESS
                            || !MainActivity.X3_BREW_WINDOW_TITLE.contentEquals(attrs.getTitle()))
                            throw new AssertionError("dim focus="+a.hasWindowFocus()+" brightness="+attrs.screenBrightness+" title="+attrs.getTitle());
                        a.onUserInteraction();
                        if(a.getWindow().getAttributes().screenBrightness!=brightness[0]) throw new AssertionError("touch did not restore brightness");
                        fixture.discardActive(); dashboard.invoke(a);
                        if(!title[0].contentEquals(a.getWindow().getAttributes().getTitle()) || store.hasDraft())
                            throw new AssertionError("recording title or draft was not cleared");
                    } catch(Throwable ex) { failure[0]=ex; }
                });
                if(failure[0]!=null) throw failure[0];
            } finally {
                runOnMainSync(()->{
                    try { if(fixture.isRecording()) fixture.discardActive(); field.set(a,prior); }
                    catch(Exception ex) { throw new IllegalStateException(ex); }
                    finally { a.finish(); }
                });
            }
        } finally { a.deleteDatabase(db); }
    }
    private void assertForegroundScreenPolicy(MainActivity a) {
        int keep=WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        int wakeOrUnlock=WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED;
        try {
            callActivityOnResume(a);
            int flags=a.getWindow().getAttributes().flags;
            if ((flags&keep)==0 || (flags&wakeOrUnlock)!=0) throw new AssertionError("foreground flags="+flags);
            callActivityOnPause(a);
            if ((a.getWindow().getAttributes().flags&keep)!=0) throw new AssertionError("keep-on survived pause");
        } finally { callActivityOnResume(a); }
        if ((a.getWindow().getAttributes().flags&keep)==0) throw new AssertionError("keep-on not restored on return");
    }
    private List<String> labels(View v) {
        ArrayList<String> out=new ArrayList<>();
        if(v instanceof TextView) out.add(((TextView)v).getText().toString());
        if(v instanceof ViewGroup) for(int j=0;j<((ViewGroup)v).getChildCount();j++) out.addAll(labels(((ViewGroup)v).getChildAt(j)));
        return out;
    }
    private void assertShortBrewPrompt(MainActivity a) {
        int[] fired={0,0};
        for (String action:new String[]{"继续","放弃","保存","滑动","返回"}) {
            boolean canSave=!action.equals("返回");
            Dialog p=a.shortBrewPrompt(canSave,()->fired[0]++,()->fired[1]++);
            WatchForm.showPrompt(a,p);
            try {
                int flags=p.getWindow().getAttributes().flags;
                int keep=WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
                if((flags&keep)==0 || (flags&(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED|WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON))!=0)
                    throw new AssertionError("modal flags");
                View root=p.findViewById(android.R.id.content);
                List<String> buttons=labels(root);
                if(!buttons.equals(canSave?Arrays.asList("冲煮时间较短","继续","放弃","保存"):Arrays.asList("采样不足","继续","放弃")))
                    throw new AssertionError(buttons);
                if (action.equals("滑动")) {
                    sendSwipe(p::dispatchTouchEvent,35,100,240,100);
                    if(p.isShowing()) throw new AssertionError("modal swipe");
                } else if (canSave) {
                    android.widget.Button target=button(root,action);
                    if(target==null || !target.performClick() || p.isShowing()) throw new AssertionError("modal action "+action);
                } else p.onBackPressed();
            } finally { p.dismiss(); }
        }
        if(fired[0]!=1 || fired[1]!=1) throw new AssertionError("callback dispatch");
        WatchForm form=new WatchForm(a,"测试");
        TextView status=form.status();
        if(status.getVisibility()!=View.GONE) throw new AssertionError("empty status occupies a row");
        WatchForm.status(status,"失败");
        if(status.getVisibility()!=View.VISIBLE) throw new AssertionError("missing error feedback");
    }
    private android.widget.Button button(View v,String label) {
        if(v instanceof android.widget.Button && label.contentEquals(((TextView)v).getText())) return (android.widget.Button)v;
        if(v instanceof ViewGroup) for(int j=0;j<((ViewGroup)v).getChildCount();j++) {
            android.widget.Button b=button(((ViewGroup)v).getChildAt(j),label); if(b!=null) return b;
        }
        return null;
    }
    private interface Touch { boolean send(MotionEvent e); }
    private void sendSwipe(Touch target,float x,float y,float toX,float toY) {
        long now=SystemClock.uptimeMillis();
        int[] actions={MotionEvent.ACTION_DOWN,MotionEvent.ACTION_MOVE,MotionEvent.ACTION_UP};
        for(int i=0;i<actions.length;i++) {
            MotionEvent e=MotionEvent.obtain(now,now+i*100,actions[i],x+(toX-x)*i/2,y+(toY-y)*i/2,0);
            try { target.send(e); } finally { e.recycle(); }
        }
    }
    private void assertSwipeBack(MainActivity a) throws Exception {
        SwipeBack swipe=new SwipeBack(a);
        int[] caught={0};
        Touch track=e->{ if(swipe.accepts(e)) caught[0]++; return true; };
        sendSwipe(track,240,330,255,110);
        sendSwipe(track,350,235,100,235);
        sendSwipe(track,100,233,125,234);
        if(caught[0]!=0) throw new AssertionError("false back gesture");
        sendSwipe(track,100,233,335,230);
        if(caught[0]!=1) throw new AssertionError("right swipe not detected");

        View root=a.findViewById(android.R.id.content);
        ArrayList<View> menu=new ArrayList<>(); root.findViewsWithText(menu,"菜单",View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        if(menu.size()!=1 || !menu.get(0).performClick() || !labels(root).containsAll(Arrays.asList("本地记录","同步设备预设"))) throw new AssertionError("menu entry");
        sendSwipe(a::dispatchTouchEvent,230,325,234,125);
        if(!labels(root).contains("本地记录")) throw new AssertionError("vertical swipe navigated");
        sendSwipe(a::dispatchTouchEvent,90,233,350,233);
        if(labels(root).stream().noneMatch(s->s.startsWith("滤杯 · ")) || labels(root).contains("本地记录")) throw new AssertionError("menu swipe did not return");

        Field field=MainActivity.class.getDeclaredField("session"); field.setAccessible(true);
        BrewSession previous=(BrewSession)field.get(a);
        ScaleService.Snapshot original=ScaleService.snapshot;
        String db="swipe-fixture.db";
        a.deleteDatabase(db);
        try(BrewStore store=new BrewStore(a,db)) {
            BrewSession isolated=new BrewSession(store);
            JSONObject bean=new JSONObject().put("id","swipe-bean").put("name","Fixture").put("remaining",10);
            long now=SystemClock.elapsedRealtime();
            isolated.begin(new String(new char[64]).replace('\0','a'),bean,15,92,"V60",100,System.currentTimeMillis()-85000,now-85000);
            field.set(a,isolated);
            Telemetry.Stats stats=new Telemetry.Stats(); stats.accept(now,false);
            ScaleService.snapshot=new ScaleService.Snapshot("实时称重",new Telemetry.Reading(0,324.5,2.4,88),stats,
                new float[]{0,0.8f,2.4f,3.1f,0.4f,Float.NaN,0.5f,1.6f,2.4f});
            Method update=MainActivity.class.getDeclaredMethod("update"); update.setAccessible(true); update.invoke(a);
            if(!labels(root).containsAll(Arrays.asList("224.5","1:15.0","1:25","2.4","结束"))) throw new AssertionError(labels(root));
            if(labels(root).stream().anyMatch(s->s.startsWith("滤杯 · "))) throw new AssertionError("setup visible during brew");
            for(int px:new int[]{360,400,466}) render(a,((ViewGroup)root).getChildAt(0),px,null);
            sendSwipe(a::dispatchTouchEvent,145,404,320,404);
            a.onBackPressed();
            if(!isolated.isRecording() || a.isFinishing() || !labels(root).contains("结束") || store.history().length()!=0)
                throw new AssertionError("swipe escaped or ended recording");
            isolated.discardActive();
            update.invoke(a);
            if(labels(root).stream().noneMatch(s->s.startsWith("滤杯 · ")) || labels(root).contains("结束")) throw new AssertionError("did not return to prep");
        } finally { ScaleService.snapshot=original; field.set(a,previous); a.deleteDatabase(db); }
    }
    private void verifyLiveRaster(MainActivity a) throws Throwable {
        Throwable[] failure={null};
        Field field=MainActivity.class.getDeclaredField("session"); field.setAccessible(true);
        Method update=MainActivity.class.getDeclaredMethod("update"); update.setAccessible(true);
        String db="live-screen-fixture.db";
        a.deleteDatabase(db);
        ScaleService.Snapshot original=ScaleService.snapshot;
        try(BrewStore store=new BrewStore(a,db)) {
            BrewSession isolated=new BrewSession(store);
            try {
                runOnMainSync(()->{
                    try {
                        long now=SystemClock.elapsedRealtime();
                        isolated.begin(new String(new char[64]).replace('\0','a'),new JSONObject().put("id","live-fixture").put("name","Fixture"),
                            15,92,"V60",100,System.currentTimeMillis()-85000,now-85000);
                        field.set(a,isolated);
                        Telemetry.Stats stats=new Telemetry.Stats(); stats.accept(now,false);
                        ScaleService.snapshot=new ScaleService.Snapshot("实时称重",new Telemetry.Reading(0,324.5,2.4,88),stats,
                            new float[]{0,.5f,1.7f,2.4f,2.7f,2.6f,1.7f,0f,.5f,1.7f,2.4f,1.8f});
                        update.invoke(a);
                    } catch(Throwable e) { failure[0]=e; }
                });
                if(failure[0]!=null) throw failure[0];
                waitForIdleSync();
                SystemClock.sleep(500);
                runOnMainSync(()->{
                    try {
                        Telemetry.Stats stats=new Telemetry.Stats(); stats.accept(SystemClock.elapsedRealtime(),false);
                        ScaleService.Snapshot fixture=ScaleService.snapshot;
                        ScaleService.snapshot=new ScaleService.Snapshot("实时称重",fixture.reading,stats,fixture.curve);
                        update.invoke(a);
                        render(a,((ViewGroup)a.findViewById(android.R.id.content)).getChildAt(0),466,"recording");
                    }
                    catch(Throwable e) { failure[0]=e; }
                });
                if(failure[0]!=null) throw failure[0];
            } finally {
                runOnMainSync(()->{ScaleService.snapshot=original; isolated.discardActive(); a.finish();});
            }
        } finally {a.deleteDatabase(db);}
    }
    private void render(Activity a,View root,int size,String name) throws IOException {
        render(a,root,size,name,WatchPalette.PRIMARY);
    }
    private void render(Activity a,View root,int size,String name,int expectedActionColor) throws IOException {
        int spec=View.MeasureSpec.makeMeasureSpec(size,View.MeasureSpec.EXACTLY);
        forceTreeLayout(root);
        root.measure(spec,spec); root.layout(0,0,size,size);
        ViewGroup group=(ViewGroup)root;
        double center=size/2.0, radius=center-2;
        View firstSelector=null;
        for(int j=0;j<group.getChildCount();j++) {
            View v=group.getChildAt(j);
            if("prep-selector".equals(v.getTag())) {
                if(firstSelector==null) firstSelector=v;
                else if(v.getLeft()!=firstSelector.getLeft() || v.getRight()!=firstSelector.getRight())
                    throw new AssertionError("inconsistent homepage selector width @"+size);
                verifySelectorCorners(v);
            }
            if (!"arc-action".equals(v.getTag()) && !"tare-action".equals(v.getTag())) for(int x:new int[]{v.getLeft(),v.getRight()}) for(int y:new int[]{v.getTop(),v.getBottom()}) {
                if (Math.hypot(x-center,y-center)>radius) throw new AssertionError("clipped view "+j+" @ "+size);
            }
            if(v instanceof TextView) {
                TextView text=(TextView)v;
                if(text.getLayout().getEllipsisCount(0)>0 && !"prep-selector".equals(text.getTag())) throw new AssertionError("truncated label "+text.getText());
            }
        }
        if(name==null)return;
        Bitmap b=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
        Canvas c=new Canvas(b); c.drawColor(Color.BLACK);
        Path circle=new Path(); circle.addCircle((float)center,(float)center,(float)center,Path.Direction.CW);
        c.clipPath(circle); root.draw(c);
        if("recording".equals(name)) {
            int light=0;
            for(int y=size/6;y<size*3/4;y++) for(int x=size/6;x<size*5/6;x++) {
                int pix=b.getPixel(x,y);
                if(Color.red(pix)>224 && Color.green(pix)>224 && Color.blue(pix)>224) light++;
            }
            if(light<200) {
                StringBuilder debug=new StringBuilder();
                for(int k=0;k<group.getChildCount();k++) if(group.getChildAt(k) instanceof TextView) {
                    TextView t=(TextView)group.getChildAt(k);
                    debug.append(' ').append(t.getText()).append(':').append(t.getWidth()).append('x').append(t.getHeight())
                        .append('/').append(t.getLayout().getHeight()).append(" y=").append(t.getScrollY())
                        .append(" color=").append(Integer.toHexString(t.getCurrentTextColor())).append(" layer=").append(t.getLayerType());
                }
                throw new AssertionError("live telemetry glyphs absent in raster: "+light+debug);
            }
            try { assertRasterTextCentered(b,0.34f,0.265f,0.475f,0.50f,"weight"); }
            catch(AssertionError err) {
                TextView weight=(TextView)group.getChildAt(2);
                throw new AssertionError(err.getMessage()+" weight="+weight.getText()+" scroll="+weight.getScrollX()+" "+weight.getLeft()+".."+weight.getRight()+" layout="+weight.getLayout().getLineLeft(0)+".."+weight.getLayout().getLineRight(0));
            }
            assertRasterTextCentered(b,0.36f,0.84f,0.96f,0.50f,"end action");
            if(b.getPixel(size/2,Math.round(size*13f/233))!=WatchPalette.GREEN ||
                b.getPixel(Math.round(size*220f/233),size/2)!=WatchPalette.OUTLINE)
                throw new AssertionError("ratio arc not proportional at 1:15");
        }
        View tare=root.findViewWithTag("tare-action");
        if(tare!=null) {
            int y=Math.round(size*.83f);
            if(b.getPixel(size/2,y)!=WatchPalette.BG || b.getPixel(Math.round(size*.37f),y)!=expectedActionColor ||
                b.getPixel(Math.round(size*.63f),y)!=(tare.isEnabled()?0xff414141:WatchPalette.PANEL))
                throw new AssertionError("split arc colors / center gap");
        } else if(b.getPixel(size/2,Math.round(size*.965f))!=expectedActionColor ||
            b.getPixel(Math.round(size*.20f),Math.round(size*.965f))==expectedActionColor)
            throw new AssertionError("bottom arc fill/geometry");
        File target=new File(a.getExternalFilesDir(null),"render-"+name+".png");
        try(OutputStream stream=new FileOutputStream(target)) { if(!b.compress(Bitmap.CompressFormat.PNG,100,stream)) throw new IOException("compress"); }
        finally { b.recycle(); }
    }
    private void forceTreeLayout(View v) {
        v.forceLayout();
        if(v instanceof ViewGroup) for(int i=0;i<((ViewGroup)v).getChildCount();i++) forceTreeLayout(((ViewGroup)v).getChildAt(i));
    }
    private void verifySelectorCorners(View view) {
        int w=view.getWidth(), h=view.getHeight();
        Bitmap b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        try {
            android.graphics.drawable.Drawable background=view.getBackground();
            background.setBounds(0,0,w,h); background.draw(new Canvas(b));
            // Compare the half-coverage edge rather than raw alpha, which varies
            // by a pixel under Skia's mirrored antialiasing and odd-size rounding.
            for(int y=1;y<Math.min(20,h/3);y+=2) {
                int[] edge=new int[4];
                for(int side=0;side<4;side++) {
                    int row=side<2?y:h-1-y;
                    for(int x=0;x<w/2;x++) if(Color.alpha(b.getPixel(side%2==0?x:w-1-x,row))>=128) {
                        edge[side]=x; break;
                    }
                }
                for(int e:edge) if(Math.abs(e-edge[0])>2)
                    throw new AssertionError("homepage card uses nonuniform corner radii: "+Arrays.toString(edge)+" @"+w+"x"+h);
            }
            if(Color.alpha(b.getPixel(0,0))>8 || b.getPixel(w/2,h/2)!=WatchPalette.PANEL)
                throw new AssertionError("homepage card fill or corner missing");
        } finally { b.recycle(); }
    }
    private void assertRasterTextCentered(Bitmap bitmap,float span,float from,float to,float target,String label) {
        int size=bitmap.getWidth(),left=size,right=0,count=0;
        for(int y=Math.round(size*from); y<Math.round(size*to);y++)
            for(int x=Math.round(size*(target-span));x<Math.round(size*(target+span));x++) {
                int pixel=bitmap.getPixel(x,y);
                if(Math.min(Color.red(pixel),Math.min(Color.green(pixel),Color.blue(pixel)))<=224) continue;
                left=Math.min(left,x); right=Math.max(right,x); count++;
            }
        if(count<50 || Math.abs((left+right)/2f-size*target)>size*.025f)
            throw new AssertionError(label+" raster not centered: "+left+".."+right+" count="+count);
    }
} 