package io.freemytv;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/**
 * This fork: FireHome on Fire OS 6 (Android 7.1), which never starts an app's accessibility service, even with the
 * setting written. A small service of our own reads Home from the system's log instead, and Android 7.1 still lets it
 * open a screen, but holds that for 5 s after Home: so FireHome brings the home screen's task forward when it has one,
 * which isn't held. (The TV's own adb could lift the hold, but this adbd turns away connections from the TV itself.)
 * Only with READ_LOGS, granted by adb; undo: pm revoke io.freemytv android.permission.READ_LOGS.
 */
public class FireHomeWatch extends Service {
    static void start(Context c, boolean boot) {
        if (!FireHome.AMAZON || Build.VERSION.SDK_INT >= 26 || !FireHome.logs(c)) return;
        try {
            c.startService(new Intent(c, FireHomeWatch.class).putExtra("boot", boot));
        } catch (RuntimeException e) {
            AppLog.w("fire home: watch not started (" + e.getClass().getSimpleName() + ")");
        }
    }

    // MARK: - The curtain: a plain window over Amazon's home screen for the moment before ours is drawn

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable UNCOVER = FireHomeWatch::uncover;
    private static android.view.View curtain;

    /** Only where drawing over other apps is allowed (adb: appops set io.freemytv SYSTEM_ALERT_WINDOW allow). */
    static void curtain(Context c) {
        if (Build.VERSION.SDK_INT >= 26 || curtain != null || !android.provider.Settings.canDrawOverlays(c)) return;
        android.view.View v = new android.view.View(c);
        v.setBackgroundColor(0xFF0B1433);
        android.view.WindowManager.LayoutParams p = new android.view.WindowManager.LayoutParams(-1, -1,
                android.view.WindowManager.LayoutParams.TYPE_PHONE, android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.OPAQUE);
        p.windowAnimations = 0;
        try {
            c.getSystemService(android.view.WindowManager.class).addView(v, p);
            curtain = v;
            MAIN.postDelayed(UNCOVER, 1500);   // whatever happens to ours, never left up
        } catch (RuntimeException e) {
            AppLog.w("fire home: no curtain (" + e.getClass().getSimpleName() + ")");
        }
    }

    static void uncover() {
        MAIN.removeCallbacks(UNCOVER);
        if (curtain == null) return;
        try {
            curtain.getContext().getSystemService(android.view.WindowManager.class).removeViewImmediate(curtain);
        } catch (RuntimeException ignored) {
        }
        curtain = null;
    }

    /** From the home screen's process: ours is on screen. */
    static void shown(Context c) {
        if (!FireHome.AMAZON || Build.VERSION.SDK_INT >= 26 || !FireHome.logs(c)) return;
        try {
            c.startService(new Intent(c, FireHomeWatch.class).putExtra("shown", true));
        } catch (RuntimeException ignored) {
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        // In the foreground, so the system doesn't end it while a big app plays.
        startForeground(2, new Notification.Builder(this).setSmallIcon(R.drawable.icon).setContentTitle("Free My TV")
                .setPriority(Notification.PRIORITY_MIN).build());
        FireHome.start(this);
        AppLog.w("fire home: watching the log");
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && intent.getBooleanExtra("boot", false)) FireHome.cover(this);
        if (intent != null && intent.getBooleanExtra("shown", false) && curtain != null) {
            MAIN.removeCallbacks(UNCOVER);
            MAIN.postDelayed(UNCOVER, 60);   // its first frame
        }
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }
}
