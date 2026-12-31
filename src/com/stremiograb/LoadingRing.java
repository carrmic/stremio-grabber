package com.stremiograb;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.CornerPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.SweepGradient;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/**
 * A ring that spins around a play symbol while a stream loads. It runs off the clock rather than
 * Android's animations, which stand still if they are turned off in the developer options.
 */
public final class LoadingRing extends View {
    private static final int TURN_MS = 1300;
    private static final int RIPPLE_MS = 3000;
    private static final int BLEND_MS = 500;
    private static final float ARC = 280;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path play = new Path();
    private final Matrix turn = new Matrix();
    private SweepGradient tail;
    private CornerPathEffect rounded;
    private int tailColor;
    private int from, to; // blends from one color to the other
    private long blendStart;
    private boolean stopped;

    public LoadingRing(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        from = to = ctx.getColor(R.color.accent);
    }

    void setColor(int color) {
        if (color == to) return;
        from = colorNow();
        to = color;
        blendStart = SystemClock.uptimeMillis();
        invalidate();
    }

    /** Stands still, with an exclamation mark. */
    void stop() {
        stopped = true;
        invalidate();
    }

    private int colorNow() {
        float t = Math.min(1, (SystemClock.uptimeMillis() - blendStart) / (float) BLEND_MS);
        int c = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int a = from >>> shift & 0xFF, b = to >>> shift & 0xFF;
            c |= Math.round(a + (b - a) * t) << shift;
        }
        return c;
    }

    private static int withAlpha(int color, float alpha) {
        return color & 0xFFFFFF | Math.round(255 * alpha) << 24;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        float cx = getWidth() / 2f, cy = getHeight() / 2f;
        float edge = Math.min(cx, cy);
        float r = edge * 0.62f, width = edge * 0.075f;
        int color = colorNow();

        paint.setStyle(Paint.Style.STROKE);
        if (!stopped) {
            paint.setStrokeWidth(width * 0.4f);
            for (int i = 0; i < 2; i++) {
                float t = (now % RIPPLE_MS) / (float) RIPPLE_MS + i * 0.5f;
                if (t >= 1) t -= 1;
                paint.setColor(withAlpha(color, 0.45f * (1 - t) * (1 - t)));
                canvas.drawCircle(cx, cy, r + (edge - r - width) * t, paint);
            }
        }

        paint.setStrokeWidth(width);
        paint.setColor(stopped ? color : withAlpha(color, 0.16f));
        canvas.drawCircle(cx, cy, r, paint);

        if (stopped) {
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(width * 1.3f);
            canvas.drawLine(cx, cy - r * 0.42f, cx, cy + r * 0.12f, paint);
            canvas.drawPoint(cx, cy + r * 0.44f, paint);
            paint.setStrokeCap(Paint.Cap.BUTT);
            if (color != to) postInvalidateOnAnimation();
            return;
        }

        float angle = now % TURN_MS * 360f / TURN_MS;
        if (tail == null || tailColor != color) {
            tail = new SweepGradient(0, 0, new int[]{withAlpha(color, 0), color, color},
                    new float[]{0, ARC / 360, 1});
            tailColor = color;
        }
        turn.setRotate(angle);
        turn.postTranslate(cx, cy);
        tail.setLocalMatrix(turn);
        paint.setColor(0xFFFFFFFF);
        paint.setShader(tail);
        // Starts a little late, as the color of the head would show where the two ends meet.
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, angle + 3, ARC - 3, false, paint);
        paint.setShader(null);
        double head = Math.toRadians(angle + ARC);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawCircle(cx + r * (float) Math.cos(head), cy + r * (float) Math.sin(head),
                width / 2, paint);

        // Breathes slowly. Its middle is a little right of the center, where a triangle looks centered.
        float size = r * (0.40f + 0.03f * (float) Math.sin(now / 420.0));
        play.rewind();
        play.moveTo(cx - size * 0.72f, cy - size);
        play.lineTo(cx + size * 1.08f, cy);
        play.lineTo(cx - size * 0.72f, cy + size);
        play.close();
        paint.setColor(0xFFF5F7FA);
        if (rounded == null) rounded = new CornerPathEffect(edge * 0.07f);
        paint.setPathEffect(rounded);
        canvas.drawPath(play, paint);
        paint.setPathEffect(null);

        postInvalidateOnAnimation();
    }
}
