package io.freemytv;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;

/**
 * This fork: Free My TV as the home screen on Fire TV, without turning anything of Amazon's off. Amazon's launcher
 * keeps the Home button, so the key service (RemoteKeyService, on only while this is wanted) opens ours whenever
 * Amazon's home screen comes to the front (Home, an app closed with Back, the start). Home twice in a row keeps
 * Amazon's (its settings, its profile, its search) until Home is pressed once more or another app comes up.
 * Fire OS shows the service nothing of Home itself: not the key (kept from the key filter), not the "homekey"
 * broadcast (behind an Amazon permission), and Amazon's home already in front sends no window event. The system's log
 * does show each press (Amazon's home started "from uid 0"): with READ_LOGS granted by adb, that is read. Without it,
 * only Amazon's screen coming up is seen.
 * Undo: turn the service off (Settings > Accessibility, or adb).
 */
final class FireHome {
    private FireHome() {}

    /** Fire OS. Here, not HomeMode's, so the small key process never loads that class. */
    static final boolean AMAZON = "Amazon".equalsIgnoreCase(android.os.Build.MANUFACTURER)
            || "Amazon".equalsIgnoreCase(android.os.Build.BRAND);

    /** Up to Android 9 (Fire OS 6 and 7) a start is held for 5 s after Home, but not a task brought to the front. */
    static final boolean BY_TASK = android.os.Build.VERSION.SDK_INT < 29;

    static final String LAUNCHER = "com.amazon.tv.launcher";
    /** Amazon's home coming up twice this close: Home pressed twice. */
    private static final long DOUBLE_MS = 800;
    /** Windows that come and go over Amazon's home screen without leaving it (keyboard, panels, the system). */
    private static final java.util.Set<String> OVER = new java.util.HashSet<>(java.util.Arrays.asList(
            LAUNCHER, "com.amazon.tv.ime", "com.amazon.tv.quicksettings", "com.amazon.tv.quicksettings.ui",
            "com.android.systemui", "android"));

    private static long lastAmazon, lastHome;
    private static boolean amazonKept;
    private static Thread reader;
    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    static boolean logs(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.READ_LOGS) == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** Watches the system log for Home, if allowed to read it. */
    static void start(Context s) {
        if (!AMAZON || reader != null || !logs(s)) return;
        // Fire OS 7, the TV just started: Amazon's home may have come up before the key service, which then sees no window.
        if (s instanceof AccessibilityService && BY_TASK && SystemClock.elapsedRealtime() < 180_000) FireHomeWatch.awaitAmazon(s);
        reader = new Thread(() -> {
            while (true) {
                Process p = null;
                try {
                    p = new ProcessBuilder("logcat", "-T", "1", "-v", "brief", "-s",
                            android.os.Build.VERSION.SDK_INT >= 29 ? "ActivityTaskManager:I" : "ActivityManager:I")
                            .redirectErrorStream(true).start();
                    java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
                    for (String line; (line = in.readLine()) != null; ) {
                        if (pressed(line)) MAIN.post(() -> onHome(s));
                    }
                } catch (Exception e) {
                    AppLog.w("fire home: log not read (" + e.getClass().getSimpleName() + ")");
                } finally {
                    if (p != null) p.destroy();
                }
                try {
                    Thread.sleep(5000);   // logcat ended: again in a moment
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "fire-home");
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * A log line of Home pressed: Amazon's home started "from uid 0"; on Fire OS 6 and 7 (Android 7.1 and 9) by the
     * system (1000), with the flags the button's start has (new task, reset if needed), not those of apps going back
     * to it. Fire OS 6 ends the line with "on display 0", Fire OS 7 with the uid.
     */
    private static boolean pressed(String line) {
        if (!line.contains("START u0") || !line.contains("android.intent.category.HOME") || !line.contains(LAUNCHER + "/")) return false;
        String l = line.trim();
        return l.endsWith("from uid 0") || l.contains("flg=0x10200000 ")
                && (l.endsWith("from uid 1000") || l.contains("from uid 1000 on display 0"));
    }

    /** Home pressed, wherever. Twice in a row keeps Amazon's (the second press brings it); else ours over it. */
    private static void onHome(Context s) {
        long now = SystemClock.elapsedRealtime();
        boolean twice = now - lastHome < DOUBLE_MS;
        lastHome = now;
        amazonKept = twice;
        if (twice) {
            FireHomeWatch.uncover();
            AppLog.w("fire home: Amazon's kept (Home twice)");
            return;
        }
        if (BY_TASK) {   // at once: a second press brings Amazon's back by itself
            cover(s);
            return;
        }
        MAIN.postDelayed(() -> {
            if (!amazonKept && lastHome == now) cover(s);   // not when a second press came meanwhile
        }, 250);
    }

    static void onWindow(AccessibilityService s, AccessibilityEvent e) {
        if (!AMAZON || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence p = e.getPackageName(), k = e.getClassName();
        String pkg = p == null ? "" : p.toString(), cls = k == null ? "" : k.toString();
        if (!pkg.equals(LAUNCHER)) {
            if (!OVER.contains(pkg)) {
                amazonKept = false;   // another app (ours too): Amazon's is covered again
                skipCover();
            }
            return;
        }
        if (!cls.startsWith(LAUNCHER + ".ui.HomeActivity")) {
            // Another of Amazon's screens right after its home (Fire TV's settings go through the home screen to
            // MainSettingsActivity): that's where it was going, so not covered. A view or dialog inside it: nothing.
            if (cls.endsWith("Activity")) skipCover();
            return;
        }
        if (amazonKept) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastHome < 1500) return;   // Home, seen in the log: decided there
        boolean twice = now - lastAmazon < DOUBLE_MS;
        lastAmazon = now;
        if (twice) {
            amazonKept = true;
            AppLog.w("fire home: Amazon's kept (Home twice)");
            return;
        }
        // A moment later, unless another screen came instead (see above).
        skipCover();
        windowCover = () -> {
            windowCover = null;
            cover(s);
        };
        MAIN.postDelayed(windowCover, 400);
    }

    private static Runnable windowCover;

    private static void skipCover() {
        if (windowCover != null) MAIN.removeCallbacks(windowCover);
        windowCover = null;
    }

    /** Up to Android 9: our home screen's task brought to the front, if it has one (FireHomeWatch says why). */
    private static boolean forward(Context s) {
        for (android.app.ActivityManager.AppTask t : s.getSystemService(android.app.ActivityManager.class).getAppTasks()) {
            android.app.ActivityManager.RecentTaskInfo i = t.getTaskInfo();
            if (i.id == -1 || i.baseActivity == null
                    || !FireHomeActivity.class.getName().equals(i.baseActivity.getClassName())) continue;
            FireHomeWatch.curtain(s);
            t.moveToFront();
            AppLog.w("fire home: ours brought over Amazon's");
            return true;
        }
        return false;
    }

    static void cover(Context s) {
        try {
            if (BY_TASK && forward(s)) return;
            Intent i = new Intent(s, FireHomeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            s.startActivity(i);
            AppLog.w("fire home: ours over Amazon's");
        } catch (RuntimeException ex) {
            AppLog.w("fire home: not opened (" + ex.getClass().getSimpleName() + ")");
        }
    }
}
