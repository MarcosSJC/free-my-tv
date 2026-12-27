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
        if (android.os.Build.VERSION.SDK_INT >= 26) t.setAutoSizeTextTypeUniformWithConfiguration(Math.round(minSp), Math.round(maxSp), 1, TypedValue.COMPLEX_UNIT_SP);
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
        if (!(android.os.Build.VERSION.SDK_INT >= 26)) {   // no auto-size: down until its lines fit
            android.text.TextPaint p = new android.text.TextPaint(t.getPaint());
            for (; width > 0 && sp > minSp; sp -= 0.5f) {
                p.setTextSize(sp * t.getResources().getDisplayMetrics().scaledDensity);
                if (android.text.StaticLayout.Builder.obtain(text, 0, text.length(), p, width).build().getLineCount() <= t.getMaxLines()) break;
            }
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, Math.max(sp, minSp));
            t.setText(text);
            return;
        }
        int min = Math.round(minSp), max = (int) Math.floor(sp);
        if (max > min) {
            t.setAutoSizeTextTypeUniformWithConfiguration(min, max, 1, TypedValue.COMPLEX_UNIT_SP);
        } else {   // no room to shrink (a small screen, as the Fire TV's): the smallest size, not a crash (this fork)
            t.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, minSp);
        }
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
        if (card.getTag(R_IMAGE) != null) {   // a picture behind: it stays, the focus is a white ring
            card.setForeground(on ? ring(card.getContext()) : null);
            card.animate().scaleX(on ? 1.08f : 1f).scaleY(on ? 1.08f : 1f).translationZ(on ? 12 : 0).setDuration(140).start();
            return;
        }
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
    static final int R_TEXTS = 0x7f0f0001, R_POSITION = 0x7f0f0002, R_IMAGE = 0x7f0f0004;

    private static GradientDrawable ring(Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(c, 12));
        d.setStroke(dp(c, 3), CARD_FOCUS);
        return d;
    }

    // MARK: - Group pictures (app/assets/live-local, kept off git: logos belong to their owners)

    private static final java.util.Map<String, Bitmap> PICTURES = new java.util.HashMap<>();

    /** The picture for a group ("TV Aberta" -> live-local/tv-aberta.jpg, .png or .webp), or null: full size, for the
     *  screen's background. */
    static Bitmap groupPicture(Context c, String group) {
        return groupPicture(c, group, Integer.MAX_VALUE);
    }

    /** As groupPicture, decoded at most about maxWidth wide (a card needs a quarter of the screen's pixels or less). */
    static Bitmap groupPicture(Context c, String group, int maxWidth) {
        String slug = java.text.Normalizer.normalize(group, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(java.util.Locale.ROOT).trim().replaceAll("[^a-z0-9]+", "-");
        String key = slug + "@" + maxWidth;
        synchronized (PICTURES) {
            if (PICTURES.containsKey(key)) return PICTURES.get(key);
        }
        Bitmap b = null;
        for (String ext : new String[] {".jpg", ".png", ".webp"}) {
            String file = "live-local/" + slug + ext;
            try (InputStream in = c.getAssets().open(file)) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeStream(in, null, o);
                o.inJustDecodeBounds = false;
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= maxWidth) o.inSampleSize *= 2;
                try (InputStream again = c.getAssets().open(file)) {
                    b = BitmapFactory.decodeStream(again, null, o);
                }
                if (b != null) break;
            } catch (java.io.IOException | OutOfMemoryError e) {
                // not this one
            }
        }
        synchronized (PICTURES) {
            PICTURES.put(key, b);
        }
        return b;
    }

    /**
     * The whole screen's background, behind everything (index 0 of root): a group's picture, softly blurred (Android
     * 12+) and darkened so the cards and text read on it. Hidden until showBackdrop gives it a picture.
     */
    static View addBackdrop(Context c, android.widget.FrameLayout root) {
        android.widget.FrameLayout holder = new android.widget.FrameLayout(c);
        ImageView image = new ImageView(c);
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (android.os.Build.VERSION.SDK_INT >= 31) {   // hides the upscaling of a picture smaller than the screen
            float r = dp(c, 3);
            image.setRenderEffect(android.graphics.RenderEffect.createBlurEffect(r, r, android.graphics.Shader.TileMode.CLAMP));
        }
        holder.addView(image, new android.widget.FrameLayout.LayoutParams(-1, -1));
        View shade = new View(c);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] {0xF00B0E14, 0xA60B0E14, 0xA60B0E14, 0xE60B0E14}));
        holder.addView(shade, new android.widget.FrameLayout.LayoutParams(-1, -1));
        holder.setVisibility(View.GONE);
        root.addView(holder, 0, new android.widget.FrameLayout.LayoutParams(-1, -1));
        return holder;
    }

    /** Shows picture behind the screen, or the plain background with null. */
    static void showBackdrop(View holder, Bitmap picture) {
        ImageView image = (ImageView) ((android.widget.FrameLayout) holder).getChildAt(0);
        image.setImageBitmap(picture);
        holder.setVisibility(picture != null ? View.VISIBLE : View.GONE);
    }

    /** A card's background from a picture: cut to the card's shape (centered), rounded, darker at the top and bottom
     *  so the white name and count read on it. */
    static final class PictureCard extends android.graphics.drawable.Drawable {
        private final Bitmap bitmap;
        private final float radius;
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG
                | android.graphics.Paint.FILTER_BITMAP_FLAG);
        private final android.graphics.Paint shade = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF rect = new android.graphics.RectF();

        PictureCard(Bitmap bitmap, float radius) {
            this.bitmap = bitmap;
            this.radius = radius;
        }

        @Override protected void onBoundsChange(android.graphics.Rect b) {
            rect.set(b);
            android.graphics.BitmapShader shader = new android.graphics.BitmapShader(bitmap,
                    android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP);
            float scale = Math.max(b.width() / (float) bitmap.getWidth(), b.height() / (float) bitmap.getHeight());
            android.graphics.Matrix m = new android.graphics.Matrix();
            m.setScale(scale, scale);
            m.postTranslate(b.left + (b.width() - bitmap.getWidth() * scale) / 2,
                    b.top + (b.height() - bitmap.getHeight() * scale) / 2);
            shader.setLocalMatrix(m);
            paint.setShader(shader);
            shade.setShader(new android.graphics.LinearGradient(0, b.top, 0, b.bottom,
                    new int[] {0xB0000000, 0x10000000, 0x10000000, 0xB0000000}, new float[] {0f, 0.42f, 0.6f, 1f},
                    android.graphics.Shader.TileMode.CLAMP));
        }

        @Override public void draw(android.graphics.Canvas c) {
            c.drawRoundRect(rect, radius, radius, paint);
            c.drawRoundRect(rect, radius, radius, shade);
        }

        @Override public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
        }

        @Override public void setColorFilter(android.graphics.ColorFilter filter) {
            paint.setColorFilter(filter);
        }

        @Override public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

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
