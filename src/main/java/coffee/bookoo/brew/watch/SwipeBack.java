package coffee.bookoo.brew.watch;

import android.content.Context;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

/** Recognizes a single right swipe without capturing taps or vertical ScrollView movement. */
final class SwipeBack {
    private final float distance, slop;
    private float x, y;
    private boolean tracking;

    SwipeBack(Context context) {
        slop=ViewConfiguration.get(context).getScaledTouchSlop();
        distance=56*context.getResources().getDisplayMetrics().density;
    }
    void reset() { tracking=false; }
    boolean accepts(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                x=event.getX(); y=event.getY(); tracking=true;
                break;
            case MotionEvent.ACTION_MOVE:
                if (tracking) {
                    float dx=event.getX()-x, dy=Math.abs(event.getY()-y);
                    if (dx < -slop || (dy>slop && dy>dx)) reset();
                }
                break;
            case MotionEvent.ACTION_UP:
                boolean back=tracking && event.getX()-x>=distance &&
                    Math.abs(event.getY()-y)<(event.getX()-x)*0.48f;
                reset();
                return back;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                reset();
                break;
            default:
                break;
        }
        return false;
    }
    static MotionEvent cancel(MotionEvent original) {
        MotionEvent event=MotionEvent.obtain(original);
        event.setAction(MotionEvent.ACTION_CANCEL);
        return event;
    }
}
