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

    private GridView grid;
    private TextView subtitle, message;
    private LiveList list;
    private int generation;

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
        grid = new GridView(this);
        grid.setNumColumns(4);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        int gap = LiveUi.dp(this, 24);
        grid.setHorizontalSpacing(gap);
        grid.setVerticalSpacing(gap);
        grid.setPadding(LiveUi.dp(this, 16), LiveUi.dp(this, 24), LiveUi.dp(this, 16), LiveUi.dp(this, 32));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0));
        LiveGrid.wire(grid);
        grid.setOnItemClickListener((parent, view, position, id) -> openCategory(position));
        column.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(column);
        message = LiveUi.message(this);
        message.setPadding(pad * 2, 0, pad * 2, 0);
        root.addView(message, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(root);
        load(false);
    }

    @Override protected void onResume() {
        super.onResume();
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
        subtitle.setText(Ui.plural("plural|one:{n} category|other:{n} categories", l.categories.size()) + " · "
                + Ui.plural("plural|one:{n} channel|other:{n} channels", channels));
        int was = grid.getSelectedItemPosition();
        grid.setAdapter(new Categories(l));
        if (was > 0 && was < l.categories.size()) grid.setSelection(was);
        grid.requestFocus();
    }

    private void openCategory(int position) {
        if (list == null || position >= list.categories.size()) return;
        startActivity(new Intent(this, LiveChannelsActivity.class).putExtra(EXTRA_CATEGORY, position));
    }

    private final class Categories extends BaseAdapter {
        private final LiveList l;

        Categories(LiveList l) {
            this.l = l;
        }

        @Override public int getCount() {
            return l.categories.size();
        }

        @Override public Object getItem(int position) {
            return l.categories.get(position);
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
                int p = LiveUi.dp(LiveTvActivity.this, 28);
                card.setPadding(p, p / 2, p, p / 2);
                card.setBackground(LiveUi.round(LiveUi.CARD, LiveUi.dp(LiveTvActivity.this, 20)));
                card.setLayoutParams(new GridView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        LiveUi.dp(LiveTvActivity.this, 150)));
                name = LiveUi.text(LiveTvActivity.this, 26, LiveUi.INK, true);
                name.setMaxLines(2);
                name.setEllipsize(TextUtils.TruncateAt.END);
                count = LiveUi.text(LiveTvActivity.this, 18, LiveUi.DIM, false);
                card.addView(name);
                card.addView(count);
                card.setTag(LiveUi.R_TEXTS, new TextView[] {name, count});
            } else {
                TextView[] t = (TextView[]) card.getTag(LiveUi.R_TEXTS);
                name = t[0];
                count = t[1];
            }
            LiveList.Category c = l.categories.get(position);
            name.setText(c.name);
            count.setText(Ui.plural("plural|one:{n} channel|other:{n} channels", c.channels.size()));
            LiveGrid.bind(grid, card, position);
            return card;
        }
    }
}
