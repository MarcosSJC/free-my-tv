package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * This fork: the tables the games panel turns to, from ESPN's public standings: the Brasileirão's, Formula 1's drivers
 * and its constructors. Nothing is sent but the league. The last answer is kept on disk and shows at once.
 */
final class Standings {
    static final int LEAGUE = 0, DRIVERS = 1, CONSTRUCTORS = 2, TABLES = 3;
    private static final String BASE = "https://site.api.espn.com/apis/v2/sports/", KEPT = "standings.json";
    private static final long EVERY = 30 * 60_000L, EVERY_LIVE = 2 * 60_000L;
    /** ESPN's names of the Brasileirão's columns: points, played, won, drawn, lost, goal difference. */
    private static final String[] COLUMNS = {"points", "gamesPlayed", "wins", "ties", "losses", "pointDifferential"};

    static final class Row {
        String id = "", name = "", logoUrl = "";
        int rank, color;   // color: a constructor's, 0 for none
        String[] values = new String[0];
        volatile Bitmap logo;
    }

    static final class Table {
        String season = "";
        List<Row> rows = Collections.emptyList();
    }

    private static Standings instance;

    static synchronized Standings get() {
        if (instance == null) instance = new Standings();
        return instance;
    }

    private volatile Table[] tables = {new Table(), new Table(), new Table()};
    private volatile long loadedAt;
    private final AtomicBoolean busy = new AtomicBoolean();
    private boolean restored;

    Table table(int which) {
        return tables[which];
    }

    long loadedAt() {
        return loadedAt;
    }

    boolean loading() {
        return busy.get();
    }

