package coffee.bookoo.brew.watch;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import android.app.Dialog;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Native round-screen probe inspired by the arrangement of scale dashboards. */
public final class MainActivity extends Activity {
    private static final int INK=WatchPalette.TEXT, SUB=WatchPalette.SUB, BG=WatchPalette.BG;
    private final Handler main=new Handler(Looper.getMainLooper());
    private TextView state, weight, timer, flow, ratio, detail, beanLabel;
    private ArcButton button, tareButton;
    private Chart chart;
    private RoundLayout dashboard;
    private boolean dashboardVisible, livePage;
    private String seenFeedback="";
    private long feedbackUntil;
    private TextView dripperLabel, recipeLabel;
    private TextView grinderSelector;
    private Mt80Radio grinder;
    private boolean grinderRequested, grinderToastArmed, userLeaving;
    private final Mt80Retry mt80Retry=new Mt80Retry();
    private Mt80Radio.Status lastGrinderStatus=Mt80Radio.Status.IDLE;
    private Mt80Protocol.Sample latestMt80Sample, cupGrinderSnapshot;
    private String latestMt80BeanId;
    private static final long MT80_PAUSE_GRACE_MS=30_000L;
    private static final long MT80_FALLBACK_LOOKBACK_MS=600_000L;
    private EquipmentPresets equipment;
    private String grinderChoice;
    private final java.util.Map<String,Integer> fixtureGrindTicks=new java.util.HashMap<>();
    private boolean deferredEquipment;
    private SwipeBack swipeBack;
    private static final long EXIT_SWIPE_MS=2500;
    private long exitSwipeUntil;
    private Toast exitHint;
    private Runnable pageBack, beanBack;
    private boolean interruptedDraft, draftUnreadable;
    private BrewSession session;
    private static final String NO_BEAN="不使用咖啡豆";
    private JSONObject chosen;
    private boolean skipBean;
    private String chosenScope, localMessage="", dripper="V60";
    private double dose=15;
    private int temperature=92;
    static boolean sampleWriteFailed;
    static boolean suppressDiscoveryForFixture;
    private boolean foreground;
    static final long BREW_DIM_DELAY_MS=10_000;
    static final float BREW_DIM_BRIGHTNESS=0.12f;
    // OWW261's wrist-down controller recognizes this focused-window hint.
    static final String X3_BREW_WINDOW_TITLE="TITLE_KEEP_SCREEN_ON";
    private Float previousBrightness;
    private CharSequence previousWindowTitle;
    private final Runnable dimBrewDisplay=()->{
        if (!foreground || !session.isRecording()) return;
        WindowManager.LayoutParams attrs=getWindow().getAttributes();
        if (previousBrightness==null) previousBrightness=attrs.screenBrightness;
        // Never raise an already lower explicit window brightness.
        attrs.screenBrightness=previousBrightness>=0f ? Math.min(previousBrightness,BREW_DIM_BRIGHTNESS)
            : BREW_DIM_BRIGHTNESS;
        getWindow().setAttributes(attrs);
    };
    private long connectCheckAt;
    private long launchPendingUntil;
    private boolean connectPermissionPending;
    private final Runnable releaseIdleGrinder=()->{
        if(!foreground && !session.isRecording() && grinder!=null) {
            grinderRequested=false; grinder.close();
        }
    };
    private final Runnable pulse=new Runnable() {
        @Override public void run() {
            if (!foreground) return;
            autoConnectScale();
            autoConnectGrinder();
            if (dashboardVisible) update();
            if (!session.isRecording() && !suppressDiscoveryForFixture) {
                WatchCloud.get(MainActivity.this).autoUpload();
            }
            main.postDelayed(this,200);
        }
    };
    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG); getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        session=BrewSession.get(this);
        swipeBack=new SwipeBack(this);
        android.content.SharedPreferences recipe=getSharedPreferences("recipe",MODE_PRIVATE);
        dose=recipe.getFloat("dose",15);
        temperature=recipe.getInt("temp",92);
        dripper=recipe.getString("dripper","V60");
        readEquipment(false);
        grinder=new Mt80Radio(this,()->chosen==null?null:chosen.optString("id",null),()->{
            Mt80Radio.Status status=grinder.status();
            Mt80Protocol.Sample s=grinder.sample();
            if(s!=null && EquipmentPresets.MT80.equals(grinderChoice)) {
                latestMt80Sample=s;
                latestMt80BeanId=chosen==null?null:chosen.optString("id",null);
                if(session.isRecording()) cupGrinderSnapshot=s;
            }
            if(status!=lastGrinderStatus) {
                lastGrinderStatus=status;
                if(status==Mt80Radio.Status.READY || status==Mt80Radio.Status.GRINDING) {
                    mt80Retry.linked();
                    grinderToastArmed=false;
                } else if(Mt80Retry.retryableLoss(status)) {
                    mt80Retry.onLoss(SystemClock.elapsedRealtime());
                }
            }
            if(dashboardVisible && !livePage) {
                refreshGrinderRow();
                if(grinderToastArmed && (status==Mt80Radio.Status.NOT_FOUND || status==Mt80Radio.Status.CONNECT_FAILED)) {
                    grinderToastArmed=false;
                    toast("确认 MT80 已开机；若手机或 Mac 已连接，请先断开");
                }
            }
        });
        skipBean=recipe.getBoolean("skipBean",false);
        if(!skipBean) restoreBean(recipe.getString("beanScope",null),recipe.getString("beanId",null));
        showDashboard();
    }
    private void restoreBean(String scope,String id) {
        if (scope==null || id==null) return;
        try {
            CloudClient.Config config=CloudSettings.load(this);
            if (config==null || !config.scope.equals(scope)) return;
            JSONArray beans=session.store().beans(scope);
            for(int n=0;n<beans.length();n++) {
                JSONObject item=beans.getJSONObject(n);
                if (id.equals(item.optString("id"))) { chosen=item; chosenScope=scope; return; }
            }
        } catch(Exception ignored) { /* Offline launch still works. */ }
    }
    private void showDashboard() {
        pageBack=null;
        boolean live=session.isRecording();
        if (livePage!=live) scheduleBrewDim();
        updateBrewWindowTitle();
        if (!live) refreshDraftState();
        if(!live && deferredEquipment) { deferredEquipment=false; readEquipment(true); }
        if (livePage!=live) { dashboard=null; livePage=live; }
        if (dashboardVisible && dashboard!=null) { update(); return; }
        dashboardVisible=true;
        if (dashboard!=null) { setContentView(dashboard); update(); return; }
        RoundLayout layout=new RoundLayout(live && !session.isTimerOnly()); dashboard=layout;
        layout.setBackgroundColor(BG);
        if (session.isTimerOnly()) {
            layout.place(text("仅计时",15,WatchPalette.GREEN,true),49,42,184,65,15);
            timer=text("",45,INK,true);
            timer.setFontFeatureSettings("tnum");
            layout.place(timer,25,66,208,123,45);
            layout.place(text(dripper,12,SUB,false),39,124,194,143,12);
            layout.place(text(grinderChoice,12,SUB,false),39,144,194,164,12);
        } else if (live) buildLive(layout); else buildPreparation(layout);
        detail=text("",10,SUB,false);
        layout.place(detail,51,live?166:173,182,185,10);
        button=new ArcButton(live?0:-1);
        if(live) {
            button.endControl=true;
            button.setContentDescription("长按0.5秒结束");
            tareButton=null;
            layout.place(button,40,171,193,228,15);
        } else {
            button.setOnClickListener(v->primaryAction());
            button.setOnLongClickListener(v->{
                if (!foreground || !dashboardVisible || session.isRecording()) return true;
                refreshDraftState();
                if (interruptedDraft) interrupted();
                else if (!draftUnreadable) startBrew(true);
                return true;
            });
            layout.place(button,40,171,115,228,15);
            tareButton=new ArcButton(1);
            tareButton.setTag("tare-action");
            tareButton.setText("去皮");
            tareButton.setOnClickListener(v->{
                if(!foreground || !dashboardVisible || session.isRecording() || suppressDiscoveryForFixture) return;
                if(!ScaleService.tare(this)) toast("暂不能去皮，请检查秤连接");
                update();
            });
            layout.place(tareButton,118,171,193,228,15);
        }
        setContentView(layout);
        update();
    }
    private void buildPreparation(RoundLayout layout) {
        View menuButton=new MenuButton();
        menuButton.setContentDescription("菜单");
        menuButton.setOnClickListener(v->menu());
        menuButton.setBackground(WearChrome.surface(WatchPalette.BG,72));
        layout.place(menuButton,93,9,140,39,0);
        state=null;
        beanLabel=prepRow("选豆","bean",v->beanList());
        layout.place(beanLabel,32,43,201,86,14);
        dripperLabel=prepRow("滤杯","filter",v->dripperPage());
        dripperLabel.setSingleLine(true); dripperLabel.setHorizontallyScrolling(false);
        layout.place(dripperLabel,32,89,201,119,13);
        grinderSelector=prepRow("磨豆机","grinder",v->grinderPage());
        grinderSelector.setHorizontallyScrolling(false);
        grinderSelector.setEllipsize(android.text.TextUtils.TruncateAt.END);
        layout.place(grinderSelector,32,122,201,160,13);
        recipeLabel=text("",11,SUB,false);
        recipeLabel.setTag("recipe-summary");
        recipeLabel.setOnClickListener(v->recipePage());
        layout.place(recipeLabel,39,160,194,186,11);
    }
    private TextView prepRow(String label,String icon,View.OnClickListener click) {
        TextView v=text(label,14,INK,true);
        v.setSingleLine(false); v.setMaxLines(2);
        v.setTag("prep-selector");
        float d=getResources().getDisplayMetrics().density;
        v.setBackground(WearChrome.surface(WatchPalette.PANEL,12*d));
        v.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        v.setPadding(Math.round(11*d),0,Math.round(8*d),0);
        v.setCompoundDrawablesRelative(WearChrome.glyph(icon,WatchPalette.GREEN,Math.round(17*d)),null,
            WearChrome.glyph("next",SUB,Math.round(14*d)),null);
        v.setCompoundDrawablePadding(Math.round(7*d));
        v.setOnClickListener(click); return v;
    }
    private void buildLive(RoundLayout layout) {
        ratio=text("—",18,WatchPalette.GREEN,true);
        ratio.setFontFeatureSettings("tnum");
        layout.place(ratio,68,21,165,45,18);
        layout.place(text("粉水比 · 刻度 1:20",9,SUB,false),57,44,176,60,9);
        weight=styleText(new TextView(this) {
            // The centered numeric readout has no horizontal viewport offset.
            @Override public void scrollTo(int x,int y) { super.scrollTo(0,y); }
        },"—",49,INK,true);
        weight.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD));
        weight.setFontFeatureSettings("tnum");
        layout.place(weight,37,58,196,113,49);
        state=text("重量 · g",10,INK,false);
        state.setOnClickListener(v->requestConnect());
        layout.place(state,31,112,202,128,10);
        timer=metric(layout,"计时",INK,22,29,127,110,154,168);
        flow=metric(layout,"流速 · g/s",WatchPalette.TEAL,23,123,127,204,154,168);
        chart=new Chart();
        layout.place(chart,56,171,177,185,0);
    }
    private void primaryAction() {
        if (session.isRecording()) return;
        refreshDraftState();
        if (interruptedDraft) { interrupted(); return; }
        if (draftUnreadable) { update(); return; }
        if (!freshScale()) { requestConnect(); return; }
        if (ScaleService.tarePending()) return;
        if (!hasBeanChoice()) { beanList(); return; }
        startBrew(false);
    }
    private boolean freshScale() {
        ScaleService.Snapshot s=ScaleService.snapshot;
        long now=SystemClock.elapsedRealtime();
        return s.reading!=null && s.lastAt>=0 && now>=s.lastAt && now-s.lastAt<=Telemetry.STALE_MS;
    }
    private void refreshDraftState() {
        try { interruptedDraft=session.hasInterrupted(); draftUnreadable=false; }
        catch(RuntimeException failed) { interruptedDraft=false; draftUnreadable=true; }
    }
    private void menu() {
        if (session.isRecording()) return;
        dashboardVisible=false;
        pageBack=this::showDashboard;
        WatchForm form=new WatchForm(this,"菜单");
        form.button("选择手冲豆",()->beanList(this::menu));
        form.button("震动提醒",this::pourSettings);
        form.button("同步设备预设",this::syncEquipment);
        form.button("本地记录",this::showHistory);
        form.button("云连接",()->startActivity(new Intent(this,CloudSetupActivity.class)));
        if (ScaleService.active) form.button("断开咖啡秤",()->{
            ScaleService.disconnectByUser(this); showDashboard();
        });
        if (grinder.isActive()) form.button("断开 MT80",()->{
            main.removeCallbacks(releaseIdleGrinder);
            mt80Retry.disconnect();
            grinderRequested=false; grinderToastArmed=false;
            clearMt80Snapshots();
            grinder.close(); showDashboard();
        });
        form.button("返回冲煮",this::showDashboard);
        form.show();
    }
    private void pourSettings() {
        java.util.ArrayList<Integer> times=new java.util.ArrayList<>();
        for(int seconds:PourAlerts.read(this)) times.add(seconds);
        editPourStages(times,PourAlerts.settings(this).getBoolean("enabled",false));
    }
    private void editPourStages(java.util.ArrayList<Integer> times,boolean enabled) {
        if(session.isRecording()) return;
        dashboardVisible=false;
        pageBack=this::menu;
        WatchForm form=new WatchForm(this,"震动提醒");
        form.label("从点「开始」计时",12,SUB,false);
        form.button(enabled?"✓ 提醒已开启":"提醒已关闭",()->editPourStages(times,!enabled));
        for(int i=0;i<times.size();i++) {
            final int row=i;
            form.button("第 "+(i+1)+" 段 · "+timeLabel(times.get(i)),()->editPourTime(times,enabled,row));
        }
        if(times.size()<PourAlerts.MAX_STAGES) form.button("添加提醒",()->editPourTime(times,enabled,-1));
        form.button("试一下震动",()->PourAlerts.vibrate(this));
        form.primary("保存",()->{
            if(PourAlerts.save(this,enabled,times)) { menu(); toast("已保存震动提醒"); }
            else toast("保存失败，请重试");
        });
        form.show();
    }
    private static String timeLabel(int seconds) { return String.format(Locale.ROOT,"%d:%02d",seconds/60,seconds%60); }
    private void editPourTime(java.util.ArrayList<Integer> times,boolean enabled,int row) {
        pageBack=()->editPourStages(times,enabled);
        WatchForm form=new WatchForm(this,row<0?"添加提醒":"第 "+(row+1)+" 段");
        int proposed=row<0?(times.isEmpty()?30:Math.min(PourAlerts.MAX_SECONDS,times.get(times.size()-1)+30)):times.get(row);
        int[] value={proposed};
        TextView display=form.label(timeLabel(value[0]),28,INK,true);
        LinearLayout controls=new LinearLayout(this);
        form.column.addView(controls,new LinearLayout.LayoutParams(-1,-2));
        for(int delta:new int[]{-10,-1,1,10}) {
            TextView b=new TextView(this); b.setText((delta>0?"+":"")+delta);
            b.setContentDescription((delta>0?"加":"减")+Math.abs(delta)+"秒");
            b.setTextSize(15); b.setTextColor(WatchPalette.GREEN); b.setGravity(Gravity.CENTER);
            b.setBackground(WearChrome.surface(WatchPalette.PANEL,form.dp(12)));
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,form.dp(48),1);
            p.setMargins(form.dp(2),0,form.dp(2),0); controls.addView(b,p);
            b.setOnClickListener(v->{value[0]=Math.max(1,Math.min(PourAlerts.MAX_SECONDS,value[0]+delta));set(display,timeLabel(value[0]));});
            b.setOnLongClickListener(v->{value[0]=Math.max(1,Math.min(PourAlerts.MAX_SECONDS,value[0]+delta*6));set(display,timeLabel(value[0]));return true;});
        }
        form.label("单位：秒",11,SUB,false);
        if(row>=0) form.button("删除这一段",()->{times.remove(row);editPourStages(times,enabled);});
        form.primary("确定",()->{
            int other=times.indexOf(value[0]);
            if(other>=0 && other!=row) { toast("这个时间已设置"); return; }
            boolean first=times.isEmpty();
            if(row<0) times.add(value[0]); else times.set(row,value[0]);
            java.util.Collections.sort(times); editPourStages(times,enabled || first);
        });
        form.show();
    }
    private void syncEquipment() {
        if(session.isRecording() || suppressDiscoveryForFixture) return;
        boolean started=WatchEquipment.get(this).refresh(result->{
            if(isFinishing() || isDestroyed()) return;
            switch(result) {
                case SYNCED:
                    if(session.isRecording()) deferredEquipment=true;
                    else { readEquipment(true); showDashboard(); }
                    toast("设备与冲煮偏好已同步");
                    break;
                case MISSING: toast("请在手机打开 BOOKOO Brew 后重试"); break;
                case NO_CONNECTION: toast("请先设置云连接"); break;
                default: toast("同步失败，已保留现有预设");
            }
        });
        toast(started?"正在同步设备预设…":"设备预设正在同步");
    }
    private boolean hasBeanChoice() { return skipBean || chosen!=null; }
    private void clearMt80Snapshots() {
        latestMt80Sample=null; latestMt80BeanId=null; cupGrinderSnapshot=null;
    }
    private void selectBean(JSONObject bean,String scope) {
        String prevBean=chosen==null?null:chosen.optString("id",null);
        String nextBean=bean==null?null:bean.optString("id",null);
        if(!java.util.Objects.equals(prevBean,nextBean)) { latestMt80Sample=null; latestMt80BeanId=null; }
        chosen=bean;
        chosenScope=bean==null?null:scope;
        skipBean=bean==null;
        android.content.SharedPreferences.Editor edit=getSharedPreferences("recipe",MODE_PRIVATE).edit();
        if(skipBean) edit.putBoolean("skipBean",true).remove("beanScope").remove("beanId");
        else {
            edit.remove("skipBean").putString("beanScope",scope).putString("beanId",bean.optString("id"));
            applyBeanPreferences(edit);
        }
        edit.apply();
        showDashboard();
    }
    private void beanList() {
        beanList(this::showDashboard);
    }
    private void beanList(Runnable back) {
        if (session.isRecording()) return;
        dashboardVisible=false;
        beanBack=back;
        pageBack=back;
        WatchForm form=new WatchForm(this,"手冲豆单");
        JSONArray list=new JSONArray();
        String scope=null;
        try {
            CloudClient.Config config=CloudSettings.load(this);
            if (config==null) {
                form.button("设置云连接",()->startActivity(new Intent(this,CloudSetupActivity.class)));
            } else {
                list=session.store().beans(config.scope);
                scope=config.scope;
                final TextView status=form.status();
                if (list.length()==0) WatchForm.status(status,"暂无手冲豆");
                form.button("更新豆单",()->{
                    WatchCloud cloud=WatchCloud.get(this);
                    if (cloud.busy()) { WatchForm.status(status,"同步中"); return; }
                    WatchForm.status(status,"更新中…");
                    cloud.refresh(()->{
                        if (!form.root.isAttachedToWindow() || isFinishing()) return;
                        if (cloud.message().startsWith("豆单已更新")) beanList(back);
                        else WatchForm.status(status,cloud.message());
                    });
                });
            }
        } catch(Exception failed) { form.label("本地豆单无法读取",11,WatchForm.SUB,false); }
        appendBeanOptions(form,list,scope);
        form.button("返回冲煮",this::showDashboard); form.show();
    }
    void appendBeanOptions(WatchForm form,JSONArray list,String scope) {
        for(int j=0;j<list.length();j++) {
            JSONObject value=list.optJSONObject(j);
            if(value==null || scope==null) continue;
            String roaster=value.optString("roaster","").trim();
            String line=(roaster.isEmpty()?"":roaster+" · ")+value.optString("name");
            double remaining=value.optDouble("remaining",Double.NaN);
            if (Double.isFinite(remaining)) line+="\n"+String.format(Locale.ROOT,"余 %.1f g",remaining);
            form.button(line,()->selectBean(value,scope));
        }
        form.button(skipBean?"✓ "+NO_BEAN:NO_BEAN,()->selectBean(null,null));
    }
    private void recipePage() {
        if(session.isRecording()) return;
        dashboardVisible=false;
        pageBack=this::showDashboard;
        RoundLayout layout=new RoundLayout(false);
        layout.setBackgroundColor(BG);
        layout.place(text("本杯设置",14,INK,true),63,17,170,41,14);
        TextView qty=recipeStepper(layout,"粉量",49), heat=recipeStepper(layout,"水温",113);
        // Keep decimal changes exact by representing the dose in half-gram increments.
        int[] draft={Math.max(2,Math.min(200,(int)Math.round(dose*2))),Math.max(50,Math.min(100,temperature))};
        TextView minusDose=stepAction(layout,"−","减少粉量",33,64), plusDose=stepAction(layout,"+","增加粉量",152,64);
        TextView minusHeat=stepAction(layout,"−","降低水温",33,128), plusHeat=stepAction(layout,"+","提高水温",152,128);
        Runnable repaint=()->{
            set(qty,String.format(Locale.ROOT,"%.1f g",draft[0]/2.0)); set(heat,draft[1]+" ℃");
            qty.setContentDescription("粉量 "+qty.getText()); heat.setContentDescription("水温 "+heat.getText());
            minusDose.setEnabled(draft[0]>2); plusDose.setEnabled(draft[0]<200);
            minusHeat.setEnabled(draft[1]>50); plusHeat.setEnabled(draft[1]<100);
            for(TextView action:new TextView[]{minusDose,plusDose,minusHeat,plusHeat}) action.setAlpha(action.isEnabled()?1f:.4f);
        };
        minusDose.setOnClickListener(v->{if(draft[0]>2) --draft[0]; repaint.run();});
        plusDose.setOnClickListener(v->{if(draft[0]<200) ++draft[0]; repaint.run();});
        minusHeat.setOnClickListener(v->{if(draft[1]>50) --draft[1]; repaint.run();});
        plusHeat.setOnClickListener(v->{if(draft[1]<100) ++draft[1]; repaint.run();});
        ArcButton done=new ArcButton(); done.setReady(true); done.setText("确认");
        done.setOnClickListener(v->{
            dose=draft[0]/2.0; temperature=draft[1];
            if(!suppressDiscoveryForFixture) getSharedPreferences("recipe",MODE_PRIVATE).edit()
                .putFloat("dose",(float)dose).putInt("temp",temperature).apply();
            showDashboard();
        });
        layout.place(done,40,171,193,228,15);
        repaint.run(); setContentView(layout);
    }
    private TextView recipeStepper(RoundLayout layout,String caption,int top) {
        layout.place(text(caption,11,SUB,false),82,top,151,top+17,11);
        TextView value=text("",18,INK,true);
        value.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD)); value.setFontFeatureSettings("tnum");
        layout.place(value,83,top+17,150,top+60,18);
        return value;
    }
    private TextView stepAction(RoundLayout layout,String sign,String desc,int x,int y) {
        return stepAction(layout,sign,desc,x,y,24);
    }
    private TextView stepAction(RoundLayout layout,String sign,String desc,int x,int y,int size) {
        TextView action=new TextView(this) {
            @Override public CharSequence getAccessibilityClassName() { return "android.widget.Button"; }
        };
        action.setText(sign); action.setTextColor(WatchPalette.GREEN); action.setGravity(Gravity.CENTER);
        action.setIncludeFontPadding(false); action.setContentDescription(desc); action.setFocusable(true);
        action.setBackground(WearChrome.surface(WatchPalette.PANEL,24*getResources().getDisplayMetrics().density));
        layout.place(action,x,y,x+48,y+48,size);
        return action;
    }
    private void dripperPage() {
        dashboardVisible=false;
        pageBack=this::showDashboard;
        WatchForm form=new WatchForm(this,"滤杯");
        java.util.List<String> options=equipment==null?java.util.Arrays.asList("V60","GX2","RF","聪明杯","其他"):equipment.drippers;
        for(String option:options) form.button(option.equals(dripper)?"✓ "+option:option,()->{
            if(session.isRecording()) return;
            dripper=option;
            android.content.SharedPreferences.Editor edit=getSharedPreferences("recipe",MODE_PRIVATE).edit().putString("dripper",option);
            applyDripperDose(edit);
            edit.apply();
            showDashboard();
        });
        form.show();
    }
    private void readEquipment(boolean newPhoneSnapshot) {
        EquipmentPresets next=WatchEquipment.get(this).cached();
        equipment=next;
        android.content.SharedPreferences pref=getSharedPreferences("recipe",MODE_PRIVATE);
        if(next!=null && (newPhoneSnapshot || !next.drippers.contains(dripper))) dripper=next.lastDripper==null?next.drippers.get(0):next.lastDripper;
        grinderChoice=defaultGrinder(next,pref.getString("watchGrinder",null));
        if(grinder!=null && !EquipmentPresets.MT80.equals(grinderChoice)) {
            main.removeCallbacks(releaseIdleGrinder);
            grinderRequested=false; grinderToastArmed=false; clearMt80Snapshots(); grinder.close();
        }
        if(next!=null && !suppressDiscoveryForFixture) {
            android.content.SharedPreferences.Editor edit=pref.edit().putString("dripper",dripper).putString("watchGrinder",grinderChoice);
            if(newPhoneSnapshot) {
                if(!skipBean && chosen!=null) {
                    restoreBean(chosenScope,chosen.optString("id",null));
                    applyBeanPreferences(edit);
                }
                applyDripperDose(edit);
            }
            edit.apply();
        }
    }
    private void applyBeanPreferences(android.content.SharedPreferences.Editor edit) {
        if(chosen==null || equipment==null || session.isRecording()) return;
        try {
            CloudClient.Config cfg=CloudSettings.load(this);
            if(cfg==null || !cfg.scope.equals(chosenScope)) return;
        } catch(java.io.IOException invalid) { return; }
        String process=chosen.optString("process", "");
        if(process.isEmpty()) return;
        String preferred=equipment.preferredDripper(process);
        if(preferred!=null) {
            dripper=preferred;
            edit.putString("dripper",dripper);
            applyDripperDose(edit);
        }
    }
    private void applyDripperDose(android.content.SharedPreferences.Editor edit) {
        if(equipment==null || session.isRecording()) return;
        int ticks=equipment.preferredDoseTicks(dripper);
        if(ticks>0) { dose=ticks/2.0; edit.putFloat("dose",(float)dose); }
    }
    static String defaultGrinder(EquipmentPresets presets,String previous) {
        if(presets==null) return EquipmentPresets.MT80;
        if(previous!=null && presets.grinders.contains(previous)) return previous;
        if(presets.lastGrinder!=null) return presets.lastGrinder;
        return presets.grinders.isEmpty()?null:presets.grinders.get(0);
    }
    private void grinderPage() {
        if(session.isRecording()) return;
        dashboardVisible=false;
        pageBack=this::showDashboard;
        WatchForm form=new WatchForm(this,"磨豆机");
        java.util.List<String> options=equipment==null?java.util.Collections.singletonList(EquipmentPresets.MT80):equipment.grinders;
        for(String option:options) form.button(option.equals(grinderChoice)?"✓ "+option:option,()->{
            if(!EquipmentPresets.MT80.equals(option)) { manualGrinderPage(option); return; }
            grinderChoice=option;
            if(!suppressDiscoveryForFixture) getSharedPreferences("recipe",MODE_PRIVATE).edit().putString("watchGrinder",option).apply();
            showDashboard();
            mt80Retry.retryNow();
            connectSelectedGrinder(true);
        });
        if(options.isEmpty()) form.label("手机未设置磨豆机",11,WatchForm.SUB,false);
        form.show();
    }
    private Integer manualGrindTicks(String choice) {
        if(choice==null || EquipmentPresets.MT80.equals(choice)) return null;
        if(suppressDiscoveryForFixture) return fixtureGrindTicks.get(choice);
        int value=getSharedPreferences("manual-grind",MODE_PRIVATE).getInt(choice,-1);
        return value>=0 && value<=BrewStore.MAX_GRIND_TICKS?value:null;
    }
    private void manualGrinderPage(String option) {
        if(session.isRecording()) return;
        pageBack=this::grinderPage;
        RoundLayout layout=new RoundLayout(false); layout.setBackgroundColor(BG);
        layout.place(text("研磨度",15,INK,true),60,20,173,48,15);
        layout.place(text(option,11,SUB,false),47,49,186,68,11);
        TextView value=text("未设置",23,INK,true);
        value.setTypeface(Typeface.create("sans-serif-condensed",Typeface.BOLD)); value.setFontFeatureSettings("tnum");
        layout.place(value,82,75,151,123,23);
        TextView minus=stepAction(layout,"−","减少研磨度 1",29,75), plus=stepAction(layout,"+","增加研磨度 1",156,75);
        TextView fineMinus=stepAction(layout,"−0.1","减少研磨度 0.1",45,129,14), finePlus=stepAction(layout,"+0.1","增加研磨度 0.1",140,129,14);
        TextView clear=text("清除",11,SUB,false); clear.setContentDescription("清除研磨度");

        layout.place(clear,96,129,137,171,11);
        Integer saved=manualGrindTicks(option);
        int[] draft={saved==null?-1:saved};
        Runnable repaint=()->{
            set(value,draft[0]<0?"—":formatGrind(draft[0]));
            value.setContentDescription(draft[0]<0?"未设置研磨度":"研磨度 "+value.getText());
            minus.setEnabled(draft[0]>0); fineMinus.setEnabled(draft[0]>0);
            plus.setEnabled(draft[0]<BrewStore.MAX_GRIND_TICKS); finePlus.setEnabled(plus.isEnabled());
            clear.setEnabled(draft[0]>=0);
            for(TextView control:new TextView[]{minus,plus,fineMinus,finePlus,clear}) control.setAlpha(control.isEnabled()?1f:.4f);
        };
        java.util.function.IntConsumer adjust=delta->{
            draft[0]=Math.max(0,Math.min(BrewStore.MAX_GRIND_TICKS,Math.max(0,draft[0])+delta)); repaint.run();
        };
        minus.setOnClickListener(v->adjust.accept(-10)); plus.setOnClickListener(v->adjust.accept(10));
        minus.setOnLongClickListener(v->{adjust.accept(-100); return true;});
        plus.setOnLongClickListener(v->{adjust.accept(100); return true;});
        fineMinus.setOnClickListener(v->adjust.accept(-1)); finePlus.setOnClickListener(v->adjust.accept(1));
        clear.setOnClickListener(v->{draft[0]=-1; repaint.run();});
        ArcButton done=new ArcButton(); done.setReady(true); done.setText("确认");
        done.setOnClickListener(v->{
            if(session.isRecording() || equipment==null || !equipment.grinders.contains(option)) { showDashboard(); return; }
            main.removeCallbacks(releaseIdleGrinder);
            grinderChoice=option; grinderRequested=false; grinderToastArmed=false; clearMt80Snapshots(); grinder.close();
            if(suppressDiscoveryForFixture) {
                if(draft[0]<0) fixtureGrindTicks.remove(option); else fixtureGrindTicks.put(option,draft[0]);
            } else {
                android.content.SharedPreferences.Editor settings=getSharedPreferences("manual-grind",MODE_PRIVATE).edit();
                if(draft[0]<0) settings.remove(option); else settings.putInt(option,draft[0]);
                settings.apply();
                getSharedPreferences("recipe",MODE_PRIVATE).edit().putString("watchGrinder",option).apply();
            }
            showDashboard();
        });
        layout.place(done,40,171,193,228,15);
        repaint.run(); setContentView(layout);
    }
    private static String formatGrind(int ticks) {
        return ticks%10==0?Integer.toString(ticks/10):String.format(Locale.ROOT,"%.1f",ticks/10.0);
    }
    private void toast(String message) { Toast.makeText(this,message,Toast.LENGTH_SHORT).show(); }
    private void connectSelectedGrinder(boolean manual) {
        if(!foreground || suppressDiscoveryForFixture || session.isRecording() || !EquipmentPresets.MT80.equals(grinderChoice)
            || grinder.isActive()) return;
        if(!Mt80Radio.hasPermissions(this)) {
            if(manual) requestPermissions(Mt80Radio.requiredPermissions(),42);
            return;
        }
        String unavailable=scaleUnavailable();
        if(unavailable!=null) { if(manual) toast(unavailable); return; }
        grinderRequested=true;
        if(manual) grinderToastArmed=true;
        grinder.start();
    }
    private void autoConnectGrinder() {
        if(!foreground || suppressDiscoveryForFixture || session.isRecording() || grinder==null) return;
        long now=SystemClock.elapsedRealtime();
        boolean available=Mt80Radio.hasPermissions(this) && scaleUnavailable()==null;
        if(mt80Retry.ready(now,foreground,EquipmentPresets.MT80.equals(grinderChoice),available,grinder.isActive(),grinder.status())) {
            connectSelectedGrinder(false);
        }
    }
    private void refreshGrinderRow() {
        boolean mt80=EquipmentPresets.MT80.equals(grinderChoice);
        renderGrinderRow(grinderSelector,grinderChoice,mt80?grinder.status():null,
            mt80?grinder.sample():null,mt80 && grinder.journalFailed(),manualGrindTicks(grinderChoice));
    }
    static void renderGrinderRow(TextView row,String choice,Mt80Radio.Status status,Mt80Protocol.Sample sample,boolean journalFailed,Integer manualTicks) {
        boolean mt80=EquipmentPresets.MT80.equals(choice);
        String title=choice==null?"选择磨豆机":"磨豆机 · "+(mt80?"MT80":choice);
        int textWidth=row.getWidth()-row.getCompoundPaddingLeft()-row.getCompoundPaddingRight();
        if(textWidth>0) title=android.text.TextUtils.ellipsize(title,row.getPaint(),textWidth,
            android.text.TextUtils.TruncateAt.END).toString();
        String sub=mt80?(journalFailed?"记录异常":sample==null?grinderStatusText(status):
            sample.bladeGapUm+" μm · "+sample.feedingRpm+"/"+sample.grindRpm):
            choice==null?"":manualTicks==null?"研磨度未设置":"研磨度 · "+formatGrind(manualTicks);
        boolean green=mt80 && !journalFailed && sample!=null;
        String display=sub.isEmpty()?title:title+"\n"+sub;
        String description=choice==null?title:"磨豆机，"+choice+(sub.isEmpty()?"":"，"+(green?"已连接，研磨度 "+sample.bladeGapUm+" 微米，下豆速度 "+sample.feedingRpm+" 转每分，刀盘转速 "+sample.grindRpm+" 转每分":sub))+"，点击更换";
        if(!android.text.TextUtils.equals(description,row.getContentDescription())) row.setContentDescription(description);
        if(!display.contentEquals(row.getText()) || !Boolean.valueOf(green).equals(row.getTag(R.id.grinder_status_color))) {
            row.setTag(R.id.grinder_status_color,green);
            android.text.SpannableString text=new android.text.SpannableString(display);
            if(!sub.isEmpty()) {
                int from=title.length()+1;
                text.setSpan(new android.text.style.RelativeSizeSpan(.80f),from,text.length(),0);
                text.setSpan(new android.text.style.ForegroundColorSpan(green?WatchPalette.GREEN:SUB),from,text.length(),0);
            }
            row.setMaxLines(sub.isEmpty()?1:2);
            row.setText(text);
        }
    }
    private static String grinderStatusText(Mt80Radio.Status status) {
        if(status==null) return "未连接";
        switch(status) {
            case SCANNING: return "查找中…";
            case CONNECTING: return "连接中…";
            case NOT_FOUND: return "未找到设备";
            case MULTIPLE: return "发现多台设备";
            case STALE: return "读数中断";
            case PERMISSION_REQUIRED: return "需要蓝牙权限";
            case BLUETOOTH_OFF: return "蓝牙未开启";
            case FIRMWARE_OLD: case UNSUPPORTED: return "固件不兼容";
            case CONNECT_FAILED: return "连接失败";
            case DISCONNECTED: return "已断开";
            case READY: case GRINDING: return "等待读数…";
            default: return "未连接";
        }
    }
    private String doseLabel() { return String.format(Locale.ROOT,"粉量 %.1f g",dose); }
    private void startBrew(boolean timerOnly) {
        if (session.isRecording() || (!timerOnly && (!freshScale() || !hasBeanChoice()))) return;
        try {
            CloudClient.Config config;
            try { config=CloudSettings.load(this); }
            catch(java.io.IOException unavailable) {
                if(!timerOnly || chosen!=null) throw unavailable;
                config=null; // A standalone timer does not require working cloud credentials.
            }
            if (config==null && !timerOnly) {
                startActivity(new Intent(this,CloudSetupActivity.class)); return;
            }
            if (chosen!=null && (config==null || !config.scope.equals(chosenScope))) {
                chosen=null; chosenScope=null; localMessage="云连接已切换，请重新选豆"; beanList(); return;
            }
            long began=SystemClock.elapsedRealtime();
            long nowWall=System.currentTimeMillis();
            if(EquipmentPresets.MT80.equals(grinderChoice)) {
                grinderRequested=true;
                Mt80Protocol.Sample liveSample=grinder.sample();
                String beanId=chosen==null?null:chosen.optString("id",null);
                if(liveSample!=null) cupGrinderSnapshot=liveSample;
                else if(latestMt80Sample!=null && nowWall>=latestMt80Sample.atMs
                        && nowWall-latestMt80Sample.atMs<=MT80_FALLBACK_LOOKBACK_MS
                        && java.util.Objects.equals(latestMt80BeanId,beanId)) cupGrinderSnapshot=latestMt80Sample;
                else cupGrinderSnapshot=null;
            } else cupGrinderSnapshot=null;
            session.begin(config==null?BrewStore.LOCAL_TIMER_SCOPE:config.scope,chosen,dose,temperature,dripper,grinderChoice,
                manualGrindTicks(grinderChoice),timerOnly?0:ScaleService.snapshot.reading.grams,
                nowWall,began,chosen!=null,timerOnly);
            if (timerOnly && !suppressDiscoveryForFixture) ScaleService.disconnectForTimerOnly();
            if(!suppressDiscoveryForFixture) {
                session.armPourAlerts(this,began);
                if(!timerOnly && !ScaleService.startCupTimer(this)) toast("秤计时未启动，手表仍在记录");
            }
            sampleWriteFailed=false;
            ScaleService.clearPlot();
            getSharedPreferences("recipe",MODE_PRIVATE).edit().putFloat("dose",(float)dose)
                .putInt("temp",temperature).putString("dripper",dripper).apply();
            localMessage=""; showDashboard();
        } catch(Exception failed) { localMessage="未能开始 · 检查本地记录"; update(); }
    }
    private void requestEnd() {
        boolean canSave=session.isTimerOnly() || session.sampleCount()>=2;
        if (session.elapsedMs(SystemClock.elapsedRealtime())>=30_000 && canSave) { saveCup(); return; }
        Runnable discard=()->{
            try { boolean timerOnly=session.isTimerOnly(); session.discardActive(); if(!timerOnly) ScaleService.stopCupTimer(this); main.removeCallbacks(releaseIdleGrinder); grinderRequested=false; grinderToastArmed=false; cupGrinderSnapshot=null; grinder.close(); localMessage="已放弃"; }
            catch(Exception failed) { localMessage="放弃失败 · 本杯已保留"; }
            showDashboard();
        };
        WatchForm.showPrompt(this,shortBrewPrompt(canSave,discard,this::saveCup));
    }
    Dialog shortBrewPrompt(boolean canSave,Runnable discard,Runnable save) {
        Dialog dialog=canSave ? WatchForm.prompt(this,"冲煮时间较短",new String[]{"继续","放弃","保存"},null,discard,save)
            : WatchForm.prompt(this,"采样不足",new String[]{"继续","放弃"},null,discard);
        if (session.isRecording() && isMainlandX3()) {
            WindowManager.LayoutParams attrs=dialog.getWindow().getAttributes();
            attrs.setTitle(X3_BREW_WINDOW_TITLE);
            dialog.getWindow().setAttributes(attrs);
        }
        return dialog;
    }
    private void saveCup() {
        try {
            final Mt80Protocol.Sample fallback=cupGrinderSnapshot;
            boolean useMt80=EquipmentPresets.MT80.equals(grinderChoice) && grinder!=null;
            JSONObject cup=session.finish(SystemClock.elapsedRealtime(),useMt80
                ?(scope,noteId,started,beanId)->grinder.recordForCup(scope,noteId,started,beanId,fallback):null);
            if(!cup.optBoolean("timerOnly")) ScaleService.stopCupTimer(this);
            main.removeCallbacks(releaseIdleGrinder);
            grinderRequested=false; grinderToastArmed=false; cupGrinderSnapshot=null; grinder.close();
            boolean local=BrewStore.LOCAL_TIMER_SCOPE.equals(cup.optString("scope"));
            localMessage=local?"已保存 · 本地":cup.optBoolean("partial")?"已保存 · 不完整":"已保存 · 等待上传";
            showDashboard();
            if (!local && !cup.optBoolean("partial") && !suppressDiscoveryForFixture) {
                localMessage="";
                WatchCloud.get(this).afterSave();
            }
        } catch(Exception failed) { localMessage="未能保存 · 请重试"; update(); }
    }
    private void interrupted() {
        WatchForm.showPrompt(this,WatchForm.prompt(this,"上次冲煮中断",new String[]{"返回","放弃","仅存本地"},null,()->{
                try {session.discardInterrupted();localMessage="已放弃中断记录";}
                catch(Exception failed) {localMessage="未能删除中断记录";}
                refreshDraftState();
                update();
            },()->{
                try {localMessage=session.recoverInterrupted()!=null?"已保存 · 不完整":"没有中断记录";}
                catch(Exception failed) {localMessage="采样不足或保存失败";}
                refreshDraftState();
                update();
            }));
    }
    private void showHistory() {
        showHistory("");
    }
    private void showHistory(String feedback) {
        if (session.isRecording()) return;
        dashboardVisible=false;
        pageBack=this::menu;
        WatchForm form=new WatchForm(this,"冲煮记录");
        WatchCloud cloud=WatchCloud.get(this);
        TextView status=form.status();
        WatchForm.status(status,feedback);
        form.button("重试同步",()->{
            if (cloud.busy()) {WatchForm.status(status,"同步中");return;}
            WatchForm.status(status,"上传中…");
            cloud.upload(()->{if(form.root.isAttachedToWindow() && !isFinishing())showHistory(cloud.message());});
        });
        try {
            JSONArray history=session.store().history();
            if (history.length()==0) form.label("还没有冲煮记录",11,WatchForm.SUB,false);
            java.text.SimpleDateFormat date=new java.text.SimpleDateFormat("MM-dd HH:mm",Locale.ROOT);
            for(int j=0;j<history.length();j++) {
                JSONObject cup=history.getJSONObject(j);
                JSONObject bean=cup.optJSONObject("bean");
                String title=(bean==null?NO_BEAN:bean.optString("name","手冲"))+"\n"+
                    date.format(new java.util.Date(cup.getLong("startedAtMs")))+" · "+
                    (cup.optBoolean("uploaded")?"已上传":BrewStore.LOCAL_TIMER_SCOPE.equals(cup.optString("scope"))?"本地":cup.optBoolean("partial")?"不完整 · 本地":"待同步");
                if(cup.optBoolean("timerOnly")) {
                    title+="\n仅计时 · "+Telemetry.timer((int)cup.optLong("elapsedMs"))
                        +"\n"+cup.optString("dripper")+" · "+cup.optString("grinderName")
                        +(cup.has("grindTicks")?" · "+(cup.optInt("grindTicks")/10.0):"")
                        +"\n"+cup.optDouble("doseG")+" g · "+cup.optInt("tempC")+" ℃";
                    JSONObject grind=cup.optJSONObject("grinderRecord");
                    if(grind!=null) title+="\n"+grind.optLong("bladeGapUm")+" μm · "+grind.optLong("feedingRpm")
                        +" / "+grind.optLong("grindRpm")+" rpm";
                }
                if(BrewStore.stockEligible(cup)) {
                    switch(cup.optInt("stockState")) {
                        case BrewStore.STOCK_CONFIRMED: title+=" · 已扣库存"; break;
                        case BrewStore.STOCK_REVIEW: title+=" · 库存待核对"; break;
                        default: title+=" · 待扣库存"; break;
                    }
                }
                boolean partial=cup.optBoolean("partial");
                TextView row;
                if (partial && !cup.optBoolean("uploaded")) row=form.button(title,()->{
                    WatchForm.showPrompt(this,WatchForm.prompt(this,"上传不完整记录？",new String[]{"取消","上传"},null,()->{
                        if (cloud.busy()) {WatchForm.status(status,"同步中");return;}
                        WatchForm.status(status,"上传中…");
                        cloud.uploadOne(cup.optString("id"),()->{if(form.root.isAttachedToWindow() && !isFinishing())showHistory(cloud.message());});
                    }));
                });
                else row=form.label(title,11,WatchForm.TEXT,false);
                bindLocalDelete(row,cloud,cup.getString("id"),status);
            }
        } catch(Exception failed) { form.label("本地记录暂无法读取",11,WatchForm.SUB,false); }
        form.button("返回冲煮",this::showDashboard); form.show();
    }
    void bindLocalDelete(View row,WatchCloud cloud,String id,TextView status) {
        row.setOnLongClickListener(v->{
            if(cloud.busy()) { WatchForm.status(status,"同步中，请稍后删除"); return true; }
            WatchForm.showPrompt(this,WatchForm.prompt(this,"只删除手表本地记录？",
                new String[]{"取消","删除"},null,()->{
                    try {
                        switch(cloud.deleteLocalCup(id)) {
                            case SYNC_BUSY: WatchForm.status(status,"同步中，请稍后删除"); break;
                            case STOCK_PENDING: WatchForm.status(status,"库存待确认，请先重试同步"); break;
                            case DELETED: showHistory("已删除本地记录"); break;
                            default: showHistory("记录已不在本地");
                        }
                    } catch(Exception failed) { WatchForm.status(status,"删除失败 · 本地记录保留"); }
                }));
            return true;
        });
    }
    @Override public boolean dispatchTouchEvent(MotionEvent event) {
        if (swipeBack!=null && swipeBack.accepts(event)) {
            MotionEvent cancel=SwipeBack.cancel(event);
            try { super.dispatchTouchEvent(cancel); } finally { cancel.recycle(); }
            if (!session.isRecording()) backOrExit();
            return true;
        }
        int action=event.getActionMasked();
        // System-edge Back can cancel the app's touch sequence before invoking onBackPressed.
        if (exitSwipeUntil!=0 && (action==MotionEvent.ACTION_UP || action==MotionEvent.ACTION_POINTER_DOWN)) clearExitSwipe();
        return super.dispatchTouchEvent(event);
    }
    @Override public void onBackPressed() {
        if (session.isRecording()) Toast.makeText(this,"请长按「结束」0.5秒保存本杯",Toast.LENGTH_SHORT).show();
        else backOrExit();
    }
    private void backOrExit() {
        if (pageBack!=null) { clearExitSwipe(); pageBack.run(); return; }
        if (!dashboardVisible || isFinishing()) return;
        long now=SystemClock.uptimeMillis();
        if (exitSwipeUntil>now) { clearExitSwipe(); finish(); return; }
        clearExitSwipe();
        exitSwipeUntil=now+EXIT_SWIPE_MS;
        exitHint=Toast.makeText(this,"再右滑一次退出",Toast.LENGTH_SHORT);
        exitHint.show();
    }
    private void clearExitSwipe() {
        exitSwipeUntil=0;
        if(exitHint!=null) { exitHint.cancel(); exitHint=null; }
    }
    private TextView text(String label,int size,int color,boolean bold) {
        return styleText(new TextView(this),label,size,color,bold);
    }
    private TextView styleText(TextView t,String label,int size,int color,boolean bold) {
        t.setText(label); t.setTextSize(size); t.setTextColor(color);
        t.setGravity(Gravity.CENTER); t.setSingleLine(true); t.setHorizontallyScrolling(false); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setIncludeFontPadding(false); t.setPadding(0,0,0,0);
        t.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));
        return t;
    }
    private TextView metric(RoundLayout l,String caption,int accent,int size,
            int left,int top,int right,int bottom,int captionBottom) {
        TextView value=text("—",size,accent,true);
        value.setFontFeatureSettings("tnum");
        l.place(value,left,top,right,bottom,size);
        l.place(text(caption,10,SUB,false),left,bottom,right,captionBottom,10);
        return value;
    }
    @Override protected void onResume() {
        super.onResume();
        // Applies to the visible app, even before a scale is connected.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        foreground=true;
        userLeaving=false;
        main.removeCallbacks(releaseIdleGrinder);
        updateBrewWindowTitle();
        scheduleBrewDim();
        if(session.isRecording() && !dashboardVisible) showDashboard();
        if (!session.isRecording()) refreshDraftState();
        if (!session.isRecording() && !suppressDiscoveryForFixture) readEquipment(false);
        if (!suppressDiscoveryForFixture) ScaleService.resumeUi();
        mt80Retry.onResume();
        connectCheckAt=0;
        main.removeCallbacks(pulse);
        if (!suppressDiscoveryForFixture && !session.isRecording()) {
            autoConnectScale();
            if (ScaleService.active && !freshScale() && grinder!=null && !grinder.isActive()) {
                mt80Retry.stagger(SystemClock.elapsedRealtime());
            }
        }
        pulse.run();
    }
    @Override protected void onPause() {
        if (swipeBack!=null) swipeBack.reset();
        clearExitSwipe();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        foreground=false;
        if(button!=null) button.cancelEndHold();
        updateBrewWindowTitle();
        scheduleBrewDim();
        if(session.isRecording()) {
            PowerManager power=getSystemService(PowerManager.class);
            android.util.Log.i(ScaleService.TAG,"live UI paused; interactive="+(power!=null && power.isInteractive()));
        }
        if (!suppressDiscoveryForFixture) ScaleService.pauseUi(this,!isFinishing());
        if (!session.isRecording() && grinder!=null) {
            main.removeCallbacks(releaseIdleGrinder);
            Mt80Radio.Status st=grinder.status();
            boolean liveGrinder=st==Mt80Radio.Status.READY || st==Mt80Radio.Status.GRINDING;
            if (isFinishing() || userLeaving || !liveGrinder) {
                grinderRequested=false; grinderToastArmed=false; grinder.close();
            } else {
                main.postDelayed(releaseIdleGrinder,MT80_PAUSE_GRACE_MS);
            }
        }
        main.removeCallbacks(pulse);
        super.onPause();
    }
    @Override protected void onDestroy() {
        main.removeCallbacks(releaseIdleGrinder);
        if (grinder!=null) grinder.close();
        super.onDestroy();
    }
    @Override public void onUserInteraction() {
        super.onUserInteraction();
        scheduleBrewDim();
    }
    private static boolean isMainlandX3() { return "OWW261".equalsIgnoreCase(Build.MODEL); }
    private void updateBrewWindowTitle() {
        if (!isMainlandX3()) return;
        boolean protect=foreground && session.isRecording();
        if (protect==(previousWindowTitle!=null)) return;
        WindowManager.LayoutParams attrs=getWindow().getAttributes();
        if (protect) {
            previousWindowTitle=attrs.getTitle().toString();
            attrs.setTitle(X3_BREW_WINDOW_TITLE);
        } else {
            attrs.setTitle(previousWindowTitle);
            previousWindowTitle=null;
        }
        getWindow().setAttributes(attrs);
    }
    private void scheduleBrewDim() {
        main.removeCallbacks(dimBrewDisplay);
        if (previousBrightness!=null) {
            WindowManager.LayoutParams attrs=getWindow().getAttributes();
            attrs.screenBrightness=previousBrightness;
            getWindow().setAttributes(attrs);
            previousBrightness=null;
        }
        if (foreground && session!=null && session.isRecording()) main.postDelayed(dimBrewDisplay,BREW_DIM_DELAY_MS);
    }
    @Override protected void onUserLeaveHint() {
        // HOME is a deliberate exit, not a wrist-off transition.
        userLeaving=true;
        if (!suppressDiscoveryForFixture) ScaleService.pauseUi(this,false);
        if (!session.isRecording() && grinder!=null) {
            main.removeCallbacks(releaseIdleGrinder);
            grinderRequested=false; grinderToastArmed=false; grinder.close();
        }
        super.onUserLeaveHint();
    }
    private String[] scalePermissions() {
        return Build.VERSION.SDK_INT<=30 ? new String[]{Manifest.permission.ACCESS_FINE_LOCATION}
            : new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT};
    }
    private boolean scalePermissionGranted() {
        for(String p:scalePermissions()) if(checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }
    private String scaleUnavailable() {
        if (!scalePermissionGranted()) return "未授权蓝牙";
        if (Build.VERSION.SDK_INT<=30) {
            android.location.LocationManager location=getSystemService(android.location.LocationManager.class);
            if(location==null || !location.isLocationEnabled()) return "请开启系统定位";
        }
        android.bluetooth.BluetoothManager manager=getSystemService(android.bluetooth.BluetoothManager.class);
        android.bluetooth.BluetoothAdapter adapter=manager==null?null:manager.getAdapter();
        return adapter!=null && adapter.isEnabled()?null:"请开启手表蓝牙";
    }
    private void autoConnectScale() {
        long now=SystemClock.elapsedRealtime();
        if (suppressDiscoveryForFixture || session.isTimerOnly() || connectPermissionPending || now<connectCheckAt) return;
        connectCheckAt=now+900;
        if (now>=launchPendingUntil && ScaleService.retry.ready(now,foreground,true,ScaleService.active)
            && scaleUnavailable()==null) startScaleAttempt(now,false);
    }
    private void requestConnect() {
        if (!foreground || suppressDiscoveryForFixture || session.isTimerOnly() || freshScale() || connectPermissionPending
            || SystemClock.elapsedRealtime()<launchPendingUntil) return;
        ScaleService.retry.retryNow();
        if (!scalePermissionGranted()) {
            connectPermissionPending=true;
            requestPermissions(scalePermissions(),41);
            return;
        }
        String unavailable=scaleUnavailable();
        if(unavailable!=null) { Toast.makeText(this,unavailable,Toast.LENGTH_SHORT).show(); return; }
        boolean wasActive=ScaleService.active;
        ScaleService.restartStaleLink();
        if (wasActive && !ScaleService.active) {
            ScaleService.retry.retryNow();
            connectCheckAt=SystemClock.elapsedRealtime()+300;
        } else if (!ScaleService.active) startScaleAttempt(SystemClock.elapsedRealtime(),true);
    }
    private void startScaleAttempt(long now,boolean manual) {
        launchPendingUntil=now+1000;
        ScaleService.retry.started(now);
        try { startForegroundService(new Intent(this,ScaleService.class).putExtra(ScaleService.MANUAL,manual)); }
        catch(IllegalStateException | SecurityException unavailable) { android.util.Log.w(ScaleService.TAG,"BLE service start denied"); }
    }
    @Override public void onRequestPermissionsResult(int n,String[] p,int[] g) {
        super.onRequestPermissionsResult(n,p,g);
        if(n==42) {
            if(Mt80Radio.hasPermissions(this)) connectSelectedGrinder(true);
            else toast("未授权，未连接 MT80");
            return;
        }
        if (n!=41) return;
        connectPermissionPending=false;
        if (g.length==0) return;
        for (int r:g) if (r!=PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this,"未授权，未连接咖啡秤",Toast.LENGTH_LONG).show(); return;
        }
        requestConnect();
    }
    private void update() {
        if (livePage!=session.isRecording()) { showDashboard(); return; }
        ScaleService.Snapshot s=ScaleService.snapshot;
        long now=SystemClock.elapsedRealtime();
        boolean fresh=freshScale();
        button.setReady(livePage || fresh);
        if (session.isTimerOnly()) {
            set(timer,Telemetry.timer((int)session.elapsedMs(now)));
            set(detail,localMessage);
            set(button,"结束");
        } else if (livePage) {
            set(state,fresh?"重量 · g  /  秤 "+s.reading.battery+"%":"秤断开或读数中断");
            state.setClickable(!fresh);
            String stateDescription=fresh?"实时称重，单位克，秤电量 "+s.reading.battery+"%":"秤断开或读数中断，点击重连咖啡秤";
            if(!android.text.TextUtils.equals(stateDescription,state.getContentDescription())) state.setContentDescription(stateDescription);
            state.setTextColor(fresh ? WatchPalette.GREEN : INK);
            double net=fresh ? session.netG(s.reading.grams) : 0;
            set(weight,fresh ? String.format(Locale.ROOT,"%.1f",net) : "—");
            set(flow,fresh ? String.format(Locale.ROOT,"%.1f",s.reading.flow) : "—");
            double waterPerGram=fresh && net>0 ? net/session.doseG() : 0;
            set(ratio,waterPerGram>0 ? String.format(Locale.ROOT,"1:%.1f",waterPerGram) : "—");
            dashboard.setWaterRatio(waterPerGram);
            String clock=Telemetry.timer((int)Math.min(Integer.MAX_VALUE,session.elapsedMs(now)));
            set(timer,clock);
            String timerDescription="计时 "+clock;
            if(!android.text.TextUtils.equals(timerDescription,timer.getContentDescription())) timer.setContentDescription(timerDescription);
            set(detail,sampleWriteFailed?"草稿写入异常":localMessage);
            chart.setVisibility(detail.getText().length()==0 && s.curve.length>1 ? View.VISIBLE : View.INVISIBLE);
            if (chart.points!=s.curve) { chart.points=s.curve; chart.invalidate(); }
            set(button,"结束");
        } else {
            String beanTitle=skipBean?NO_BEAN:chosen==null?"选豆":chosen.optString("name");
            set(beanLabel,beanTitle);
            beanLabel.setContentDescription(hasBeanChoice()?"咖啡豆，"+beanTitle+"，点击更换":"选豆");
            set(dripperLabel,"滤杯 · "+dripper);
            refreshGrinderRow();
            set(recipeLabel,doseLabel()+"   /   "+temperature+" ℃");
            String cloud=WatchCloud.get(this).message();
            String feedback=draftUnreadable ? "本地草稿无法读取" : localMessage.isEmpty() ? cloud : localMessage;
            if(!seenFeedback.equals(feedback)) { seenFeedback=feedback; feedbackUntil=now+4500; }
            if(!draftUnreadable && now>=feedbackUntil) feedback="";
            set(detail,feedback);
            detail.setVisibility(feedback.isEmpty()?View.INVISIBLE:View.VISIBLE);
            dashboard.setRowBottom(recipeLabel,feedback.isEmpty()?186:173);
            boolean taring=ScaleService.tarePending();
            button.setReady(fresh && !taring);
            button.setEnabled(!taring);
            set(button,interruptedDraft ? "处理草稿" : draftUnreadable ? "检查草稿" : fresh ? (hasBeanChoice()?"开始":"选豆") : ScaleService.active ? "连接中" : "连秤");
            String description="连秤".contentEquals(button.getText())?"连接咖啡秤":button.getText().toString();
            if(!description.contentEquals(button.getContentDescription()==null?"":button.getContentDescription())) button.setContentDescription(description);
            boolean canTare=fresh && (suppressDiscoveryForFixture || ScaleService.canTare(this));
            tareButton.setReady(canTare);
            tareButton.setEnabled(canTare);
            set(tareButton,taring?"去皮中":"去皮");
            tareButton.setTextColor(canTare?WatchPalette.ON_PRIMARY:taring?SUB:0xffaaaaaa);
        }
    }
    private final class ArcButton extends TextView {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path shape=new Path();
        private final int side;
        private boolean ready;

        void setReady(boolean value) {
            if(ready!=value) { ready=value; invalidate(); }
        }

        ArcButton() { this(0); }
        ArcButton(int side) {
            super(MainActivity.this);
            this.side=side;
            setTag("arc-action");
            setGravity(Gravity.CENTER); setSingleLine(true); setHorizontallyScrolling(false); setIncludeFontPadding(false);
            setTypeface(Typeface.create("sans-serif",Typeface.BOLD)); setTextColor(WatchPalette.ON_PRIMARY);
            setFocusable(true);
            // The concave annular strip is replaced by a broad top edge and softened sides.
            shape.moveTo(22,16);
            if(side==0) {
                shape.lineTo(131,16);
                shape.cubicTo(144,16,149,24,142,34);
                shape.cubicTo(127,48,101,56,76.5f,56);
                shape.cubicTo(52,56,26,48,11,34);
                shape.cubicTo(4,24,9,16,22,16);
            } else {
                shape.lineTo(69,16);
                shape.cubicTo(73,16,75,18,75,22);
                shape.lineTo(75,48.5f);
                shape.cubicTo(75,53,73,56,68.5f,55.5f);
                shape.cubicTo(49,54.5f,26,47,12.5f,35);
                shape.cubicTo(6.5f,29.5f,6,24.5f,10,20);
                shape.cubicTo(13,17.5f,17,16,22,16);
            }
            shape.close();
            setBackground(new android.graphics.drawable.Drawable() {
                @Override public void draw(Canvas c) {
                    Rect b=getBounds();
                    int frame=c.save(); c.translate(b.left,b.top); c.scale(b.width()/(side==0?153f:75f),b.height()/57f);
                    if(side>0) { c.translate(75,0); c.scale(-1,1); }
                    paint.setColor(side>0?(ready?0xff414141:WatchPalette.PANEL):ready?WatchPalette.PRIMARY:WatchPalette.OUTLINE); c.drawPath(shape,paint);
                    if(isPressed() || isFocused()) { paint.setColor(WatchPalette.PRIMARY_RIPPLE); c.drawPath(shape,paint); }
                    c.restoreToCount(frame);
                }
                @Override public void setAlpha(int a) { }
                @Override public void setColorFilter(ColorFilter filter) { }
                @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
            });
        }
        @Override public CharSequence getAccessibilityClassName() { return "android.widget.Button"; }
        @Override protected void onMeasure(int w,int h) {
            int top=Math.round(MeasureSpec.getSize(h)*(side==0?.25f:.20f));
            int inset=side==0?0:Math.round(MeasureSpec.getSize(w)*.19f);
            int left=side<0?inset:0, right=side>0?inset:0;
            if(getPaddingTop()!=top || getPaddingLeft()!=left || getPaddingRight()!=right) setPadding(left,top,right,0);
            super.onMeasure(w,h);
        }
        @Override protected void drawableStateChanged() { super.drawableStateChanged(); invalidate(); }
        private boolean endControl, holding;
        private long endAt;
        private final Runnable finishHold=()->{
            if(!holding) return;
            cancelEndHold();
            if(this==button && foreground && dashboardVisible && isShown() && isEnabled() && session.isRecording()) requestEnd();
        };
        private void cancelEndHold() {
            if(!holding) return;
            holding=false;
            main.removeCallbacks(finishHold);
            setPressed(false);
        }
        @Override protected void onDetachedFromWindow() {
            cancelEndHold();
            super.onDetachedFromWindow();
        }
        @Override public void onWindowFocusChanged(boolean focused) {
            if(!focused) cancelEndHold();
            super.onWindowFocusChanged(focused);
        }
        private boolean inArc(MotionEvent e) {
            double x=(side>0?78:0)+e.getX()*(side==0?153:75)/getWidth()-76.5,y=e.getY()*57/getHeight();
            return y>=14 && Math.abs(x)<=71 && Math.hypot(x,y+54.5)<=113;
        }
        private boolean handleEnd(MotionEvent e) {
            int action=e.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN) {
                cancelEndHold();
                if(!inArc(e)) return false;
                holding=true;
                setPressed(true);
                endAt=e.getEventTime()+500L;
                main.postAtTime(finishHold,endAt);
            } else if(action==MotionEvent.ACTION_UP && inArc(e) && e.getEventTime()>=endAt) {
                finishHold.run();
            } else if(action!=MotionEvent.ACTION_MOVE || !inArc(e)) cancelEndHold();
            return true;
        }
        @Override public boolean onTouchEvent(MotionEvent e) {
            if(endControl && isEnabled()) return handleEnd(e);
            if(!isEnabled()) return false;
            if (e.getActionMasked()==MotionEvent.ACTION_DOWN || e.getActionMasked()==MotionEvent.ACTION_UP) {
                if (!inArc(e)) {
                    if (e.getActionMasked()==MotionEvent.ACTION_DOWN) return false;
                    MotionEvent cancel=MotionEvent.obtain(e); cancel.setAction(MotionEvent.ACTION_CANCEL);
                    try { return super.onTouchEvent(cancel); } finally { cancel.recycle(); }
                }
            }
            return super.onTouchEvent(e);
        }

    }
    private static void set(TextView t,String s) { if (!s.contentEquals(t.getText())) t.setText(s); }
    private final class MenuButton extends View {
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        MenuButton() { super(MainActivity.this); setFocusable(true); }
        @Override public CharSequence getAccessibilityClassName() { return "android.widget.Button"; }
        @Override protected void onDraw(Canvas canvas) {
            float x=getWidth()/2f, y=getHeight()/2f, scale=getHeight()/25f;
            paint.setColor(WatchPalette.PANEL);
            canvas.drawCircle(x,y,11.5f*scale,paint);
            paint.setColor(SUB);
            for(int dot=-1;dot<=1;dot++) canvas.drawCircle(x+dot*4.5f*scale,y,1.05f*scale,paint);
        }
    }
    private final class RoundLayout extends ViewGroup {
        private final Paint dialPaint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF dial=new RectF(13,13,220,220);
        private final boolean live;
        private int ratioArc;
        void setWaterRatio(double value) {
            int sweep=ratioSweep(value);
            if(sweep!=ratioArc) { ratioArc=sweep; invalidate(); }
        }
        RoundLayout(boolean live) {
            super(MainActivity.this);
            this.live=live;
            setWillNotDraw(false);

        }
        private final java.util.ArrayList<int[]> rects=new java.util.ArrayList<>();
        void place(View v,int x1,int y1,int x2,int y2,int text) {
            rects.add(new int[]{x1,y1,x2,y2,text}); addView(v);
        }
        void setRowBottom(View v,int bottom) {
            int[] rect=rects.get(indexOfChild(v));
            if(rect[3]==bottom) return;
            rect[3]=bottom;
            requestLayout();
        }
        @Override protected void onMeasure(int ws,int hs) {
            int w=MeasureSpec.getSize(ws),h=MeasureSpec.getSize(hs);
            setMeasuredDimension(w,h);
            float scale=Math.min(w,h)/233f;
            for(int i=0;i<getChildCount();i++) {
                int[] r=rects.get(i); View child=getChildAt(i);
                if(child instanceof TextView) ((TextView)child).setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,r[4]*scale);
                child.measure(MeasureSpec.makeMeasureSpec(Math.round((r[2]-r[0])*scale),MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(Math.round((r[3]-r[1])*scale),MeasureSpec.EXACTLY));
            }
        }
        @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
            int w=r-l,h=b-t; float size=Math.min(w,h),scale=size/233f,ox=(w-size)/2,oy=(h-size)/2;
            for(int i=0;i<getChildCount();i++) {
                int[] p=rects.get(i); View child=getChildAt(i);
                int x=Math.round(ox+p[0]*scale),y=Math.round(oy+p[1]*scale);
                child.layout(x,y,x+child.getMeasuredWidth(),y+child.getMeasuredHeight());
            }
        }
        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            float size=Math.min(getWidth(),getHeight()),s=size/233f,ox=(getWidth()-size)/2,oy=(getHeight()-size)/2;
            int save=c.save(); c.translate(ox,oy); c.scale(s,s);
            if (!live) { c.restoreToCount(save); return; }
            dialPaint.setStyle(Paint.Style.STROKE);
            dialPaint.setStrokeCap(Paint.Cap.ROUND);
            dialPaint.setStrokeWidth(3f);
            dialPaint.setColor(WatchPalette.OUTLINE);
            c.drawArc(dial,180,180,false,dialPaint);
            if(ratioArc>0) {
                dialPaint.setColor(WatchPalette.GREEN);
                c.drawArc(dial,180,ratioArc,false,dialPaint);
            }
            c.restoreToCount(save);
        }
    }
    static int ratioSweep(double value) {
        return Double.isFinite(value) && value>0 ? (int)Math.round(9*Math.min(20,value)) : 0;
    }
    private final class Chart extends View {
        float[] points=new float[0];
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path path=new Path();
        Chart() { super(MainActivity.this); }
        @Override protected void onDraw(Canvas c) {
            float w=getWidth(),h=getHeight();
            if(points.length<2) return;
            float lo=0,hi=1;
            for(float point:points) if (Float.isFinite(point)) {lo=Math.min(lo,point);hi=Math.max(hi,point);}
            path.reset();
            boolean drawing=false;
            for(int i=0;i<points.length;i++) {
                if (!Float.isFinite(points[i])) { drawing=false; continue; }
                float x=1+(w-2)*i/Math.max(12,points.length-1), y=h-2-(h-4)*(points[i]-lo)/(hi-lo);
                if(!drawing)path.moveTo(x,y);else path.lineTo(x,y);
                drawing=true;
            }
            paint.setColor(WatchPalette.TEAL); paint.setStrokeWidth(Math.max(1f,w/110)); paint.setStrokeCap(Paint.Cap.ROUND); paint.setStyle(Paint.Style.STROKE);
            c.drawPath(path,paint); paint.setStyle(Paint.Style.FILL);
        }
    }
}