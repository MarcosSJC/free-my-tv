package io.freemytv;

import android.content.Context;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Live TV (this fork): the channel list (M3U) read into categories (group-title), and what's on now from its guide
 * (XMLTV at url-tvg / x-tvg-url), for the :live process. Loaded off the UI thread; the last list is kept in the cache
 * folder, so the tab still opens when the server doesn't answer.
 */
final class LiveList {
    static final String CACHE = "live.m3u", CACHE_FOR = "live.m3u.for";
    private static final long FRESH_MS = 6 * 3600_000L, GUIDE_FRESH_MS = 3600_000L;
    private static final Pattern ATTR = Pattern.compile("([\\w-]+)=\"([^\"]*)\"");

    static final class Channel {
        String name = "", logo = "", group = "", tvgId = "", tvgName = "", url = "";
        /** What's on now, from the guide; null until it's read (or without a guide). */
        volatile String now;
    }

    static final class Category {
        final String name;
        final List<Channel> channels = new ArrayList<>();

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

    /** Off the UI thread. A fresh one when force or after 6 hours; the cached file when the server fails. */
    static LiveList load(Context c, boolean force) throws IOException {
        String url = LiveStore.url(c);
        if (url.isEmpty()) throw new IOException("no list");
        synchronized (LiveList.class) {
            if (!force && current != null && url.equals(currentFor) && System.currentTimeMillis() - loadedAt < FRESH_MS) {
                return current;
            }
        }
        File cache = new File(c.getCacheDir(), CACHE), cacheFor = new File(c.getCacheDir(), CACHE_FOR);
        boolean sameList = cache.exists() && Integer.toHexString(url.hashCode()).equals(read(cacheFor));
        // A new process (the app was updated, or Android closed it): the copy on disk while it's fresh, not a download.
        if (!force && sameList && System.currentTimeMillis() - cache.lastModified() < FRESH_MS) {
            LiveList list = parse(new FileInputStream(cache));
            if (!list.categories.isEmpty()) {
                synchronized (LiveList.class) {
                    current = list;
                    currentFor = url;
                    loadedAt = cache.lastModified();
                }
                return list;
            }
        }
        LiveList list;
        try {
            File tmp = new File(c.getCacheDir(), CACHE + ".tmp");
            try (InputStream in = LiveStore.open(url, 30_000); OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            list = parse(new FileInputStream(tmp));
            if (list.categories.isEmpty()) throw new IOException("empty list");
            tmp.renameTo(cache);
            try (OutputStream out = new FileOutputStream(cacheFor)) {
                out.write(Integer.toHexString(url.hashCode()).getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            // The server failed: the last list from the same address, if there is one.
            if (!sameList) throw e;
            list = parse(new FileInputStream(cache));
        }
        synchronized (LiveList.class) {
            current = list;
            currentFor = url;
            loadedAt = System.currentTimeMillis();
        }
        return list;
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
                    Matcher m = ATTR.matcher(line);
                    while (m.find()) {
                        String key = m.group(1).toLowerCase(Locale.ROOT);
                        if (key.equals("url-tvg") || key.equals("x-tvg-url")) {
                            for (String g : m.group(2).split(",")) {
                                g = g.trim();
                                if (g.startsWith("http") && !list.guides.contains(g)) list.guides.add(g);
                            }
                        }
                    }
                } else if (line.startsWith("#EXTINF")) {
                    ch = new Channel();
                    grp = null;
                    int comma = nameComma(line);
                    String attrs = comma < 0 ? line : line.substring(0, comma);
                    ch.name = comma < 0 ? "" : line.substring(comma + 1).trim();
                    Matcher m = ATTR.matcher(attrs);
                    while (m.find()) {
                        String key = m.group(1).toLowerCase(Locale.ROOT), v = m.group(2).trim();
                        switch (key) {
                            case "tvg-id": ch.tvgId = v; break;
                            case "tvg-name": ch.tvgName = v; break;
                            case "tvg-logo": ch.logo = v; break;
                            case "group-title": ch.group = v; break;
                            default: break;
                        }
                    }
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
        return list;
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
    void loadGuide() {
        if (!hasGuide()) return;
        Map<String, List<Channel>> wanted = new HashMap<>();
        for (Category cat : categories) {
            for (Channel ch : cat.channels) {
                for (String key : new String[] {ch.tvgId, ch.tvgName, ch.name}) {
                    if (key.isEmpty()) continue;
                    key = key.toLowerCase(Locale.ROOT);
                    List<Channel> l = wanted.get(key);
                    if (l == null) wanted.put(key, l = new ArrayList<>());
                    if (!l.contains(ch)) l.add(ch);
                }
            }
        }
        long now = System.currentTimeMillis();
        Map<Channel, String> found = new HashMap<>();
        boolean any = false;
        for (String guide : guides) {
            try (InputStream in = LiveStore.open(guide, 30_000)) {
                any |= readGuide(in, wanted, now, found);
            } catch (Exception e) {
                AppLog.w("live tv: guide not read (" + LiveStore.why(e) + ")");
            }
        }
        if (!any) return;
        guideAt = now;
        for (Category cat : categories) for (Channel ch : cat.channels) ch.now = found.get(ch);
    }

    private static boolean readGuide(InputStream in, Map<String, List<Channel>> wanted, long now, Map<Channel, String> found)
            throws Exception {
        XmlPullParser p = Xml.newPullParser();
        p.setInput(in, null);
        Map<String, List<Channel>> byId = new HashMap<>();   // the guide's channel id -> ours
        String channelId = null, programmeFor = null;
        boolean read = false;
        for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT; e = p.next()) {
            if (e != XmlPullParser.START_TAG) continue;
            switch (p.getName()) {
                case "channel": {
                    channelId = p.getAttributeValue(null, "id");
                    if (channelId == null) break;
                    List<Channel> l = wanted.get(channelId.toLowerCase(Locale.ROOT));
                    if (l != null) byId.put(channelId, l);
                    break;
                }
                case "display-name": {
                    if (channelId == null) break;
                    String name = p.nextText().trim().toLowerCase(Locale.ROOT);
                    List<Channel> l = wanted.get(name);
                    if (l != null) {
                        List<Channel> have = byId.get(channelId);
                        if (have == null) byId.put(channelId, have = new ArrayList<>());
                        for (Channel ch : l) if (!have.contains(ch)) have.add(ch);
                    }
                    break;
                }
                case "programme": {
                    channelId = null;
                    programmeFor = null;
                    String id = p.getAttributeValue(null, "channel");
                    if (id == null) break;
                    long start = time(p.getAttributeValue(null, "start")), stop = time(p.getAttributeValue(null, "stop"));
                    if (start <= now && now < stop) programmeFor = id;
                    break;
                }
                case "title": {
                    if (programmeFor == null) break;
                    List<Channel> l = byId.get(programmeFor);
                    if (l == null) l = wanted.get(programmeFor.toLowerCase(Locale.ROOT));
                    String title = p.nextText().trim();
                    if (l != null && !title.isEmpty()) {
                        for (Channel ch : l) if (!found.containsKey(ch)) found.put(ch, title);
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

    /** XMLTV's "20241201203000 -0300" (the zone may be missing: UTC). */
    private static long time(String s) {
        if (s == null || s.length() < 14) return Long.MAX_VALUE;
        try {
            SimpleDateFormat f;
            if (s.length() > 15) {
                f = new SimpleDateFormat("yyyyMMddHHmmss Z", Locale.ROOT);
                return f.parse(s.trim()).getTime();
            }
            f = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(s.substring(0, 14)).getTime();
        } catch (ParseException e) {
            return Long.MAX_VALUE;
        }
    }

    List<Channel> channels(int category) {
        return category >= 0 && category < categories.size() ? categories.get(category).channels : Collections.emptyList();
    }
}
