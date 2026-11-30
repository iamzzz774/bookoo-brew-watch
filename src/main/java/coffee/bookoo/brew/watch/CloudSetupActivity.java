package coffee.bookoo.brew.watch;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** One-time setup on the watch; no account data is received from the phone app. */
public final class CloudSetupActivity extends Activity {
    private static final int IMPORT=42, MAX_FILE=8192;
    private EditText url,key,user;
    private TextView status;
    private CloudClient.Config original;
    private Button save,refresh;
    private SwipeBack swipeBack;
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        swipeBack=new SwipeBack(this);
        // Don't let cloud credentials enter screenshots, recents or autofill.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        WatchForm f=new WatchForm(this,"云连接");

        url=field(f,"Supabase HTTPS 地址",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI,512);
        key=field(f,"公开 API Key",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD,4096);
        user=field(f,"用户 ID",InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,128);
        user.setText("default_user");
        status=f.status();
        f.button("导入连接配置",this::openImport);
        save=f.primary("保存连接",this::save);
        refresh=f.button("更新手冲豆单",()->{
            WatchCloud cloud=WatchCloud.get(this);
            if (cloud.busy()) { WatchForm.status(status,"同步中"); return; }
            WatchForm.status(status,"更新中…"); refresh.setEnabled(false);
            cloud.refresh(()->{ if(!isFinishing()) { refresh.setEnabled(true); WatchForm.status(status,cloud.message()); } });
        });
        f.button("返回",this::finish);
        f.show();
        try {
            original=CloudSettings.load(this);
            if (original!=null) {
                url.setText(original.url); user.setText(original.userId);
                key.setHint("已保存，留空保留");
            }
        } catch(Exception invalid) { WatchForm.status(status,"连接设置无法读取"); }
    }
    private EditText field(WatchForm f,String hint,int type,int max) {
        EditText box=new EditText(this);
        box.setTextSize(12); box.setHint(hint); box.setHintTextColor(WatchForm.SUB); box.setTextColor(WatchForm.TEXT);
        box.setInputType(type); box.setSingleLine(); box.setFilters(new InputFilter[]{new InputFilter.LengthFilter(max)});
        box.setBackground(WearChrome.surface(WatchPalette.PANEL,f.dp(17)));
        box.setPadding(f.dp(13),f.dp(9),f.dp(13),f.dp(9)); box.setMinHeight(f.dp(46));
        box.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        box.setSaveEnabled(false);
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.bottomMargin=f.dp(5); f.column.addView(box,params);
        return box;
    }
    private void save() {
        if (WatchCloud.get(this).busy()) { WatchForm.status(status,"同步中"); return; }
        String endpoint=url.getText().toString().trim(), uid=user.getText().toString().trim();
        String apiKey=key.getText().toString().trim();
        if (apiKey.isEmpty() && original!=null && endpoint.equals(original.url) && uid.equals(original.userId)) apiKey=original.key;
        try {
            CloudClient.Config cfg=new CloudClient.Config(endpoint,apiKey,uid);
            CloudSettings.save(this,cfg);
            original=cfg; url.setText(cfg.url); user.setText(cfg.userId);
            key.setText(""); key.setHint("已保存，留空保留");
            WatchForm.status(status,"已保存");
        } catch(Exception bad) { WatchForm.status(status,"连接配置无效"); }
    }
    private void openImport() {
        try {
            Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            startActivityForResult(i,IMPORT);
        } catch(ActivityNotFoundException noPicker) { WatchForm.status(status,"无法打开文件选择"); }
    }
    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if (code!=IMPORT || result!=RESULT_OK || data==null || data.getData()==null) return;
        try (InputStream in=getContentResolver().openInputStream(data.getData())) {
            if (in==null) throw new IllegalArgumentException();
            byte[] buf=new byte[1024]; int n;
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();
            while ((n=in.read(buf))!=-1) {
                if (bytes.size()+n>MAX_FILE) throw new IllegalArgumentException();
                bytes.write(buf,0,n);
            }
            JSONObject cfg=new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));
            CloudClient.Config imported=new CloudClient.Config(cfg.getString("url"),cfg.getString("anonKey"),cfg.optString("userId","default_user"));
            url.setText(imported.url); key.setText(imported.key); user.setText(imported.userId);
            WatchForm.status(status,"已读取 · 尚未保存");
        } catch(Exception bad) { WatchForm.status(status,"配置文件无效"); }
    }
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        if (swipeBack!=null && swipeBack.accepts(event)) {
            android.view.MotionEvent cancel=SwipeBack.cancel(event);
            try { super.dispatchTouchEvent(cancel); } finally { cancel.recycle(); }
            finish();
            return true;
        }
        return super.dispatchTouchEvent(event);
    }
    @Override protected void onResume() { super.onResume(); WatchForm.keepAwake(this,true); }
    @Override protected void onPause() { if(swipeBack!=null)swipeBack.reset(); WatchForm.keepAwake(this,false); super.onPause(); }
}
