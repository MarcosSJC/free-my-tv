package io.freemytv;

/**
 * The home screen when opened as an app on Fire TV (where Amazon keeps the Home button). Unlike {@link HomeActivity},
 * its manifest entry omits {@code resumeWhilePausing}: on Fire OS that attribute on a non-HOME activity leaves window
 * focus on the pausing launcher and drops remote key events.
 */
public class FireHomeActivity extends HomeActivity {
    @Override protected void onCreate(android.os.Bundle state) {
        super.onCreate(state);
        FireHomeWatch.start(this, false);
    }

    @Override protected void onResume() {
        super.onResume();
        if (android.os.Build.VERSION.SDK_INT < 26) overridePendingTransition(0, 0);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) FireHomeWatch.shown(this);
    }
}
