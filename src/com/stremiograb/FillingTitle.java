package com.stremiograb;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.text.Layout;
import android.util.AttributeSet;
import android.widget.TextView;

/**
 * A title that fills with color from left to right as a stream loads. Like LoadingRing, it runs
 * off the clock rather than Android's animations.
 */
public final class FillingTitle extends TextView {
    private static final float EDGE = 0.03f; // how soft the front of the color is
    private static final float CATCH_UP_MS = 350;
    static final int FINISH_MS = 450;

    private final int left, right;
    private float target, shown;
    private long lastDrawn;
    private float finishFrom;
    private long finishStart; // 0 until it is told to finish

    public FillingTitle(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        left = ctx.getColor(R.color.fill_start);
        right = ctx.getColor(R.color.fill_end);
    }

    /** From 0 to 1. It moves there smoothly. */
    void fillTo(float part) {
        if (finishStart != 0 || part == target) return;
        target = part;
        lastDrawn = SystemClock.uptimeMillis();
        invalidate();
    }

    /** Fills up the rest, within FINISH_MS. */
    void finish() {
        if (finishStart != 0) return;
        finishFrom = shown;
        finishStart = SystemClock.uptimeMillis();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        long now = SystemClock.uptimeMillis();
        boolean moving;
        if (finishStart != 0) {
            float t = Math.min(1, (now - finishStart) / (float) FINISH_MS);
            shown = finishFrom + (1 - finishFrom) * t * (2 - t);
            moving = t < 1;
        } else {
            shown += (target - shown) * (1 - (float) Math.exp((lastDrawn - now) / CATCH_UP_MS));
            moving = Math.abs(target - shown) > 0.002f;
            if (!moving) shown = target;
        }
        lastDrawn = now;
        drawLines(canvas);
        if (moving) postInvalidateOnAnimation();
    }

    /** Fills one line after the other, as they are read. */
    private void drawLines(Canvas canvas) {
        Layout lines = getLayout();
        int count = lines == null ? 0 : lines.getLineCount();
        float total = 0;
        for (int i = 0; i < count; i++) total += lines.getLineWidth(i);
        float before = 0;
        for (int i = 0; i < count; i++) {
            float width = lines.getLineWidth(i);
            if (width <= 0) continue;
            float part = Math.max(0, Math.min(1, (shown * total - before) / width));
            getPaint().setShader(part <= 0 ? null : color(lines.getLineLeft(i),
                    lines.getLineRight(i), part, before / total, (before + width) / total));
            canvas.save();
            canvas.clipRect(0, i == 0 ? 0 : lines.getLineTop(i), getWidth(),
                    i == count - 1 ? getHeight() : lines.getLineBottom(i));
            super.onDraw(canvas);
            canvas.restore();
            before += width;
        }
    }

    /** One line, filled up to part. It has the title's colors between start and end. */
    private Shader color(float x0, float x1, float part, float start, float end) {
        int first = colorAt(start);
        if (part >= 1) {
            return new LinearGradient(x0, 0, x1, 0, first, colorAt(end), Shader.TileMode.CLAMP);
        }
        int plain = getCurrentTextColor();
        return new LinearGradient(x0, 0, x1, 0,
                new int[]{first, colorAt(start + (end - start) * part), plain, plain},
                new float[]{0, part, Math.min(1, part + EDGE), 1}, Shader.TileMode.CLAMP);
    }

    /** The color the full title has at a spot, from 0 to 1. */
    private int colorAt(float spot) {
        int c = 0;
        for (int shift = 0; shift <= 24; shift += 8) {
            int a = left >>> shift & 0xFF, b = right >>> shift & 0xFF;
            c |= Math.round(a + (b - a) * spot) << shift;
        }
        return c;
    }
}
