package io.freemytv;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Live TV (this fork): the look shared by its screens, the channel logos, and opening a channel in VLC. */
final class LiveUi {
    private LiveUi() {}

    static final int BG = 0xFF0B0E14, CARD = 0xFF1B2130, CARD_FOCUS = 0xFFF5F5F7, INK = 0xFFF5F5F7, DIM = 0xFF9AA3B2,
            INK_ON_FOCUS = 0xFF111111, DIM_ON_FOCUS = 0xFF4A4F5A, ACCENT = 0xFF3D7BFF;

    static int dp(Context c, float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, c.getResources().getDisplayMetrics()));
    }

    static TextView text(Context c, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (Ui.semibold != null) t.setTypeface(bold ? Ui.semibold : Ui.regular);
        else if (bold) t.setTypeface(t.getTypeface(), android.graphics.Typeface.BOLD);
        return t;
    }

    /** A name shown whole: the font shrinks (down to minSp) until it fits its lines, instead of ending in "…". */
    static TextView fitText(Context c, float maxSp, float minSp, int lines) {
        TextView t = text(c, maxSp, INK, true);
        t.setMaxLines(lines);
        t.setLineSpacing(0, 1.05f);
        t.setAutoSizeTextTypeUniformWithConfiguration(Math.round(minSp), Math.round(maxSp), 1, TypedValue.COMPLEX_UNIT_SP);
        return t;
    }

    /**
     * Sets a fitText's text, with its largest size lowered so its longest word fits on one line: the auto-size
     * otherwise breaks a long word ("Documentário-s") rather than shrinking the font. width: the text's room in px.
     */
    static void setFit(TextView t, String text, float maxSp, float minSp, int width) {
        float sp = maxSp;
        if (width > 0) {
            android.text.TextPaint p = new android.text.TextPaint(t.getPaint());
            float scale = t.getResources().getDisplayMetrics().scaledDensity;
            for (String word : text.split("\\s+")) {
                while (sp > minSp) {
                    p.setTextSize(sp * scale);
                    if (p.measureText(word) <= width) break;
                    sp -= 0.5f;
                }
            }
        }
        t.setAutoSizeTextTypeUniformWithConfiguration(Math.round(minSp), Math.max(Math.round(minSp), (int) Math.floor(sp)), 1,
                TypedValue.COMPLEX_UNIT_SP);
        t.setText(text);
    }

    /** The screens' heading: title and one line under it, small, so the grid gets the room. */
    static void header(Context c, android.widget.LinearLayout column, TextView title, TextView subtitle) {
        int pad = dp(c, 32);
        column.setPadding(pad, dp(c, 20), pad, 0);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
    }

    static GradientDrawable round(int color, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        return d;
    }

    /** A card's look: light and a little larger when it's the selected one in a focused grid. */
    static void focusCard(View card, boolean on) {
        Object bg = card.getBackground();
        if (bg instanceof GradientDrawable) ((GradientDrawable) bg).setColor(on ? CARD_FOCUS : CARD);
        card.animate().scaleX(on ? 1.08f : 1f).scaleY(on ? 1.08f : 1f).translationZ(on ? 12 : 0).setDuration(140).start();
        Object tag = card.getTag(R_TEXTS);
        if (tag instanceof TextView[]) {
            TextView[] t = (TextView[]) tag;
            for (int i = 0; i < t.length; i++) t[i].setTextColor(on ? (i == 0 ? INK_ON_FOCUS : DIM_ON_FOCUS) : (i == 0 ? INK : DIM));
        }
    }

    /** View tag keys (any ids unique in this app: no resources needed). */
    static final int R_TEXTS = 0x7f0f0001, R_POSITION = 0x7f0f0002;

    static TextView message(Context c) {
        TextView t = text(c, 22, DIM, false);
        t.setGravity(Gravity.CENTER);
        t.setLineSpacing(0, 1.2f);
        return t;
    }

    // MARK: - Logos

    private static final LruCache<String, Bitmap> LOGOS = new LruCache<String, Bitmap>(
            (int) Math.min(32L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 8)) {
        @Override protected int sizeOf(String key, Bitmap b) {
            return b.getByteCount();
        }
    };
    private static final Set<String> FAILED = Collections.synchronizedSet(new HashSet<>());
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Shows the logo at url in view (whose tag is url while it's wanted); the placeholder until then. */
    static void logo(ImageView view, String url, int placeholder) {
        view.setTag(url);
        Bitmap b = url.isEmpty() ? null : LOGOS.get(url);
        if (b != null) {
            view.setImageBitmap(b);
            return;
        }
        if (placeholder == 0) view.setImageDrawable(null);
        else view.setImageResource(placeholder);
        if (url.isEmpty() || FAILED.contains(url) || !url.startsWith("http")) return;
        POOL.execute(() -> {
            Bitmap got = fetch(url, view.getWidth() > 0 ? view.getWidth() : 320);
            if (got == null) {
                FAILED.add(url);
                return;
            }
            LOGOS.put(url, got);
            MAIN.post(() -> {
                if (url.equals(view.getTag())) view.setImageBitmap(got);
            });
        });
    }

    private static Bitmap fetch(String url, int width) {
        try (InputStream in = LiveStore.open(url, 10_000)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > 4 * 1024 * 1024) return null;   // not a logo
            }
            byte[] data = out.toByteArray();
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (o.outWidth <= 0) return null;
            o.inJustDecodeBounds = false;
            o.inSampleSize = 1;
            while (o.outWidth / (o.inSampleSize * 2) >= width) o.inSampleSize *= 2;
            return BitmapFactory.decodeByteArray(data, 0, data.length, o);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    // MARK: - VLC

    static final String VLC = "org.videolan.vlc";

    /** Opens the channel in VLC; without VLC, says so and offers its page in the store. */
    static void openInVlc(Activity a, LiveList.Channel ch) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(ch.url), "video/*");
        i.setPackage(VLC);
        i.putExtra("title", ch.name);
        try {
            a.startActivity(i);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(a, Ui.tr("VLC isn't installed. Get it from the Play Store."), Toast.LENGTH_LONG).show();
            try {
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + VLC)));
            } catch (ActivityNotFoundException ignored) {
                // no store on this TV
            }
        }
    }
}
