package io.freemytv;

import android.content.Context;
import android.os.SystemClock;
import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Live TV (this fork): the channel list (M3U) read into categories (group-title), and what's on now from its guide
 * (XMLTV at url-tvg / x-tvg-url), for the :live process. Loaded off the UI thread; the last list is kept in the cache
 * folder, so the tab still opens when the server doesn't answer.
 */
final class LiveList {
    static final String CACHE = "live.m3u", CACHE_FOR = "live.m3u.for";
    /**
     * This fork: a short copy of the list, written after each full read: every category in order, with the channels of
     * all but films and series (of those, only how many). A list of hundreds of thousands of films and series takes
     * seconds and over 100 MB to read; on a small box (Fire TV) the system ends the process soon after Home, so each
     * return read it all again. The live channels now come from this, and the films and series only when opened.
     */
    static final String INDEX = "live.idx";
    private static final long FRESH_MS = 6 * 3600_000L, GUIDE_FRESH_MS = 3600_000L;

    static final class Channel {
        String name = "", logo = "", group = "", tvgId = "", tvgName = "", url = "";
        /** What's on now, from the guide; null until it's read (or without a guide). */
        volatile String now;
    }

    /** What a category holds, for the filters at the top of the categories (LiveTvActivity). */
    static final int LIVE = 0, MOVIES = 1, SERIES = 2, OTHER = 3, KINDS = 4;

    static final class Category {
        final String name;
        final List<Channel> channels = new ArrayList<>();
        int kind = OTHER;
        /** The name shown: without the kind's word when the name starts with it ("Canais | Argentina" -> "Argentina"). */
        String label;
        /** This fork: films and series read from the short copy (INDEX) have only their count, until loadAll. */
        boolean held;
        int count;

        int size() {
            return held ? count : channels.size();
        }

        Category(String name) {
            this.name = name;
        }
    }

    final List<Category> categories = new ArrayList<>();
    final List<String> guides = new ArrayList<>();
    private volatile long guideAt;

    // The list of this process, and the address it came from.
    private static LiveList current;
    private static String currentFor;
    private static long loadedAt;

    /** The list now, if one was read in this process for the address saved now. */
    static synchronized LiveList cached(Context c) {
        return current != null && LiveStore.url(c).equals(currentFor) ? current : null;
    }

