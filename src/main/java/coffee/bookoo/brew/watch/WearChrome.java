package coffee.bookoo.brew.watch;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;

/** Wear-inspired native View styling, without a Wear OS runtime dependency. */
final class WearChrome {
    private WearChrome() {}
    static Drawable surface(int color,float radius) {
        GradientDrawable fill=new GradientDrawable(); fill.setColor(color); fill.setCornerRadius(radius);
        return new RippleDrawable(ColorStateList.valueOf(WatchPalette.RIPPLE),fill,null);
    }
    static Drawable glyph(String id,int color,int side) {
        Drawable drawable=new Drawable() {
            private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Path path=new Path();
            @Override public void draw(Canvas canvas) {
                Rect b=getBounds(); int saved=canvas.save();
                canvas.translate(b.left,b.top); canvas.scale(b.width()/24f,b.height()/24f);
                paint.setColor(color); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1.7f);
                paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND); path.reset();
                switch(id) {
                    case "bean":
                        canvas.rotate(39,12,12); canvas.drawOval(6.5f,3.5f,17.5f,20.5f,paint);
                        path.moveTo(12.7f,4); path.cubicTo(9,8,15,12,11.4f,20); break;
                    case "filter":
                        path.moveTo(4,6); path.lineTo(20,6); path.lineTo(15,15); path.lineTo(9,15); path.close();
                        path.moveTo(7,18); path.lineTo(17,18); break;
                    case "grinder":
                        canvas.drawRoundRect(5,3,19,8,1.5f,1.5f,paint);
                        canvas.drawRoundRect(7,8,17,20,2,2,paint);
                        path.moveTo(10,12); path.lineTo(14,12); path.moveTo(10,17); path.lineTo(14,17); break;
                    case "selected":
                        path.moveTo(5.5f,12); path.lineTo(10,16.5f); path.lineTo(18.5f,8); break;
                    case "next":
                        path.moveTo(9.5f,7); path.lineTo(14,12); path.lineTo(9.5f,17); break;
                    case "menu":
                        paint.setStyle(Paint.Style.FILL);
                        for(int i=0;i<3;i++) canvas.drawCircle(7+i*5,12,1.55f,paint); break;
                }
                canvas.drawPath(path,paint); canvas.restoreToCount(saved);
            }
            @Override public void setAlpha(int alpha) {}
            @Override public void setColorFilter(ColorFilter filter) {}
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
        drawable.setBounds(0,0,side,side); return drawable;
    }
}
