package io.freemytv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

import java.util.Collections;
import java.util.List;

/**
 * Recent news under the clock (this fork): four lines, each a headline with its source and time after it. One that fits
 * stays still for a while; one that doesn't slides slowly to the left until it has all been read, after a short pause.
 * Then the line takes the next headline. Its own small view: only this part of the screen is drawn again while text
 * moves, never the home screen's layers.
 */
final class NewsTicker extends View {
    static final int LINES = 4;
    private static final float SPEED = 60;              // px a second, at 1080p
    private static final long PAUSE = 2000, END = 1500, STILL = 10_000;

    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG), meta = new Paint(Paint.ANTI_ALIAS_FLAG);
    // The edges of a sliding line fade out instead of cutting letters in half.
    private final Paint fadeIn = new Paint(), fadeOut = new Paint();
    private static final float FADE = 36;
    private List<News.Item> items = Collections.emptyList();
    private final String[] heads = new String[LINES], metas = new String[LINES];
    private final float[] widths = new float[LINES];
    private final long[] since = new long[LINES];
    private int next;
    private float k = 1;

    NewsTicker(Context c) {
        super(c);
        head.setTypeface(Ui.semibold);
        meta.setTypeface(Ui.medium);
        setWillNotDraw(false);
        fadeIn.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
        fadeOut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        float f = FADE * k;
        fadeIn.setShader(new android.graphics.LinearGradient(0, 0, f, 0, 0xFF000000, 0x00000000, android.graphics.Shader.TileMode.CLAMP));
        fadeOut.setShader(new android.graphics.LinearGradient(w - f, 0, w, 0, 0x00000000, 0xFF000000, android.graphics.Shader.TileMode.CLAMP));
    }

    void setScale(float k) {
        this.k = k;
        head.setTextSize(24 * k);
        meta.setTextSize(21 * k);
        for (int i = 0; i < LINES; i++) measure(i);
    }

    void setColors(int ink, int dim) {
        if (head.getColor() == ink && meta.getColor() == dim) return;
        head.setColor(ink);
        meta.setColor(dim);
        invalidate();
    }

    /** New headlines: the lines start over with the first four. */
    void setItems(List<News.Item> list) {
        items = list;
        next = 0;
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < LINES; i++) {
            if (i < list.size()) take(i, now);
            else heads[i] = null;   // fewer headlines than lines: the rest stay empty rather than repeat one
        }
        invalidate();
    }

    boolean hasItems() {
        return !items.isEmpty();
    }

    /** Line i takes the next headline (round the list), with its time ago made now. */
    private void take(int i, long now) {
        if (items.isEmpty()) {
            heads[i] = null;
            return;
        }
        News.Item it = items.get(next % items.size());
        next++;
        String ago = News.ago(it.at, System.currentTimeMillis());
        String m = it.source.isEmpty() ? ago : ago.isEmpty() ? it.source : it.source + ", " + ago;
        heads[i] = it.title;
        metas[i] = m.isEmpty() ? "" : "  · " + m;
        since[i] = now;
        measure(i);
    }

    private void measure(int i) {
        widths[i] = heads[i] == null ? 0 : head.measureText(heads[i]) + meta.measureText(metas[i]);
    }

    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float room = getWidth();
        boolean moving = false;
        c.clipRect(0, 0, getWidth(), getHeight());
        int layer = c.saveLayer(0, 0, getWidth(), getHeight(), null);   // for the fades (a small view: cheap)
        for (int i = 0; i < LINES; i++) {
            if (heads[i] == null) continue;
            float over = widths[i] - room, x = 0;
            long t = now - since[i];
            if (over <= 0) {   // it fits: still, then the next one
                if (t > STILL) {
                    take(i, now);
                    t = 0;
                }
            } else {
                long slide = (long) (over / (SPEED * k) * 1000);
                if (t > PAUSE + slide + END) {
                    take(i, now);
                    t = 0;
                    over = widths[i] - room;
                    slide = (long) (Math.max(0, over) / (SPEED * k) * 1000);
                }
                if (over > 0) {
                    x = -Math.min(over, Math.max(0, t - PAUSE) * SPEED * k / 1000f);
                    moving = true;
                }
            }
            if (heads[i] == null) continue;
            float base = (29 + i * 38) * k;
            c.drawText(heads[i], x, base, head);
            if (!metas[i].isEmpty()) c.drawText(metas[i], x + head.measureText(heads[i]), base, meta);
            float top = base - 28 * k, bottom = base + 9 * k;
            if (x < 0) c.drawRect(0, top, FADE * k, bottom, fadeIn);   // letters come in from the left edge
            if (widths[i] + x > room) c.drawRect(room - FADE * k, top, room, bottom, fadeOut);   // and more are to come
        }
        c.restoreToCount(layer);
        // While a line slides, the next frame; the still ones only need a frame when they change (STILL later).
        if (moving) postInvalidateOnAnimation();
        else if (hasItems()) postInvalidateDelayed(1000);
    }
}
