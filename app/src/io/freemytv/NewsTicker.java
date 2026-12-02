package io.freemytv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Recent news (this fork) in one band across the screen, between the widgets and the app shelf: the headlines run from
 * right to left without stopping, as on a news channel, the kinds of news taking turns (News: top stories, the city,
 * sports, business and technology). Each is a short colored label, the headline, then its source and time, with a dot
 * between two. New headlines join as the ones on screen move out. Its own small view: only this band is drawn again
 * while it moves, never the home screen's layers.
 */
final class NewsTicker extends View {
    static final int LINES = News.KINDS;
    private static final float SPEED = 60;   // px a second, at 1080p
    private static final float FADE = 48, GAP = 64, BASE = 30;

    private static final class Piece {
        String tag, head, meta;
        int color;
        float tagWidth, headWidth, width;
    }

    private final Paint head = new Paint(Paint.ANTI_ALIAS_FLAG), meta = new Paint(Paint.ANTI_ALIAS_FLAG),
            tag = new Paint(Paint.ANTI_ALIAS_FLAG), dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    // The band's ends fade out instead of cutting letters in half.
    private final Paint fadeIn = new Paint(), fadeOut = new Paint();
    @SuppressWarnings("unchecked")
    private final List<News.Item>[] lists = new List[LINES];
    private final int[] next = new int[LINES];
    private int turn;
    private final List<Piece> shown = new ArrayList<>();   // left to right, a few at most
    private float first = Float.NaN;   // x of the first headline on screen
    private long lastFrame;
    private float k = 1, dotWidth;

    NewsTicker(Context c) {
        super(c);
        head.setTypeface(Ui.semibold);
        meta.setTypeface(Ui.medium);
        tag.setTypeface(Ui.semibold);
        dot.setTypeface(Ui.medium);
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
        dot.setTextSize(21 * k);
        dotWidth = dot.measureText("•");
        for (Piece p : shown) measure(p);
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
        dot.setColor(dim);
        invalidate();
    }

    /** New headlines, one list per kind; the ones on screen finish crossing, the new ones follow them. */
    void setLines(List<List<News.Item>> all) {
        for (int i = 0; i < LINES; i++) {
            List<News.Item> l = i < all.size() ? all.get(i) : Collections.<News.Item>emptyList();
            if (l == lists[i]) continue;
            lists[i] = l;
            next[i] = 0;
        }
        invalidate();
    }

    boolean hasItems() {
        for (List<News.Item> l : lists) if (!l.isEmpty()) return true;
        return false;
    }

    /** The next headline: the kinds take turns (Brazil, the city, sports, economy), each going round its list. */
    private Piece take() {
        for (int tries = 0; tries < LINES; tries++) {
            int kind = turn++ % LINES;
            List<News.Item> l = lists[kind];
            if (l.isEmpty()) continue;
            News.Item it = l.get(next[kind]++ % l.size());
            String ago = News.ago(it.at, System.currentTimeMillis());
            String m = it.source.isEmpty() ? ago : ago.isEmpty() ? it.source : it.source + ", " + ago;
            Piece p = new Piece();
            p.tag = it.label.isEmpty() ? "" : it.label + "  ";
            p.color = it.color;
            p.head = it.title;
            p.meta = m.isEmpty() ? "" : "  · " + m;
            measure(p);
            return p;
        }
        return null;
    }

    private void measure(Piece p) {
        p.tagWidth = tag.measureText(p.tag);
        p.headWidth = head.measureText(p.head);
        p.width = p.tagWidth + p.headWidth + meta.measureText(p.meta);
    }

    @Override protected void onDraw(Canvas c) {
        long now = SystemClock.uptimeMillis();
        float room = getWidth(), gap = GAP * k, base = BASE * k;
        if (Float.isNaN(first)) first = room;   // the first headline comes in from the right edge
        else first -= Math.min(100, now - lastFrame) * SPEED * k / 1000f;   // after a pause, no jump
        lastFrame = now;
        // Gone past the left edge: out, and the next one starts where it ended.
        while (!shown.isEmpty() && first + shown.get(0).width + gap < 0) first += shown.remove(0).width + gap;
        c.clipRect(0, 0, getWidth(), getHeight());
        int layer = c.saveLayer(0, 0, getWidth(), getHeight(), null);   // for the fades (a small view: cheap)
        float x = first;
        for (int i = 0; x < room; i++) {
            if (i == shown.size()) {   // room at the right: the next headline comes in
                Piece n = take();
                if (n == null) break;
                shown.add(n);
            }
            Piece p = shown.get(i);
            if (!p.tag.isEmpty()) {
                tag.setColor(p.color);
                c.drawText(p.tag, x, base, tag);
            }
            c.drawText(p.head, x + p.tagWidth, base, head);
            if (!p.meta.isEmpty()) c.drawText(p.meta, x + p.tagWidth + p.headWidth, base, meta);
            x += p.width;
            c.drawText("•", x + gap / 2 - dotWidth / 2, base, dot);
            x += gap;
        }
        c.drawRect(0, 0, FADE * k, getHeight(), fadeIn);
        c.drawRect(room - FADE * k, 0, room, getHeight(), fadeOut);
        c.restoreToCount(layer);
        if (!shown.isEmpty()) postInvalidateOnAnimation();
        else if (hasItems()) postInvalidateDelayed(1000);
    }
}
