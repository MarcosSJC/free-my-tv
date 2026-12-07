package io.freemytv;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.View;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;

/**
 * Live TV (this fork), second level: one category's channels in a grid, each with its logo (tvg-logo), its name and,
 * with a guide, what's on now. OK plays it (LivePlayerActivity), holding OK opens it in VLC. Back from the player lands
 * on the channel that played; Back here goes to the categories.
 */
public class LiveChannelsActivity extends Activity {
    private static final int PLAY = 1;

    private GridView grid;
    private TextView title, subtitle, message;
    private int category;
    private List<LiveList.Channel> channels = Collections.emptyList();
    private LiveList list;
    private Channels adapter;
    private boolean guideLoading;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.init(this);
        category = getIntent().getIntExtra(LiveTvActivity.EXTRA_CATEGORY, 0);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(LiveUi.BG);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        int pad = LiveUi.dp(this, 48);
        column.setPadding(pad, LiveUi.dp(this, 36), pad, 0);
        title = LiveUi.text(this, 34, LiveUi.INK, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        column.addView(title);
        subtitle = LiveUi.text(this, 18, LiveUi.DIM, false);
        column.addView(subtitle);
        LiveUi.header(this, column, title, subtitle);
        grid = new GridView(this);
        grid.setNumColumns(8);
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        int gap = LiveUi.dp(this, 12);
        grid.setHorizontalSpacing(gap);
        grid.setVerticalSpacing(gap);
        grid.setPadding(LiveUi.dp(this, 10), LiveUi.dp(this, 14), LiveUi.dp(this, 10), LiveUi.dp(this, 24));
        grid.setClipToPadding(false);
        grid.setSelector(new android.graphics.drawable.ColorDrawable(0));
        LiveGrid.wire(grid);
        grid.setOnItemClickListener((parent, view, position, id) -> play(position));
        grid.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < channels.size()) LiveUi.openInVlc(this, channels.get(position));
            return true;
        });
        column.addView(grid, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(column);
        String from = getIntent().getStringExtra(LiveTvActivity.EXTRA_GROUP);
        if (from != null) LiveUi.showBackdrop(LiveUi.addBackdrop(this, root), LiveUi.groupPicture(this, from));
        message = LiveUi.message(this);
        root.addView(message, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        setContentView(root);
        list = LiveList.cached(this);
        if (list != null && !held()) show();
        else reload();   // this fork: also films and series not read yet (LiveList.INDEX)   // the process was restarted while this screen was in the background
    }

    @Override protected void onResume() {
        super.onResume();
        if (list != null && list.guideStale()) loadGuide();
    }

    private void reload() {
        message.setText(Ui.tr("Loading the channel list…"));
        message.setVisibility(View.VISIBLE);
        new Thread(() -> {
            LiveList got;
            try {
                LiveList l = LiveList.load(this, false);
                got = category < l.categories.size() && l.categories.get(category).held ? LiveList.loadAll(this) : l;
            } catch (Exception e) {
                String why = Ui.trf("Couldn't open the list: {error}.", "error", LiveStore.why(e));
                runOnUiThread(() -> message.setText(why));
                return;
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                list = got;
                show();
            });
        }, "LiveList").start();
    }

    private boolean held() {
        return category < list.categories.size() && list.categories.get(category).held;
    }

    private void show() {
        message.setVisibility(View.GONE);
        if (category >= list.categories.size()) {
            finish();
            return;
        }
        LiveList.Category c = list.categories.get(category);
        channels = c.channels;
        title.setText(c.label);
        subtitle.setText(Ui.plural("plural|one:{n} channel|other:{n} channels", channels.size())
                + "  ·  " + Ui.tr("OK: watch · hold OK: open in VLC"));
        adapter = new Channels();
        grid.setAdapter(adapter);
        grid.requestFocus();
        if (list.guideStale()) loadGuide();
    }

    private void loadGuide() {
        if (guideLoading || list == null) return;
        guideLoading = true;
        LiveList l = list;
        new Thread(() -> {
            l.loadGuide();
            runOnUiThread(() -> {
                guideLoading = false;
                if (!isDestroyed() && adapter != null) adapter.notifyDataSetChanged();
            });
        }, "LiveGuide").start();
    }

    private void play(int position) {
        if (position >= channels.size()) return;
        startActivityForResult(new Intent(this, LivePlayerActivity.class)
                .putExtra(LiveTvActivity.EXTRA_CATEGORY, category)
                .putExtra(LivePlayerActivity.EXTRA_CHANNEL, position), PLAY);
    }

    /** Back from the player: the focus on the channel it ended on (it may have changed with ▲ ▼). */
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PLAY || data == null) return;
        int at = data.getIntExtra(LivePlayerActivity.EXTRA_CHANNEL, -1);
        if (at >= 0 && at < channels.size()) {
            grid.setSelection(at);
            grid.requestFocus();
        }
    }

    private final class Channels extends BaseAdapter {
        @Override public int getCount() {
            return channels.size();
        }

        @Override public Object getItem(int position) {
            return channels.get(position);
        }

        @Override public long getItemId(int position) {
            return position;
        }

        @Override public View getView(int position, View view, ViewGroup parent) {
            LinearLayout card = (LinearLayout) view;
            TextView name, now;
            ImageView logo;
            if (card == null) {
                card = new LinearLayout(LiveChannelsActivity.this);
                card.setOrientation(LinearLayout.VERTICAL);
                int p = LiveUi.dp(LiveChannelsActivity.this, 8);
                card.setPadding(p, p, p, p);
                card.setBackground(LiveUi.round(LiveUi.CARD, LiveUi.dp(LiveChannelsActivity.this, 12)));
                card.setLayoutParams(new GridView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        LiveUi.dp(LiveChannelsActivity.this, 128)));
                logo = new ImageView(LiveChannelsActivity.this);
                logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
                int lp = LiveUi.dp(LiveChannelsActivity.this, 5);
                logo.setPadding(lp, lp, lp, lp);
                logo.setBackground(LiveUi.round(0x14FFFFFF, LiveUi.dp(LiveChannelsActivity.this, 8)));
                card.addView(logo, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        LiveUi.dp(LiveChannelsActivity.this, 54)));
                name = LiveUi.fitText(LiveChannelsActivity.this, 12, 8, 3);
                name.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
                np.topMargin = LiveUi.dp(LiveChannelsActivity.this, 4);
                now = LiveUi.text(LiveChannelsActivity.this, 10, LiveUi.DIM, false);
                now.setSingleLine(true);
                now.setEllipsize(TextUtils.TruncateAt.END);
                now.setGravity(Gravity.CENTER_HORIZONTAL);
                card.addView(name, np);
                card.addView(now);
                card.setTag(LiveUi.R_TEXTS, new TextView[] {name, now});
                card.setTag(LiveUi.R_POSITION, logo);
            } else {
                TextView[] t = (TextView[]) card.getTag(LiveUi.R_TEXTS);
                name = t[0];
                now = t[1];
                logo = (ImageView) card.getTag(LiveUi.R_POSITION);
            }
            LiveList.Channel ch = channels.get(position);
            int w = grid.getColumnWidth();
            LiveUi.setFit(name, ch.name, 12, 8, w <= 0 ? 0 : w - 2 * LiveUi.dp(LiveChannelsActivity.this, 8));
            String on = ch.now;
            now.setText(on != null ? on : "");
            now.setVisibility(on != null ? View.VISIBLE : View.GONE);
            // No logo in the list: no empty box, the name takes the card.
            logo.setVisibility(ch.logo.isEmpty() ? View.GONE : View.VISIBLE);
            LiveUi.logo(logo, ch.logo, 0);
            LiveGrid.bind(grid, card, position);
            return card;
        }
    }
}
