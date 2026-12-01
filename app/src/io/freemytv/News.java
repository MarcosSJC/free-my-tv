package io.freemytv;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Recent news (this fork): the top stories of Google News for Brazil (its public RSS, no key), shown under the clock.
 * Only the headline, the source and the time are kept; nothing is sent but the request. A failure only hides them.
 */
final class News {
    private static final String FEED = "https://news.google.com/rss?hl=pt-BR&gl=BR&ceid=BR:pt-419";
    static final int MAX = 9;

    static final class Item {
        String title = "", source = "";
        long at;
    }

    private static News instance;

    static synchronized News get() {
        if (instance == null) instance = new News();
        return instance;
    }

    private volatile List<Item> items = Collections.emptyList();
    private final AtomicBoolean busy = new AtomicBoolean();

    List<Item> items() {
        return items;
    }

    /** Loads off the UI thread, then calls changed (on that thread) if the headlines changed. */
    void refresh(Runnable changed) {
        if (!busy.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                List<Item> got = load();
                if (got.isEmpty()) return;
                StringBuilder a = new StringBuilder(), b = new StringBuilder();
                for (Item i : got) a.append(i.title).append('|');
                for (Item i : items) b.append(i.title).append('|');
                items = Collections.unmodifiableList(got);
                if (!a.toString().equals(b.toString())) changed.run();
            } catch (Throwable e) {   // never take the home screen down
                AppLog.w("news: " + e.getClass().getSimpleName());
            } finally {
                busy.set(false);
            }
        }, "News");
        t.setDaemon(true);
        t.start();
    }

    private static List<Item> load() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(FEED).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(15_000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", "FreeMyTV");
        List<Item> out = new ArrayList<>();
        try {
            if (c.getResponseCode() != 200) return out;
            try (InputStream in = c.getInputStream()) {
                XmlPullParser p = Xml.newPullParser();
                p.setInput(in, "UTF-8");
                SimpleDateFormat rfc = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                Item item = null;
                for (int e = p.getEventType(); e != XmlPullParser.END_DOCUMENT && out.size() < MAX; e = p.next()) {
                    if (e == XmlPullParser.START_TAG) {
                        switch (p.getName()) {
                            case "item": item = new Item(); break;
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
        } finally {
            c.disconnect();
        }
        return out;
    }

    /** "há 5 min", "há 2 h", "ontem"; "" without a time. */
    static String ago(long at, long now) {
        if (at <= 0) return "";
        long min = Math.max(1, (now - at) / 60_000);
        if (min < 60) return Ui.trf("news|{n} min ago", "n", min);
        long h = min / 60;
        if (h < 24) return Ui.trf("news|{n} h ago", "n", h);
        return Ui.tr("news|Yesterday");
    }
}
