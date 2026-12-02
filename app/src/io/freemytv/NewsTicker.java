package io.freemytv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

import java.util.Collections;
import java.util.List;

/**
 * Recent news under the clock (this fork): four lines, one per kind of news (News: top stories, the city, sports,
 * business and technology). Each shows its kind's headlines one after the other: a short colored label, the headline,
 * then its source and time. One that fits stays still for a while; one that doesn't slides slowly to the left until it
 * has all been read, after a short pause. New headlines take over only as each line finishes the one it shows. Its own
 * small view: only this part of the screen is drawn again while text moves, never the home screen's layers.
 */
final class NewsTicker extends View {
    static final int LINES = News.KINDS;
    private static final float SPEED = 60;              // px a second, at 1080p
    private static final long PAUSE = 2000, END = 1500, STILL = 10_000;
    private static final float FADE = 36;

    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG), meta = new Paint(Paint.ANTI_ALIAS_FLAG),
            tag = new Paint(Paint.ANTI_ALIAS_FLAG);
    // The edges of a sliding line fade out instead of cutting letters in half.
    private final Paint fadeIn = new Paint(), fadeOut = new Paint();
    @SuppressWarnings("unchecked")
    private final List<News.Item>[] lists = new List[LINES];
    private final boolean[] fresh = new boolean[LINES];
    private final int[] next = new int[LINES], colors = new int[LINES];
    private final String[] tags = new String[LINES], heads = new String[LINES], metas = new String[LINES];
    private final float[] widths = new float[LINES], tagWidths = new float[LINES], headWidths = new float[LINES];
    private final long[] since = new long[LINES];
    private float k = 1;

    NewsTicker(Context c) {
        super(c);
        head.setTypeface(Ui.semibold);
        meta.setTypeface(Ui.medium);
        tag.setTypeface(Ui.semibold);
        setWillNotDraw(false);
        fadeIn.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
        fadeOut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
        for (int i = 0; i < LINES; i++) lists[i] = Collections.emptyList();
    }

    void setScale(float k) {
        this.k = k;
        head.setTextSize(24 * k);
        meta.setTextSize(21 * k);
        tag.setTextSize(21 * k);
        for (int i = 0; i < LINES; i++) measure(i);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        float f = FADE * k;
        fadeIn.setShader(new android.graphics.LinearGradient(0, 0, f, 0, 0xFF000000, 0x00000000, android.graphics.Shader.TileMode.CLAMP));
        fadeOut.setShader(new android.graphics.LinearGradient(w - f, 0, w, 0, 0x00000000, 0xFF000000, android.graphics.Shader.TileMode.CLAMP));
    }

    void setColors(int ink, int dim) {
        if (head.getColor() == ink && meta.getColor() == dim) return;
        head.setColor(ink);
        meta.setColor(dim);
        invalidate();
    }

    /**
     * New headlines, one list per line. A line that shows nothing starts at once; the others start their new list from
     * the top when they finish the headline they show (never cut in the middle).
     */
    void setLines(List<List<News.Item>> all) {
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < LINES; i++) {
            List<News.Item> l = i < all.size() ? all.get(i) : Collections.<News.Item>emptyList();
            if (l == lists[i]) continue;
            lists[i] = l;
            fresh[i] = true;
            if (heads[i] == null) take(i, now);
        }
        invalidate();
    }

    boolean hasItems() {
        for (List<News.Item> l : lists) if (!l.isEmpty()) return true;
        return false;
    }

    /** Line i takes its next headline (round its list), with its time ago made now; none if its list is empty. */
    private void take(int i, long now) {
        if (fresh[i]) {
            next[i] = 0;
            fresh[i] = false;
        }
        List<News.Item> l = lists[i];
        if (l.isEmpty()) {
            heads[i] = null;
            return;
        }
        News.Item it = l.get(next[i] % l.size());
        next[i]++;
        String ago = News.ago(it.at, System.currentTimeMillis());
        String m = it.source.isEmpty() ? ago : ago.isEmpty() ? it.source : it.source + ", " + ago;
        tags[i] = it.label.isEmpty() ? "" : it.label + "  ";
        colors[i] = it.color;
        heads[i] = it.title;
        metas[i] = m.isEmpty() ? "" : "  · " + m;
        since[i] = now;
        measure(i);
    }

    private void measure(int i) {
        if (heads[i] == null) return;
        tagWidths[i] = tag.measureText(tags[i]);
        headWidths[i] = head.measureText(heads[i]);
        widths[i] = tagWidths[i] + headWidths[i] + meta.measureText(metas[i]);
    }

    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float room = getWidth();
        boolean moving = false;
        c.clipRect(0, 0, getWidth(), getHeight());
        int layer = c.saveLayer(0, 0, getWidth(), getHeight(), null);   // for the fades (a small view: cheap)
        for (int i = 0; i < LINES; i++) {
            if (heads[i] == null) continue;
            float over = widths[i] - room;
            long t = now - since[i];
            if (over <= 0 ? t > STILL : t > PAUSE + (long) (over / (SPEED * k) * 1000) + END) {
                take(i, now);   // done with this one: the next (from a new list, if one came meanwhile)
                if (heads[i] == null) continue;
                over = widths[i] - room;
            }
            float x = 0;
            if (over > 0) {
                x = -Math.min(over, Math.max(0, now - since[i] - PAUSE) * SPEED * k / 1000f);
                moving = true;
            }
            float base = (29 + i * 40) * k;   // a little air between the lines
            if (!tags[i].isEmpty()) {
                tag.setColor(colors[i]);
                c.drawText(tags[i], x, base, tag);
            }
            c.drawText(heads[i], x + tagWidths[i], base, head);
            if (!metas[i].isEmpty()) c.drawText(metas[i], x + tagWidths[i] + headWidths[i], base, meta);
            float top = base - 28 * k, bottom = base + 9 * k;
            if (x < 0) c.drawRect(0, top, FADE * k, bottom, fadeIn);   // letters come in from the left edge
            if (widths[i] + x > room) c.drawRect(room - FADE * k, top, room, bottom, fadeOut);   // and more are to come
        }
        c.restoreToCount(layer);
        // While a line slides, the next frame; the still ones only need a frame now and then (STILL later).
        if (moving) postInvalidateOnAnimation();
        else if (hasItems()) postInvalidateDelayed(1000);
    }
}
