package io.freemytv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import java.util.Collections;
import java.util.List;

/**
 * Live TV (this fork): plays one channel full screen with Media3 (ExoPlayer). ▲ ▼ and CH+ CH- change channel within
 * the category; OK shows the channel's name, what's on and "Open in VLC"; Back returns to the grid on this channel.
 */
public class LivePlayerActivity extends Activity {
    static final String EXTRA_CHANNEL = "channel";
    private static final long INFO_FOR = 5000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private SurfaceView surface;
    private LinearLayout info;
    private TextView name, now, error;
    private Button vlc;
    private ProgressBar spinner;
    private ExoPlayer player;
    private List<LiveList.Channel> channels = Collections.emptyList();
    private int index;
    private boolean asHls;   // the stream didn't open as it was: tried again as HLS
    private int videoW, videoH;
    private float videoRatio = 1;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Ui.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LiveList list = LiveList.cached(this);
        int category = getIntent().getIntExtra(LiveTvActivity.EXTRA_CATEGORY, 0);
        if (list != null) channels = list.channels(category);
        index = saved != null ? saved.getInt(EXTRA_CHANNEL) : getIntent().getIntExtra(EXTRA_CHANNEL, 0);
        if (channels.isEmpty() || index < 0 || index >= channels.size()) {
            finish();   // the process was restarted: the grid loads the list again
            return;
        }

        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        surface = new SurfaceView(this);
        root.addView(surface, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitVideo());

        spinner = new ProgressBar(this);
        root.addView(spinner, new FrameLayout.LayoutParams(LiveUi.dp(this, 64), LiveUi.dp(this, 64), Gravity.CENTER));

        info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        int pad = LiveUi.dp(this, 48);
        info.setPadding(pad, LiveUi.dp(this, 90), pad, LiveUi.dp(this, 40));
        info.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, new int[] {0xE6000000, 0x00000000}));
        name = LiveUi.text(this, 34, LiveUi.INK, true);
        now = LiveUi.text(this, 21, LiveUi.INK, false);
        error = LiveUi.text(this, 20, 0xFFFFC266, false);
        TextView hint = LiveUi.text(this, 16, LiveUi.DIM, false);
        hint.setText(Ui.tr("▲ ▼ change channel · Back: the grid"));
        vlc = new Button(this);
        vlc.setText(Ui.tr("Open in VLC"));
        vlc.setAllCaps(false);
        vlc.setOnClickListener(v -> {
            LiveUi.openInVlc(this, channels.get(index));
        });
        info.addView(name);
        info.addView(now);
        info.addView(error);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, LiveUi.dp(this, 14), 0, 0);
        row.addView(vlc);
        hint.setPadding(LiveUi.dp(this, 24), 0, 0, 0);
        row.addView(hint);
        info.addView(row);
        root.addView(info, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        setContentView(root);
        result();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(EXTRA_CHANNEL, index);
    }

    @Override protected void onStart() {
        super.onStart();
        if (channels.isEmpty()) return;
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(LiveStore.USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(15_000);
        player = new ExoPlayer.Builder(this)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(this, http)))
                .build();
        player.setVideoSurfaceView(surface);
        player.addListener(listener);
        tune(false);
    }

    @Override protected void onStop() {
        super.onStop();
        handler.removeCallbacksAndMessages(null);
        if (player != null) {
            player.removeListener(listener);
            player.release();
            player = null;
        }
    }

    private final Player.Listener listener = new Player.Listener() {
        @Override public void onVideoSizeChanged(VideoSize size) {
            if (size.width <= 0 || size.height <= 0) return;
            videoW = size.width;
            videoH = size.height;
            videoRatio = size.pixelWidthHeightRatio > 0 ? size.pixelWidthHeightRatio : 1;
            fitVideo();
        }

        @Override public void onPlaybackStateChanged(int state) {
            spinner.setVisibility(state == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
            if (state == Player.STATE_READY) error.setVisibility(View.GONE);
        }

        @Override public void onPlayerError(PlaybackException e) {
            if (player == null) return;
            if (e.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition();
                player.prepare();
                return;
            }
            // An address without .m3u8 that serves HLS: the player can't tell, so once more as HLS.
            if (!asHls && (e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED
                    || e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED)) {
                tune(true);
                return;
            }
            spinner.setVisibility(View.GONE);
            error.setText(Ui.trf("This channel didn't open ({error}). Try VLC.", "error", e.getErrorCodeName()));
            error.setVisibility(View.VISIBLE);
            showInfo(true);
        }
    };

    /** Plays channels[index] (as HLS when asked), and says which one it is. */
    private void tune(boolean hls) {
        asHls = hls;
        LiveList.Channel ch = channels.get(index);
        videoW = videoH = 0;
        error.setVisibility(View.GONE);
        MediaItem.Builder item = new MediaItem.Builder().setUri(ch.url);
        if (hls || ch.url.toLowerCase(java.util.Locale.ROOT).contains(".m3u8")) item.setMimeType(MimeTypes.APPLICATION_M3U8);
        player.setMediaItem(item.build());
        player.setPlayWhenReady(true);
        player.prepare();
        if (!hls) showInfo(false);
    }

    /** The channel's name and what's on, for a few seconds; with focus: on "Open in VLC", until a key moves on. */
    private void showInfo(boolean focus) {
        LiveList.Channel ch = channels.get(index);
        name.setText(Ui.trf("{n}. {name}", "n", index + 1, "name", ch.name));
        now.setText(ch.now != null ? ch.now : "");
        now.setVisibility(ch.now != null ? View.VISIBLE : View.GONE);
        info.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideInfo);
        if (focus) vlc.requestFocus();
        else handler.postDelayed(hideInfo, INFO_FOR);
    }

    private final Runnable hideInfo = () -> {
        if (error.getVisibility() != View.VISIBLE) info.setVisibility(View.GONE);
    };

    private void zap(int by) {
        if (channels.size() < 2) return;
        index = (index + by + channels.size()) % channels.size();
        result();
        if (player != null) tune(false);
    }

    /** What the grid gets back: the channel to focus. */
    private void result() {
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_CHANNEL, index));
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
                if (down) zap(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_CHANNEL_UP:
                if (down) zap(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_INFO:
                if (info.getVisibility() == View.VISIBLE && vlc.isFocused()) break;   // OK on the button
                if (down && e.getRepeatCount() == 0) showInfo(true);
                return true;
            default:
                break;
        }
        return super.dispatchKeyEvent(e);
    }

    /** The picture as large as fits, at its own shape (black bars, never stretched). */
    private void fitVideo() {
        if (root == null) return;
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        int fw = w, fh = h;
        if (videoW > 0 && videoH > 0) {
            float aspect = videoW * videoRatio / videoH;
            if (w / (float) h > aspect) fw = Math.round(h * aspect);
            else fh = Math.round(w / aspect);
        }
        if (lp.width == fw && lp.height == fh) return;
        lp.width = fw;
        lp.height = fh;
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
    }
}
