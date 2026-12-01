package io.freemytv;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Live TV (this fork), first level: only the list's categories (group-title), as large cards with their name and how
 * many channels they hold. OK opens a category's channels (LiveChannelsActivity); Back goes home. Menu loads the list
 * again. Runs in its own process (:live), so the home screen's watchdog never counts its crashes.
 */
public class LiveTvActivity extends Activity {
    static final String EXTRA_CATEGORY = "category";
    /** The group the category was opened from (its picture stays behind the channels), or none. */
    static final String EXTRA_GROUP = "group";

    private GridView grid;
    private TextView subtitle, message;
    private LiveList list;
    private int generation;
    // The filters at the top (Channels, Movies, Series, Other) and the categories the chosen one shows.
    private final TextView[] filters = new TextView[LiveList.KINDS];
    private int filter;
    private final java.util.List<Integer> shown = new java.util.ArrayList<>();
    // In Channels: the group open (LiveGroups.NAMES), or -1 for the groups and the categories outside them. A group's
    // card is in `shown` as -(group + 1); a category as its index.
    private int group = -1, groupAt;
    private static final int[] FILTER_ICONS = {R.drawable.live_channels, R.drawable.live_movies, R.drawable.live_series,
            R.drawable.live_other};
    /** Each filter's icon color, kept on any background: red, amber, purple, teal. */
    private static final int[] FILTER_COLORS = {0xFFFF5A5F, 0xFFFFB020, 0xFFB57BFF, 0xFF2EC4B6};
    private final int[] groupSize = new int[LiveGroups.NAMES.length];
    private String totals = "";
    private View backdrop;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.init(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(LiveUi.BG);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = LiveUi.dp(this, 48);
        column.setPadding(pad, LiveUi.dp(this, 36), pad, 0);
        TextView title = LiveUi.text(this, 34, LiveUi.INK, true);
        title.setText(Ui.tr("tab|Live TV"));
        column.addView(title);
        subtitle = LiveUi.text(this, 18, LiveUi.DIM, false);
        column.addView(subtitle);
        LiveUi.header(this, column, title, subtitle);
        filter = getSharedPreferences("live", MODE_PRIVATE).getInt("filter", LiveList.LIVE);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(0, LiveUi.dp(this, 10), 0, 0);
        for (int i = 0; i < filters.length; i++) {
            TextView f = LiveUi.text(this, 15, LiveUi.DIM, true);
            f.setId(View.generateViewId());
            f.setFocusable(true);
            int px = LiveUi.dp(this, 16), py = LiveUi.dp(this, 6);
            f.setPadding(px, py, px, py);
            f.setBackground(LiveUi.round(0, LiveUi.dp(this, 18)));
            int kind = i;
            f.setOnFocusChangeListener((v, has) -> {
                if (has) setFilter(kind);   // as on the home screen's tabs: focusing one shows it
                paintFilters();
            });
            f.setOnClickListener(v -> grid.requestFocus());
            // An icon before the name, tinted with it (paintFilters).
            android.graphics.drawable.Drawable icon = getDrawable(FILTER_ICONS[i]).mutate();
            int side = LiveUi.dp(this, 20);
            icon.setBounds(0, 0, side, side);
            f.setCompoundDrawables(icon, null, null, null);
            f.setCompoundDrawablePadding(LiveUi.dp(this, 8));
            f.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = LiveUi.dp(this, 8);
            bar.addView(f, lp);
            filters[i] = f;
        }
        column.addView(bar);
        grid = new GridView(this);
        grid.setId(View.generateViewId());
        grid.setNumColumns(6);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        int gap = LiveUi.dp(this, 14);
        grid.setHorizontalSpacing(gap);
        grid.setVerticalSpacing(gap);
        grid.setPadding(LiveUi.dp(this, 10), LiveUi.dp(this, 14), LiveUi.dp(this, 10), LiveUi.dp(this, 24));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0));
        LiveGrid.wire(grid);
        grid.setOnItemClickListener((parent, view, position, id) -> openCategory(position));
        column.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(column);
        backdrop = LiveUi.addBackdrop(this, root);
        message = LiveUi.message(this);
        message.setPadding(pad * 2, 0, pad * 2, 0);
        root.addView(message, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(root);
        load(false);
    }

    /** A newer list fetched in the background: on screen as soon as it's read, the filter and group kept. */
    private final Runnable newer = () -> runOnUiThread(() -> {
        LiveList l = LiveList.cached(this);
        if (!isDestroyed() && l != null && l != list) show(l, null);
    });

    @Override protected void onPause() {
        super.onPause();
        if (LiveList.onNewer == newer) LiveList.onNewer = null;
    }

    @Override protected void onResume() {
        super.onResume();
        LiveList.onNewer = newer;
        // The list's address changed in Home Settings meanwhile: read the new one.
        if (list != null && LiveList.cached(this) == null) load(false);
    }

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            load(true);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void load(boolean force) {
        if (!LiveStore.has(this)) {
            show(null, Ui.tr("No channel list yet.\nAdd its address in Home Settings > Live TV list."));
            return;
        }
        LiveList now = force ? null : LiveList.cached(this);
        if (now != null) {
            show(now, null);
            // Shown at once; an old list is fetched again in the background (onNewer brings the new one in).
            new Thread(() -> {
                try {
                    LiveList.load(this, false);
                } catch (Exception ignored) {
                    // the list on screen stays
                }
            }, "LiveList").start();
            return;
        }
        int gen = ++generation;
        if (list == null) show(null, Ui.tr("Loading the channel list…"));
        else subtitle.setText(Ui.tr("Loading the channel list…"));
        new Thread(() -> {
            LiveList got = null;
            String why = null;
            try {
                got = LiveList.load(this, force);
            } catch (Exception e) {
                why = Ui.trf("Couldn't open the list: {error}.", "error", LiveStore.why(e));
            }
            LiveList l = got;
            String w = why;
            runOnUiThread(() -> {
                if (gen != generation || isDestroyed()) return;
                if (l != null) show(l, null);
                else if (list == null) show(null, w + "\n" + Ui.tr("Menu: try again."));
                else subtitle.setText(w);
            });
        }, "LiveList").start();
    }

    private void show(LiveList l, String why) {
        list = l;
        message.setText(why == null ? "" : why);
        message.setVisibility(why == null ? View.GONE : View.VISIBLE);
        if (l == null) {
            subtitle.setText("");
            grid.setAdapter(null);
            return;
        }
        if (l.categories.isEmpty()) {
            message.setText(Ui.tr("The list has no channels."));
            message.setVisibility(View.VISIBLE);
        }
        int channels = 0;
        for (LiveList.Category c : l.categories) channels += c.channels.size();
        totals = Ui.plural("plural|one:{n} category|other:{n} categories", l.categories.size()) + " · "
                + Ui.plural("plural|one:{n} channel|other:{n} channels", channels);
        subtitle.setText(totals);
        int[] count = new int[LiveList.KINDS];
        for (LiveList.Category c : l.categories) if (!skip(c)) count[c.kind]++;
        String[] names = {Ui.tr("live|Channels"), Ui.tr("Movies"), Ui.tr("live|Series"), Ui.tr("live|Other")};
        for (int i = 0; i < filters.length; i++) filters[i].setText(names[i] + "  " + count[i]);
        if (count[filter] == 0) {   // nothing of that kind in this list: the first kind it has
            for (int i = 0; i < count.length; i++) if (count[i] > 0) { filter = i; break; }
        }
        int was = grid.getSelectedItemPosition();
        fill();
        if (was > 0 && was < shown.size()) grid.setSelection(was);
        grid.requestFocus();
    }

    /** A category left out: Channels' 4K (LiveGroups.HIDDEN). */
    private static boolean skip(LiveList.Category c) {
        return c.kind == LiveList.LIVE && LiveGroups.hidden(c.label);
    }

    /** Shows the categories of one kind (the filter focused at the top), and remembers it for next time. */
    private void setFilter(int kind) {
        if (kind == filter && grid.getAdapter() != null) return;
        filter = kind;
        group = -1;
        getSharedPreferences("live", MODE_PRIVATE).edit().putInt("filter", kind).apply();
        if (list != null) fill();
    }

    private void fill() {
        shown.clear();
        java.util.Arrays.fill(groupSize, 0);
        java.util.List<Integer> loose = new java.util.ArrayList<>();
        for (int i = 0; i < list.categories.size(); i++) {
            LiveList.Category c = list.categories.get(i);
            if (c.kind != filter || skip(c)) continue;
            int g = filter == LiveList.LIVE ? LiveGroups.of(c.label) : -1;
            if (g >= 0) groupSize[g]++;
            if (group >= 0 ? g == group : g < 0) loose.add(i);
        }
        if (group < 0) for (int g = 0; g < groupSize.length; g++) if (groupSize[g] > 0) shown.add(-(g + 1));
        shown.addAll(loose);
        LiveUi.showBackdrop(backdrop, group < 0 ? null : LiveUi.groupPicture(this, LiveGroups.NAMES[group]));
        subtitle.setText(group < 0 ? totals : LiveGroups.NAMES[group] + " · "
                + Ui.plural("plural|one:{n} category|other:{n} categories", shown.size()) + " · " + Ui.tr("Back: the groups"));
        grid.setAdapter(new Categories(list));
        grid.setSelection(0);
        // Up from the grid lands on the chosen filter, not on whichever is above (which would switch to it).
        grid.setNextFocusUpId(filters[filter].getId());
        for (TextView f : filters) f.setNextFocusDownId(grid.getId() != View.NO_ID ? grid.getId() : View.NO_ID);
        paintFilters();
    }

    /** The focused filter white; the chosen one on the cards' color; the others plain. Icons keep their color. */
    private void paintFilters() {
        for (int i = 0; i < filters.length; i++) {
            TextView f = filters[i];
            boolean focused = f.isFocused(), chosen = i == filter;
            ((android.graphics.drawable.GradientDrawable) f.getBackground())
                    .setColor(focused ? LiveUi.CARD_FOCUS : chosen ? LiveUi.CARD : 0);
            int ink = focused ? LiveUi.INK_ON_FOCUS : chosen ? LiveUi.INK : LiveUi.DIM;
            f.setTextColor(ink);
            android.graphics.drawable.Drawable icon = f.getCompoundDrawables()[0];
            if (icon != null) icon.setTint(FILTER_COLORS[i]);
        }
    }

    private void openCategory(int position) {
        if (list == null || position >= shown.size()) return;
        int at = shown.get(position);
        if (at < 0) {   // a group: its categories, in the same grid
            group = -at - 1;
            groupAt = position;
            fill();
            grid.requestFocus();
            return;
        }
        startActivity(new Intent(this, LiveChannelsActivity.class).putExtra(EXTRA_CATEGORY, at)
                .putExtra(EXTRA_GROUP, group >= 0 ? LiveGroups.NAMES[group] : null));
    }

    /** Back in a group: the groups again, on the one that was open. */
    @Override public void onBackPressed() {
        if (group >= 0) {
            group = -1;
            fill();
            grid.setSelection(groupAt);
            grid.requestFocus();
            return;
        }
        super.onBackPressed();
    }

    /** The room for a card's name: the column, less the card's padding (0 before the grid's first layout). */
    private int textWidth() {
        int w = grid.getColumnWidth();
        return w <= 0 ? 0 : w - 2 * LiveUi.dp(this, 12);
    }

    private final class Categories extends BaseAdapter {
        private final LiveList l;

        Categories(LiveList l) {
            this.l = l;
        }

        @Override public int getCount() {
            return shown.size();
        }

        @Override public Object getItem(int position) {
            int at = shown.get(position);
            return at < 0 ? LiveGroups.NAMES[-at - 1] : l.categories.get(at);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View view, ViewGroup parent) {
            LinearLayout card = (LinearLayout) view;
            TextView name, count;
            if (card == null) {
                card = new LinearLayout(LiveTvActivity.this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                int p = LiveUi.dp(LiveTvActivity.this, 12);
                card.setPadding(p, LiveUi.dp(LiveTvActivity.this, 8), p, LiveUi.dp(LiveTvActivity.this, 8));
                card.setBackground(LiveUi.round(LiveUi.CARD, LiveUi.dp(LiveTvActivity.this, 12)));
                card.setLayoutParams(new GridView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        LiveUi.dp(LiveTvActivity.this, 84)));
                name = LiveUi.fitText(LiveTvActivity.this, 15, 9, 3);
                count = LiveUi.text(LiveTvActivity.this, 11, LiveUi.DIM, false);
                count.setSingleLine(true);
                card.addView(name, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
                card.addView(count);
                card.setTag(LiveUi.R_TEXTS, new TextView[] {name, count});
            } else {
                TextView[] t = (TextView[]) card.getTag(LiveUi.R_TEXTS);
                name = t[0];
                count = t[1];
            }
            int at = shown.get(position);
            // A group with a picture (app/assets/live-local) shows it behind its name; any other card is plain.
            android.graphics.Bitmap picture = at < 0 ? LiveUi.groupPicture(LiveTvActivity.this, LiveGroups.NAMES[-at - 1], 480) : null;
            int radius = LiveUi.dp(LiveTvActivity.this, 12);
            card.setBackground(picture != null ? new LiveUi.PictureCard(picture, radius) : LiveUi.round(LiveUi.CARD, radius));
            card.setTag(LiveUi.R_IMAGE, picture != null ? Boolean.TRUE : null);
            card.setForeground(null);
            float glow = picture != null ? LiveUi.dp(LiveTvActivity.this, 3) : 0;
            name.setShadowLayer(glow, 0, glow / 2, 0xE6000000);
            count.setShadowLayer(glow, 0, glow / 2, 0xE6000000);
            if (picture != null) {
                name.setTextColor(LiveUi.INK);
                count.setTextColor(LiveUi.INK);
            }
            if (at < 0) {   // a group
                LiveUi.setFit(name, LiveGroups.NAMES[-at - 1], 15, 9, textWidth());
                count.setText(Ui.plural("plural|one:{n} category|other:{n} categories", groupSize[-at - 1]) + "  ›");
            } else {
                LiveList.Category c = l.categories.get(at);
                LiveUi.setFit(name, c.label, 15, 9, textWidth());
                count.setText(Ui.plural("plural|one:{n} channel|other:{n} channels", c.channels.size()));
            }
            LiveGrid.bind(grid, card, position);
            return card;
        }
    }
}
