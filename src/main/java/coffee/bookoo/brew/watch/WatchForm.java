package coffee.bookoo.brew.watch;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** The scrollable pages, unlike the live dashboard, can fit long bean names. */
final class WatchForm {
    static final int BG=WatchPalette.BG, TEXT=WatchPalette.TEXT, SUB=WatchPalette.SUB;
    final Activity owner;
    final ScrollView root;
    final LinearLayout column;
    private Button previous;
    private boolean previousFirst,previousSelected;
    private boolean dialogMode;
    WatchForm(Activity a,String title) {
        owner=a;
        root=new ScrollView(a);
        root.setBackgroundColor(BG);
        root.setFillViewport(true);
        root.setVerticalScrollBarEnabled(true);
        root.setScrollbarFadingEnabled(true);
        GradientDrawable indicator=new GradientDrawable(); indicator.setColor(WatchPalette.OUTLINE);
        indicator.setCornerRadius(dp(3)); indicator.setSize(dp(3),dp(24)); root.setVerticalScrollbarThumbDrawable(indicator);
        column=new LinearLayout(a);
        column.setOrientation(LinearLayout.VERTICAL);
        int diameter=Math.min(a.getResources().getDisplayMetrics().widthPixels,a.getResources().getDisplayMetrics().heightPixels);
        int side=Math.round(diameter*.12f);
        column.setPadding(side,Math.round(diameter*.115f),side,Math.round(diameter*.23f));
        column.setClipToPadding(false);
        root.addView(column,new ScrollView.LayoutParams(-1,-2));
        TextView header=label(title,19,TEXT,true);
        header.setPadding(dp(9),0,dp(9),dp(12));
    }
    int dp(int value) { return Math.round(value*owner.getResources().getDisplayMetrics().density); }
    TextView label(String text,int size,int color,boolean bold) {
        TextView v=new TextView(owner); v.setText(text); v.setTextColor(color); v.setTextSize(size);
        v.setGravity(Gravity.CENTER); v.setPadding(0,dp(3),0,dp(7)); v.setIncludeFontPadding(false);
        if (bold) v.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        column.addView(v,new LinearLayout.LayoutParams(-1,-2));
        return v;
    }
    Button button(String text,Runnable onClick) {
        return action(text,onClick,false);
    }
    Button primary(String text,Runnable onClick) {
        return action(text,onClick,true);
    }
    private Button action(String text,Runnable onClick,boolean primary) {
        Button b=new Button(owner);
        boolean selected=!dialogMode && text.startsWith("✓ ");
        String title=selected?text.substring(2):text;
        int split=title.indexOf('\n');
        if(!dialogMode && split>0) {
            android.text.SpannableString lines=new android.text.SpannableString(title);
            lines.setSpan(new android.text.style.RelativeSizeSpan(.8f),split+1,title.length(),0);
            lines.setSpan(new android.text.style.ForegroundColorSpan(SUB),split+1,title.length(),0);
            b.setText(lines);
        } else b.setText(title);
        b.setAllCaps(false); b.setTextSize(dialogMode?14:15); b.setTextColor(primary?WatchPalette.ON_PRIMARY:TEXT);
        b.setIncludeFontPadding(false); b.setStateListAnimator(null); b.setLetterSpacing(0);
        b.setMinHeight(dp(dialogMode?42:48)); b.setMinimumHeight(dp(dialogMode?42:48));
        b.setPadding(dp(dialogMode?8:15),dp(8),dp(dialogMode?8:12),dp(8));
        b.setGravity(dialogMode?Gravity.CENTER:Gravity.START|Gravity.CENTER_VERTICAL);
        if(!dialogMode && !primary) {
            b.setCompoundDrawablesRelative(null,null,WearChrome.glyph(selected?"selected":"next",selected?WatchPalette.GREEN:SUB,dp(18)),null);
            b.setCompoundDrawablePadding(dp(5));
        }
        if(selected) { b.setContentDescription(title+"，已选中"); b.setSelected(true); }
        if(dialogMode || primary) b.setBackground(WearChrome.surface(primary?WatchPalette.PRIMARY:WatchPalette.BG,dp(24)));
        else {
            b.setBackground(grouped(previous==null,true,selected));
            if(previous!=null) previous.setBackground(grouped(previousFirst,false,previousSelected));
            previousFirst=previous==null; previousSelected=selected; previous=b;
        }
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-1,-2);
        params.bottomMargin=dp(dialogMode?4:3);
        column.addView(b,params); b.setOnClickListener(v->onClick.run()); return b;
    }
    private android.graphics.drawable.Drawable grouped(boolean first,boolean last,boolean selected) {
        GradientDrawable fill=new GradientDrawable();
        fill.setColor(selected?WatchPalette.PRIMARY:WatchPalette.PANEL);
        float a=dp(first?23:9), b=dp(last?23:9);
        fill.setCornerRadii(new float[]{a,a,a,a,b,b,b,b});
        return new RippleDrawable(ColorStateList.valueOf(WatchPalette.RIPPLE),fill,null);
    }
    void show() { owner.setContentView(root); }
    TextView status() {
        TextView v=label("",11,SUB,false);
        v.setVisibility(android.view.View.GONE);
        return v;
    }
    static void status(TextView view,String text) {
        view.setText(text);
        view.setVisibility(text.isEmpty()?android.view.View.GONE:android.view.View.VISIBLE);
    }
    static Dialog prompt(Activity a,String title,String[] actions,Runnable... callbacks) {
        Dialog dialog=new Dialog(a) {
            final SwipeBack back=new SwipeBack(a);
            @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
                if (back.accepts(event)) {
                    android.view.MotionEvent cancel=SwipeBack.cancel(event);
                    try { super.dispatchTouchEvent(cancel); } finally { cancel.recycle(); }
                    cancel();
                    return true;
                }
                return super.dispatchTouchEvent(event);
            }
        };
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        WatchForm f=new WatchForm(a,title);
        f.dialogMode=true;
        GradientDrawable bg=new GradientDrawable(); bg.setColor(WatchPalette.PANEL); bg.setCornerRadius(f.dp(22));
        f.root.setBackground(bg);
        f.root.setVerticalScrollBarEnabled(false);
        f.column.setPadding(f.dp(10),f.dp(12),f.dp(10),f.dp(6));
        for(int i=0;i<actions.length;i++) {
            Runnable callback=callbacks[i];
            f.action(actions[i],()->{dialog.dismiss(); if(callback!=null) callback.run();},i==0);
        }
        dialog.setContentView(f.root);
        dialog.setCanceledOnTouchOutside(false);
        android.view.Window window=dialog.getWindow();
        window.setBackgroundDrawableResource(android.R.color.transparent);
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        return dialog;
    }
    static void showPrompt(Activity a,Dialog dialog) {
        dialog.show();
        int width=Math.min(a.getResources().getDisplayMetrics().widthPixels,a.getResources().getDisplayMetrics().heightPixels);
        dialog.getWindow().setLayout(Math.round(width*0.66f), WindowManager.LayoutParams.WRAP_CONTENT);
    }
    static void keepAwake(Activity a,boolean keep) {
        if (keep) a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else a.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
}
