package io.freemytv;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Recent news (this fork), from Google News Brazil's public RSS (no key), one kind per line of the ticker: the top
 * stories, the weather's city (a search for its name, last 7 days, newest first), sports, and business and technology
 * taking turns. At most MAX of each, in the order Google gives them. Only the headline, the source and the time are kept;
 * nothing is sent but the requests (and the city's name in its search). A failure only leaves that line empty.
 */
final class News {
    private static final String BASE = "https://news.google.com/rss/", REGION = "hl=pt-BR&gl=BR&ceid=BR:pt-419";
    static final int MAX = 9, TOP = 0, CITY = 1, SPORTS = 2, ECONOMY = 3, KINDS = 4;
    /** Each kind's label color: red, teal, amber, purple (as the Live TV filters' icons). */
    static final int[] COLORS = {0xFFFF5A5F, 0xFF2EC4B6, 0xFFFFB020, 0xFFB57BFF};

    static final class Item {
        String title = "", source = "", label = "";
        int color;
        long at;
    }

    private static News instance;

    static synchronized News get() {
        if (instance == null) instance = new News();
        return instance;
    }

    private volatile List<List<Item>> lines = Collections.emptyList();
    private final AtomicBoolean busy = new AtomicBoolean();

    /** One list per kind (TOP, CITY, SPORTS, ECONOMY); empty until the first load. */
    List<List<Item>> lines() {
        return lines;
    }

    /** Loads off the UI thread, then calls changed (on that thread) if any headline changed. */
    void refresh(Runnable changed) {
        if (!busy.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                List<List<Item>> got = load();
                if (!key(got).equals(key(lines))) {
                    lines = got;
                    changed.run();
                }
            } catch (Throwable e) {   // never take the home screen down
                AppLog.w("news: " + e.getClass().getSimpleName());
            } finally {
                busy.set(false);
            }
        }, "News");
        t.setDaemon(true);
        t.start();
    }

    private static String key(List<List<Item>> all) {
        StringBuilder b = new StringBuilder();
        for (List<Item> l : all) {
            for (Item i : l) b.append(i.title).append('|');
            b.append('#');
        }
        return b.toString();
    }

    private static List<List<Item>> load() {
        List<List<Item>> out = new ArrayList<>();
        for (int k = 0; k < KINDS; k++) out.add(new ArrayList<>());
        // Top stories read more than MAX: some may go, being on another line (below).
        List<Item> top = feed(BASE + "?" + REGION, 2 * MAX, Ui.tr("news|Brazil"), COLORS[TOP]);
        String city = Prefs.city();
        if (!city.isEmpty()) {
            try {
                List<Item> local = feed(BASE + "search?q=" + URLEncoder.encode("\"" + city + "\" when:7d", "UTF-8") + "&" + REGION,
                        40, shortName(city), COLORS[CITY]);
                Collections.sort(local, (a, b) -> Long.compare(b.at, a.at));   // Google sorts a search by relevance: newest first
                out.set(CITY, new ArrayList<>(local.subList(0, Math.min(MAX, local.size()))));
            } catch (IOException ignored) {
                // no encoder: no city line
            }
        }
        out.set(SPORTS, feed(BASE + "headlines/section/topic/SPORTS?" + REGION, MAX, Ui.tr("news|Sports"), COLORS[SPORTS]));
        List<Item> business = feed(BASE + "headlines/section/topic/BUSINESS?" + REGION, MAX, Ui.tr("news|Economy"), COLORS[ECONOMY]);
        List<Item> tech = feed(BASE + "headlines/section/topic/TECHNOLOGY?" + REGION, MAX, Ui.tr("news|Technology"), COLORS[ECONOMY]);
        List<Item> both = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; both.size() < MAX && (i < business.size() || i < tech.size()); i++) {   // taking turns
            if (i < business.size() && seen.add(business.get(i).title)) both.add(business.get(i));
            if (i < tech.size() && both.size() < MAX && seen.add(tech.get(i).title)) both.add(tech.get(i));
        }
        out.set(ECONOMY, both);
        // One headline on one line only: the top stories, the most general, give way to the city, sports and economy.
        for (int k = CITY; k < KINDS; k++) for (Item i : out.get(k)) seen.add(i.title);
        List<Item> tops = new ArrayList<>();
        for (Item i : top) if (tops.size() < MAX && seen.add(i.title)) tops.add(i);
        out.set(TOP, tops);
        return out;
    }

    /** "São José dos Campos" -> "SJC" (the initials of a name of three words or more); a short name stays. */
    static String shortName(String city) {
        String[] words = city.trim().split("\\s+");
        if (words.length < 3) return city.trim();
        StringBuilder b = new StringBuilder();
        for (String w : words) if (!w.isEmpty() && Character.isUpperCase(w.charAt(0))) b.append(w.charAt(0));
        return b.length() >= 2 ? b.toString() : city.trim();
    }

    /** One RSS feed's first headlines (redirects followed only within news.google.com). Empty on any failure. */
    private static List<Item> feed(String url, int max, String label, int color) {
        List<Item> out = new ArrayList<>();
        HttpURLConnection c = null;
        try {
            for (int hop = 0; ; hop++) {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15_000);
                c.setReadTimeout(15_000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", "FreeMyTV");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400 && hop < 3) {
                    String to = c.getHeaderField("Location");
                    c.disconnect();
                    if (to == null) return out;
                    URL next = new URL(new URL(url), to);
                    if (!"https".equals(next.getProtocol()) || !"news.google.com".equals(next.getHost())) return out;
                    url = next.toString();
                    continue;
                }
                if (code != 200) return out;
                break;
            }
            try (InputStream in = c.getInputStream()) {
                XmlPullParser p = Xml.newPullParser();
                p.setInput(in, "UTF-8");
                SimpleDateFormat rfc = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                Item item = null;
                for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT && out.size() < max; e = p.next()) {
                    if (e == XmlPullParser.START_TAG) {
                        switch (p.getName()) {
                            case "item":
                                item = new Item();
                                item.label = label;
                                item.color = color;
                                break;
                            case "title": if (item != null) item.title = p.nextText().trim(); break;
                            case "source": if (item != null) item.source = p.nextText().trim(); break;
                            case "pubDate":
                                if (item != null) {
                                    try {
                                        item.at = rfc.parse(p.nextText().trim()).getTime();
                                    } catch (Exception ignored) {
                                        // no time: shown without it
                                    }
                                }
                                break;
                            default: break;
                        }
                    } else if (e == XmlPullParser.END_TAG && "item".equals(p.getName()) && item != null) {
                        // Google adds " - Source" to every headline: the source is shown apart.
                        String tail = " - " + item.source;
                        if (!item.source.isEmpty() && item.title.endsWith(tail)) {
                            item.title = item.title.substring(0, item.title.length() - tail.length()).trim();
                        }
                        if (!item.title.isEmpty()) out.add(item);
                        item = null;
                    }
                }
            }
        } catch (Exception e) {
            AppLog.w("news: a feed not read (" + e.getClass().getSimpleName() + ")");
        } finally {
            if (c != null) c.disconnect();
        }
        return out;
    }

    /** "há 5 min", "há 2 h", "ontem", "há 3 dias"; "" without a time. */
    static String ago(long at, long now) {
        if (at <= 0) return "";
        long min = Math.max(1, (now - at) / 60_000);
        if (min < 60) return Ui.trf("news|{n} min ago", "n", min);
        long h = min / 60;
        if (h < 24) return Ui.trf("news|{n} h ago", "n", h);
        long days = h / 24;
        return days == 1 ? Ui.tr("news|Yesterday") : Ui.trf("news|{n} days ago", "n", days);
    }
}