    /** Off the UI thread: the kept tables first, then ESPN's if they're old (or now: the refresh button). */
    void refresh(Context context, boolean now, Runnable changed) {
        if (!busy.compareAndSet(false, true)) return;
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                File kept = new File(app.getCacheDir(), KEPT);
                if (!restored) {
                    restored = true;
                    restore(kept);
                    if (loadedAt != 0) changed.run();
                }
                long age = System.currentTimeMillis() - loadedAt;
                if (now || age < 0 || age > (Games.get().busyMinute() ? EVERY_LIVE : EVERY)) {
                    String league = read("soccer/bra.1/standings"), f1 = read("racing/f1/standings");
                    if (take(league, f1)) {
                        if (league != null && f1 != null) loadedAt = System.currentTimeMillis();
                        changed.run();
                        if (loadedAt != 0 && league != null && f1 != null) keep(kept, league, f1);
                    }
                }
                logos(app, false);
                changed.run();
                logos(app, true);
            } catch (Throwable e) {   // never take the home screen down
                AppLog.w("standings: " + e.getClass().getSimpleName());
            } finally {
                busy.set(false);
                changed.run();
            }
        }, "Standings");
        t.setDaemon(true);
        t.start();
    }

    private static String read(String path) {
        try {
            return Games.fetch(BASE + path);
        } catch (Exception e) {
            AppLog.w("standings: " + path + " not read (" + e.getClass().getSimpleName() + ")");
            return null;
        }
    }

    /** The answers that can be read replace their tables; the others stay. True if any did. */
    private boolean take(String league, String f1) {
        Table[] next = tables.clone();
        boolean any = false;
        try {
            if (league != null) {
                next[LEAGUE] = parse(new JSONObject(league).getJSONArray("children").getJSONObject(0), LEAGUE);
                any = true;
            }
        } catch (Exception e) {
            AppLog.w("standings: league " + e.getClass().getSimpleName());
        }
        try {
            if (f1 != null) {
                JSONArray both = new JSONObject(f1).getJSONArray("children");
                for (int i = 0; i < both.length(); i++) {
                    JSONObject o = both.getJSONObject(i);
                    int which = o.optString("name").startsWith("Constructor") ? CONSTRUCTORS : DRIVERS;
                    next[which] = parse(o, which);
                }
                any = true;
            }
        } catch (Exception e) {
            AppLog.w("standings: f1 " + e.getClass().getSimpleName());
        }
        tables = next;
        return any;
    }

    private Table parse(JSONObject o, int which) throws Exception {
        JSONObject s = o.getJSONObject("standings");
        Table t = new Table();
        t.season = s.optString("season");
        List<Row> rows = new ArrayList<>();
        JSONArray entries = s.optJSONArray("entries");
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject e = entries.getJSONObject(i);
            JSONObject who = e.optJSONObject(which == DRIVERS ? "athlete" : "team");
            if (who == null) continue;
            Row r = new Row();
            r.id = who.optString("id");
            r.name = who.optString("shortDisplayName", who.optString("displayName"));
            r.rank = (int) number(e, "rank");
            if (which == LEAGUE) {
                JSONArray logos = who.optJSONArray("logos");
                if (logos != null && logos.length() > 0) r.logoUrl = logos.getJSONObject(0).optString("href");
                r.values = new String[COLUMNS.length];
                for (int c = 0; c < COLUMNS.length; c++) r.values[c] = text(e, COLUMNS[c]);
            } else {
                JSONObject flag = who.optJSONObject("flag");
                if (flag != null) r.logoUrl = flag.optString("href");
                if (who.optString("color").matches("[0-9A-Fa-f]{6}")) r.color = 0xFF000000 | Integer.parseInt(who.optString("color"), 16);
                r.values = new String[] {text(e, which == DRIVERS ? "championshipPts" : "points"), ""};
            }
            rows.add(r);
        }
        Collections.sort(rows, (a, b) -> Integer.compare(a.rank == 0 ? 999 : a.rank, b.rank == 0 ? 999 : b.rank));
        if (which != LEAGUE && !rows.isEmpty()) {   // how far behind the leader
            double lead = points(rows.get(0));
            for (int i = 1; i < rows.size(); i++) {
                double d = lead - points(rows.get(i));
                rows.get(i).values[1] = "\u2212" + (d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d));
            }
        }
        t.rows = Collections.unmodifiableList(rows);
        return t;
    }

    private static double points(Row r) {
        try {
            return Double.parseDouble(r.values[0]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static JSONObject stat(JSONObject entry, String name) {
        JSONArray stats = entry.optJSONArray("stats");
        for (int i = 0; stats != null && i < stats.length(); i++) {
            JSONObject s = stats.optJSONObject(i);
            if (s != null && name.equals(s.optString("name"))) return s;
        }
        return new JSONObject();
    }

    private static String text(JSONObject entry, String name) {
        String s = stat(entry, name).optString("displayValue").trim();
        return s.isEmpty() ? "0" : s.replace('-', '\u2212');
    }

    private static double number(JSONObject entry, String name) {
        return stat(entry, name).optDouble("value", 0);
    }

    private void logos(Context app, boolean network) {
        for (int which = LEAGUE; which <= DRIVERS; which++) {
            for (Row r : tables[which].rows) {
                if (r.logo != null || r.logoUrl.isEmpty()) continue;
                String file = r.logoUrl.substring(r.logoUrl.lastIndexOf('/') + 1).replace(".png", "");
                r.logo = Games.get().crest(app, which == DRIVERS ? "flag" + file : r.id, r.logoUrl, network);
            }
        }
    }

    private void keep(File f, String league, String f1) throws Exception {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(new JSONObject().put("at", loadedAt).put("league", league).put("f1", f1).toString().getBytes(StandardCharsets.UTF_8));
        }
        tmp.renameTo(f);
    }

    private void restore(File f) {
        if (!f.exists()) return;
        try {
            JSONObject o = new JSONObject(Ui.read(f));
            if (take(o.getString("league"), o.getString("f1"))) loadedAt = o.optLong("at");
        } catch (Exception e) {
            AppLog.w("standings: kept ones not read");
        }
    }
}