    /** Told (on the loading thread) when a newer list, fetched in the background, took the old one's place. */
    static volatile Runnable onNewer;
    private static final java.util.concurrent.atomic.AtomicBoolean REFRESHING = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Off the UI thread. The list read in this process, else the copy on disk, at once, however old: a list older than
     * 6 hours is fetched again in the background (onNewer says when it's there), never waited for. Only without a copy
     * of this address (the first time, or a new address), or with force (Menu), does this wait for the download.
     */
    static LiveList load(Context c, boolean force) throws IOException {
        String url = LiveStore.url(c);
        if (url.isEmpty()) throw new IOException("no list");
        synchronized (LiveList.class) {
            if (!force && current != null && url.equals(currentFor)) {
                refreshIfOld(c, url);
                return current;
            }
        }
        File cache = new File(c.getCacheDir(), CACHE), cacheFor = new File(c.getCacheDir(), CACHE_FOR);
        boolean sameList = cache.exists() && Integer.toHexString(url.hashCode()).equals(read(cacheFor));
        if (!force && sameList) {
            long t0 = SystemClock.elapsedRealtime();
            LiveList quick = readIndex(c, cache);
            if (quick != null && !quick.categories.isEmpty()) {
                AppLog.w("live tv: short copy read in " + (SystemClock.elapsedRealtime() - t0) + " ms (" + quick.size()
                        + " entries)");
                keep(quick, url, cache.lastModified());
                refreshIfOld(c, url);
                return quick;
            }
            LiveList list = parse(new FileInputStream(cache));
            AppLog.w("live tv: copy read in " + (SystemClock.elapsedRealtime() - t0) + " ms (" + (cache.length() / 1024) + " KB, "
                    + list.size() + " entries)");
            if (!list.categories.isEmpty()) {
                writeIndex(c, list, cache);
                keep(list, url, cache.lastModified());
                refreshIfOld(c, url);
                return list;
            }
        }
        return download(c, url, sameList);
    }

    /** The list on screen is over 6 hours old: a new one in the background, one fetch at a time. */
    private static void refreshIfOld(Context c, String url) {
        if (System.currentTimeMillis() - loadedAt < FRESH_MS || !REFRESHING.compareAndSet(false, true)) return;
        Context app = c.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                download(app, url, true);
                Runnable r = onNewer;
                if (r != null) r.run();
            } catch (Throwable e) {   // the old list stays; the next open tries again
                AppLog.w("live tv: background update failed (" + LiveStore.why(e instanceof Exception ? (Exception) e : new IOException()) + ")");
            } finally {
                REFRESHING.set(false);
            }
        }, "LiveListUpdate");
        t.setDaemon(true);
        t.start();
    }

    /** Downloads the list, reads it and keeps a copy; the copy (if of this address) when the server fails. */
    private static LiveList download(Context c, String url, boolean sameList) throws IOException {
        File cache = new File(c.getCacheDir(), CACHE), cacheFor = new File(c.getCacheDir(), CACHE_FOR);
        LiveList list;
        try {
            File tmp = new File(c.getCacheDir(), CACHE + ".tmp");
            long t0 = SystemClock.elapsedRealtime();
            try (InputStream in = LiveStore.open(url, 30_000); OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            long t1 = SystemClock.elapsedRealtime();
            list = parse(new FileInputStream(tmp));
            AppLog.w("live tv: list downloaded in " + (t1 - t0) + " ms (" + (tmp.length() / 1024) + " KB), read in "
                    + (SystemClock.elapsedRealtime() - t1) + " ms (" + list.size() + " entries)");
            if (list.categories.isEmpty()) throw new IOException("empty list");
            tmp.renameTo(cache);
            try (OutputStream out = new FileOutputStream(cacheFor)) {
                out.write(Integer.toHexString(url.hashCode()).getBytes(StandardCharsets.UTF_8));
            }
            writeIndex(c, list, cache);
            keep(list, url, System.currentTimeMillis());
        } catch (IOException e) {
            // The server failed: the last list from the same address, if there is one.
            if (!sameList) throw e;
            list = parse(new FileInputStream(cache));
            keep(list, url, cache.lastModified());
        }
        return list;
    }

    private static synchronized void keep(LiveList list, String url, long at) {
        if (list.guides.isEmpty()) {   // no guide announced: an Xtream server's own, if the address is one
            String g = xtreamGuide(url);
            if (g != null) {
                list.guides.add(g);
                list.guessedGuide = true;
            }
        }
        current = list;
        currentFor = url;
        loadedAt = at;
    }

    /** The guide wasn't announced by the list but taken from its Xtream address (for the log). */
    boolean guessedGuide;

    /**
     * An Xtream server's guide (XMLTV at /xmltv.php with the same user and password), from a list address of the kinds
     * they give: /playlist/USER/PASS/..., or /get.php?username=USER&password=PASS. Null for any other address. Read on
     * the TV only, and never logged (it holds the password).
     */
    static String xtreamGuide(String url) {
        try {
            java.net.URL u = new java.net.URL(url);
            String user = null, pass = null, path = u.getPath() == null ? "" : u.getPath();
            String[] parts = path.split("/");
            for (int i = 0; i + 2 < parts.length; i++) {
                if (parts[i].equals("playlist")) {
                    user = parts[i + 1];
                    pass = parts[i + 2];
                    break;
                }
            }
            if (user == null && path.endsWith("get.php") && u.getQuery() != null) {
                for (String kv : u.getQuery().split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq <= 0) continue;
                    String k = kv.substring(0, eq), v = kv.substring(eq + 1);
                    if (k.equals("username")) user = v;
                    else if (k.equals("password")) pass = v;
                }
            }
            if (user == null || pass == null || user.isEmpty() || pass.isEmpty()) return null;
            String port = u.getPort() < 0 ? "" : ":" + u.getPort();
            return u.getProtocol() + "://" + u.getHost() + port + "/xmltv.php?username=" + user + "&password=" + pass;
        } catch (Exception e) {
            return null;
        }
    }

    /** Off the UI thread: the films and series too, when the list now came from the short copy. Same list, filled in. */
    static LiveList loadAll(Context c) throws IOException {
        LiveList l;
        synchronized (LiveList.class) {
            l = current;
        }
        if (l == null) l = load(c, false);
        synchronized (l.filling) {   // not the list's own lock: loadGuide holds that while it downloads
            if (!l.partial()) return l;
            long t0 = SystemClock.elapsedRealtime();
            LiveList full = parse(new FileInputStream(new File(c.getCacheDir(), CACHE)));
            Map<String, Category> byName = new HashMap<>();
            for (Category f : full.categories) byName.put(f.kind + "\t" + f.name, f);
            for (Category cat : l.categories) {
                if (!cat.held) continue;
                Category f = byName.get(cat.kind + "\t" + cat.name);
                if (f != null) cat.channels.addAll(f.channels);
                cat.held = false;
            }
            AppLog.w("live tv: films and series read in " + (SystemClock.elapsedRealtime() - t0) + " ms");
            return l;
        }
    }

    private final Object filling = new Object();

    boolean partial() {
        for (Category cat : categories) if (cat.held) return true;
        return false;
    }

    /** The short copy (INDEX) of this list, written beside the full one; a failure only costs the next start's speed. */
    private static void writeIndex(Context c, LiveList list, File cache) {
        File idx = new File(c.getCacheDir(), INDEX), tmp = new File(c.getCacheDir(), INDEX + ".tmp");
        try (java.io.Writer w = new java.io.BufferedWriter(new java.io.OutputStreamWriter(new FileOutputStream(tmp),
                StandardCharsets.UTF_8), 64 * 1024)) {
            w.write("FMTV1\t" + cache.length() + "\t" + cache.lastModified() + "\n");
            for (String g : list.guides) w.write("G\t" + clean(g) + "\n");
            for (Category cat : list.categories) {
                boolean hold = cat.kind == MOVIES || cat.kind == SERIES;
                w.write("C\t" + cat.kind + "\t" + cat.size() + "\t" + (hold ? 1 : 0) + "\t" + clean(cat.name) + "\t"
                        + clean(cat.label) + "\n");
                if (hold) continue;
                for (Channel ch : cat.channels) {
                    w.write("H\t" + clean(ch.name) + "\t" + clean(ch.logo) + "\t" + clean(ch.group) + "\t"
                            + clean(ch.tvgId) + "\t" + clean(ch.tvgName) + "\t" + clean(ch.url) + "\n");
                }
            }
        } catch (IOException e) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(idx)) tmp.delete();
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** The short copy, if it was written from this very copy of the list; else null. */
    private static LiveList readIndex(Context c, File cache) {
        File idx = new File(c.getCacheDir(), INDEX);
        if (!idx.exists()) return null;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(idx), StandardCharsets.UTF_8),
                64 * 1024)) {
            String head = r.readLine();
            if (!("FMTV1\t" + cache.length() + "\t" + cache.lastModified()).equals(head)) return null;
            LiveList list = new LiveList();
            Category cat = null;
            for (String line; (line = r.readLine()) != null; ) {
                String[] f = line.split("\t", -1);
                switch (f[0]) {
                    case "G":
                        list.guides.add(f[1]);
                        break;
                    case "C":
                        cat = new Category(f[4]);
                        cat.kind = Integer.parseInt(f[1]);
                        cat.count = Integer.parseInt(f[2]);
                        cat.held = "1".equals(f[3]);
                        cat.label = f[5];
                        list.categories.add(cat);
                        break;
                    case "H": {
                        if (cat == null || f.length < 7) return null;
                        Channel ch = new Channel();
                        ch.name = f[1];
                        ch.logo = f[2];
                        ch.group = f[3];
                        ch.tvgId = f[4];
                        ch.tvgName = f[5];
                        ch.url = f[6];
                        cat.channels.add(ch);
                        break;
                    }
                    default:
                        return null;
                }
            }
            return list;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    int size() {
        int n = 0;
        for (Category cat : categories) n += cat.size();
        return n;
    }

    private static String read(File f) {
        try {
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "";
        }
    }

    /** #EXTM3U (its url-tvg), then #EXTINF lines (attributes, a comma, the name), #EXTGRP, and the address after them. */
    static LiveList parse(InputStream stream) throws IOException {
        LiveList list = new LiveList();
        Map<String, Category> byName = new LinkedHashMap<>();
        String noCategory = Ui.tr("No category");
        try (BufferedReader r = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8), 64 * 1024)) {
            Channel ch = null;
            String grp = null;
            for (String line; (line = r.readLine()) != null; ) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if (line.charAt(0) == '﻿') line = line.substring(1);
                if (line.startsWith("#EXTM3U")) {
                    for (String key : new String[] {"url-tvg", "x-tvg-url"}) {
                        String v = attr(line, line.length(), key);
                        if (v == null) continue;
                        for (String g : v.split(",")) {
                            g = g.trim();
                            if (g.startsWith("http") && !list.guides.contains(g)) list.guides.add(g);
                        }
                    }
                } else if (line.startsWith("#EXTINF")) {
                    ch = new Channel();
                    grp = null;
                    int comma = nameComma(line), end = comma < 0 ? line.length() : comma;
                    ch.name = comma < 0 ? "" : line.substring(comma + 1).trim();
                    String v;
                    if ((v = attr(line, end, "tvg-id")) != null) ch.tvgId = v;
                    if ((v = attr(line, end, "tvg-name")) != null) ch.tvgName = v;
                    if ((v = attr(line, end, "tvg-logo")) != null) ch.logo = v;
                    if ((v = attr(line, end, "group-title")) != null) ch.group = v;
                    if (ch.name.isEmpty()) ch.name = ch.tvgName;
                } else if (line.startsWith("#EXTGRP:")) {
                    grp = line.substring(8).trim();
                } else if (line.charAt(0) != '#' && ch != null) {
                    ch.url = line;
                    if (ch.group.isEmpty() && grp != null) ch.group = grp;
                    if (ch.group.isEmpty()) ch.group = noCategory;
                    if (ch.name.isEmpty()) ch.name = ch.group;
                    Category cat = byName.get(ch.group);
                    if (cat == null) byName.put(ch.group, cat = new Category(ch.group));
                    cat.channels.add(ch);
                    ch = null;
                }
            }
        }
        list.categories.addAll(byName.values());
        classify(list.categories);
        gatherEvents(list.categories);
        return list;
    }

    /**
     * This fork: HBO Max's live event feeds ("HBO Max 3 [HD]": football, mostly) gathered in one channels category of
     * their own, "HBO Max", which LiveGroups puts with sports, wherever the list had them (with HBO's films, often).
     */
    private static void gatherEvents(List<Category> categories) {
        Category events = null;
        int at = -1;
        for (int i = 0; i < categories.size(); i++) {
            Category c = categories.get(i);
            if (c.kind != LIVE) continue;
            for (java.util.Iterator<Channel> it = c.channels.iterator(); it.hasNext(); ) {
                Channel ch = it.next();
                if (!eventFeed(ch.name)) continue;
                if (events == null) {
                    events = new Category("HBO Max");
                    events.kind = LIVE;
                    events.label = "HBO Max";
                    at = i;
                }
                events.channels.add(ch);
                it.remove();
            }
        }
        if (events == null) return;
        for (java.util.Iterator<Category> it = categories.iterator(); it.hasNext(); ) {
            Category c = it.next();
            if (c.kind == LIVE && c.channels.isEmpty()) it.remove();
        }
        categories.add(Math.min(at, categories.size()), events);
    }

    /**
     * Each category's kind: by its name first ("Canais | …", "Filmes | …", "Séries | …"), else by its addresses
     * (Xtream lists put /movie/ and /series/ in them). Live streams named otherwise ("RADIOS", "Musicas [24H]") are
     * Other when the list names its channels' categories, else Live (a list that doesn't name them at all).
     */
    private static void classify(List<Category> categories) {
        boolean namesLive = false;
        for (Category c : categories) {
            c.label = c.name;
            int sep = separator(c.name);
            c.kind = byName(sep < 0 ? c.name : c.name.substring(0, sep));
            if (c.kind == LIVE) namesLive = true;
            if (c.kind != -1 && sep >= 0 && c.name.charAt(sep) != '[') {
                String rest = c.name.substring(sep + 1).trim();
                if (!rest.isEmpty()) c.label = rest;
            }
        }
        for (Category c : categories) {
            if (c.kind != -1) continue;
            int movies = 0, series = 0, n = Math.min(c.channels.size(), 50);
            for (int i = 0; i < n; i++) {
                String u = c.channels.get(i).url;
                if (u.contains("/movie/")) movies++;
                else if (u.contains("/series/")) series++;
            }
            c.kind = movies * 2 > n ? MOVIES : series * 2 > n ? SERIES : namesLive ? OTHER : LIVE;
        }
    }

    /** Where a name's first word ends: the first "|", ":", "-" or "[" after it, or -1. */
    private static int separator(String name) {
        int cut = -1;
        for (char sep : new char[] {'|', ':', '-', '['}) {
            int i = name.indexOf(sep);
            if (i > 0 && (cut < 0 || i < cut)) cut = i;
        }
        return cut;
    }

    /** The kind a name's first word says (canais, filmes, séries…), or -1. */
    private static int byName(String head) {
        head = java.text.Normalizer.normalize(head, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).trim();
        switch (head) {
            case "canais": case "canal": case "tv": case "live": case "channels": case "ao vivo":
                return LIVE;
            case "filmes": case "filme": case "movies": case "movie": case "vod": case "cinema":
                return MOVIES;
            case "series": case "serie": case "novelas": case "novela": case "doramas": case "animes": case "anime":
                return SERIES;
            default:
                return -1;
        }
    }

    /**
     * The value of key="value" before end, or null: found with indexOf, much lighter than a regular expression on each of
     * a list's hundreds of thousands of lines. The key must start the attribute (after a space).
     */
    private static String attr(String line, int end, String key) {
        int from = 0, n = key.length();
        while (true) {
            int at = line.indexOf(key, from);   // M3U writes its keys in lower case
            if (at < 0 || at + n > end) return null;
            int eq = at + n;
            if ((at == 0 || line.charAt(at - 1) == ' ') && eq + 1 < end && line.charAt(eq) == '=' && line.charAt(eq + 1) == '"') {
                int close = line.indexOf('"', eq + 2);
                if (close < 0) return null;
                return line.substring(eq + 2, close).trim();
            }
            from = at + 1;
        }
    }

    /** The comma that starts the name: the first one outside quotes. */
    private static int nameComma(String line) {
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"') quoted = !quoted;
            else if (c == ',' && !quoted) return i;
        }
        return -1;
    }

    boolean hasGuide() {
        return !guides.isEmpty();
    }

    boolean guideStale() {
        return hasGuide() && System.currentTimeMillis() - guideAt > GUIDE_FRESH_MS;
    }

    /**
     * Off the UI thread: reads the guides and sets each channel's programme now (by tvg-id, else by name). Streams the
     * XML, keeping only what's on now, so a large guide doesn't fill the memory.
     */
    synchronized void loadGuide() {   // one at a time: a second call waits, then finds it fresh and returns
        if (hasGuide() && !guideStale()) return;
        if (!hasGuide()) {
            AppLog.w("live tv: the list gives no guide");
            return;
        }
        long t0 = SystemClock.elapsedRealtime(), now = System.currentTimeMillis();
        // From the guide: the programme on now for each of its channel ids, and the id each of its names stands for.
        Map<String, String> titles = new HashMap<>(), names = new HashMap<>(), bases = new HashMap<>();
        boolean any = false;
        for (String guide : guides) {
            try (InputStream in = LiveStore.open(guide, 30_000)) {
                any |= readGuide(in, now, titles, names, bases);
            } catch (Exception e) {
                AppLog.w("live tv: guide not read (" + LiveStore.why(e) + ")");
            }
        }
        if (!any) {
            AppLog.w("live tv: no programme found in the guide");
            return;
        }
        // Each channel's own match, and how sure it is: by its code (0), its exact name (1), its name without tags (2).
        Map<Channel, String> own = new HashMap<>();
        Map<Channel, Integer> rank = new HashMap<>();
        Map<String, List<Channel>> sameChannel = new HashMap<>();   // "Telecine Action [FHD]", "[HD]"... -> one
        for (Category cat : categories) {
            if (cat.kind == MOVIES || cat.kind == SERIES) continue;   // films and series have no programmes
            for (Channel ch : cat.channels) {
                String b = base(ch.name);
                if (!b.isEmpty()) {
                    List<Channel> l = sameChannel.get(b);
                    if (l == null) sameChannel.put(b, l = new ArrayList<>());
                    l.add(ch);
                }
                String t = ch.tvgId.isEmpty() ? null : titles.get(ch.tvgId.toLowerCase(Locale.ROOT));
                int r = 0;
                if (t == null) {
                    r = 1;
                    t = byName(titles, names, ch.tvgName.toLowerCase(Locale.ROOT));
                    if (t == null) t = byName(titles, names, ch.name.toLowerCase(Locale.ROOT));
                }
                if (t == null) {
                    r = 2;
                    t = byName(titles, bases, base(ch.tvgName));
                    if (t == null) t = byName(titles, bases, b);
                }
                if (t != null) {
                    own.put(ch, t);
                    rank.put(ch, r);
                }
            }
        }
        // Versions of one channel show one programme: the surest match's (the most common among equally sure ones).
        Map<Channel, String> found = new HashMap<>(own);
        for (List<Channel> l : sameChannel.values()) {
            int best = 3;
            for (Channel ch : l) if (rank.containsKey(ch)) best = Math.min(best, rank.get(ch));
            if (best == 3) continue;
            Map<String, Integer> votes = new HashMap<>();
            String pick = null;
            for (Channel ch : l) {
                if (!rank.containsKey(ch) || rank.get(ch) != best) continue;
                String t = own.get(ch);
                int v = votes.containsKey(t) ? votes.get(t) + 1 : 1;
                votes.put(t, v);
                if (pick == null || v > votes.get(pick)) pick = t;
            }
            for (Channel ch : l) found.put(ch, pick);
        }
        AppLog.w("live tv: guide " + (guessedGuide ? "(Xtream's) " : "") + "read in " + (SystemClock.elapsedRealtime() - t0)
                + " ms: " + titles.size() + " guide channels on now, " + own.size() + " of ours matched, " + found.size()
                + " with versions");
        guideAt = now;
        String events = Ui.tr("live|Live events");
        for (Category cat : categories) {
            for (Channel ch : cat.channels) {
                String t = found.get(ch);
                ch.now = t == null && eventFeed(ch.name) ? events : t;
            }
        }
    }

    /**
     * "HBO Max 3 [HD]": a feed the server fills with the streaming service's live events (football, mostly), with no
     * schedule in any guide: it says so instead of nothing.
     */
    private static boolean eventFeed(String name) {
        String b = base(name);
        if (!b.startsWith("hbo max ")) return false;
        int i = 8;
        while (i < b.length() && Character.isDigit(b.charAt(i))) i++;
        return i > 8 && (i == b.length() || b.charAt(i) == ' ');
    }

    private static String byName(Map<String, String> titles, Map<String, String> names, String name) {
        if (name.isEmpty()) return null;
        String id = names.get(name);
        return id == null ? null : titles.get(id);
    }

    /** Words that only tell a version of a channel apart: its quality or its codec. */
    private static final java.util.Set<String> TAGS = new java.util.HashSet<>(java.util.Arrays.asList(
            "fhd", "hd", "sd", "uhd", "4k", "8k", "fullhd", "hdr", "h265", "h264", "265", "264", "hevc", "1080p",
            "720p", "1080", "720", "480p", "60fps", "50fps", "fps", "alt"));

    /** "Telecine Action [FHD]" -> "telecine action": lower case, letters and digits only, the tags above left out. */
    static String base(String name) {
        StringBuilder out = new StringBuilder(), word = new StringBuilder();
        String s = name.toLowerCase(Locale.ROOT);
        for (int i = 0; i <= s.length(); i++) {
            char c = i < s.length() ? s.charAt(i) : ' ';
            if (Character.isLetterOrDigit(c)) {
                word.append(c);
                continue;
            }
            if (word.length() > 0 && !TAGS.contains(word.toString())) {
                if (out.length() > 0) out.append(' ');
                out.append(word);
            }
            word.setLength(0);
        }
        return out.toString();
    }

    /**
     * Reads one XMLTV guide: the first title of the programme on now for each channel id (lower case), and the id
     * each display name stands for, exact and without tags (the first one wins). True if a programme was found.
     */
    private static boolean readGuide(InputStream in, long now, Map<String, String> titles, Map<String, String> names,
            Map<String, String> bases) throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(in, null);
        String channelId = null, programmeFor = null;
        boolean read = false;
        for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
            if (e != XmlPullParser.START_TAG) continue;
            switch (p.getName()) {
                case "channel": {
                    channelId = p.getAttributeValue(null, "id");
                    if (channelId != null) channelId = channelId.toLowerCase(Locale.ROOT);
                    break;
                }
                case "display-name": {
                    if (channelId == null) break;
                    String name = p.nextText().trim().toLowerCase(Locale.ROOT);
                    if (!name.isEmpty() && !names.containsKey(name)) names.put(name, channelId);
                    String b = base(name);
                    if (!b.isEmpty() && !bases.containsKey(b)) bases.put(b, channelId);
                    break;
                }
                case "programme": {
                    channelId = null;
                    programmeFor = null;
                    String id = p.getAttributeValue(null, "channel");
                    if (id == null) break;
                    long start = time(p.getAttributeValue(null, "start")), stop = time(p.getAttributeValue(null, "stop"));
                    if (start <= now && now < stop) programmeFor = id.toLowerCase(Locale.ROOT);
                    break;
                }
                case "title": {
                    if (programmeFor == null) break;
                    String title = p.nextText().trim();
                    if (!title.isEmpty() && !titles.containsKey(programmeFor)) {
                        titles.put(programmeFor, title);
                        read = true;
                    }
                    programmeFor = null;   // the first title (the guide's main language)
                    break;
                }
                default:
                    break;
            }
        }
        return read;
    }

    /** XMLTV's "20241201203000 -0300" (the zone may be missing: UTC). One parser each, kept: a guide has tens of
     *  thousands of programmes, and a new one for each filled the Fire TV's small memory with garbage (this fork). */
    private static final SimpleDateFormat ZONED = new SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT), PLAIN = utc();

    private static SimpleDateFormat utc() {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f;
    }

    private static long time(String s) {
        if (s == null || s.length() < 14) return Long.MAX_VALUE;
        synchronized (ZONED) {
            try {
                return s.length() > 15 ? ZONED.parse(s.trim()).getTime() : PLAIN.parse(s.substring(0, 14)).getTime();
            } catch (ParseException e) {
                return Long.MAX_VALUE;
            }
        }
    }

    List<Channel> channels(int category) {
        return category >= 0 && category < categories.size() ? categories.get(category).channels : Collections.emptyList();
    }
}
