package dev.autobridge.vrsample;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/** A dot that keeps moving (to see frames) and one under each finger (to see touch). */
public class TrailView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] points = new float[0];

    public TrailView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int action = e.getActionMasked();
        boolean up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        points = new float[up ? 0 : e.getPointerCount() * 2];
        for (int i = 0; i < points.length / 2; i++) {
            points[i * 2] = e.getX(i);
            points[i * 2 + 1] = e.getY(i);
        }
        return true;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(0xFF203040);
        paint.setColor(0xFF80CBC4);
        float x = (System.nanoTime() / 1_000_000L % 2000) / 2000f * getWidth();
        canvas.drawCircle(x, 24, 16, paint);
        paint.setColor(0xFFFFB300);
        for (int i = 0; i + 1 < points.length; i += 2) canvas.drawCircle(points[i], points[i + 1], 40, paint);
        postInvalidateOnAnimation();
    }
}
