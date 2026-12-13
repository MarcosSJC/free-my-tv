package io.freemytv;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.GZIPInputStream;

/**
 * Live TV (this fork): the address of the person's channel list (M3U), typed on the TV in Home Settings > Live TV list.
 * It can carry a user name and password, so it lives only in the app's private files (never in the APK or the
 * repository, never logged), and Home Settings shows only its host. A file, not SharedPreferences: Settings writes it
 * and the :live process reads it.
 */
final class LiveStore {
    private LiveStore() {}

    private static final String FILE = "live-tv-list.txt";
    /** IPTV servers often answer only players: this is VLC's. */
    static final String USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20";

    static String url(Context c) {
        try {
            File f = new File(c.getFilesDir(), FILE);
            return f.exists() ? new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim() : "";
        } catch (IOException e) {
            return "";
        }
    }

    static boolean has(Context c) {
        return !url(c).isEmpty();
    }

    /** Saves the address (empty forgets it) and drops what was loaded from the old one. */
    static synchronized void save(Context c, String url) {
        File f = new File(c.getFilesDir(), FILE);
        if (url == null || url.trim().isEmpty()) {
            f.delete();
        } else {
            File tmp = new File(c.getFilesDir(), FILE + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(url.trim().getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                tmp.delete();
                return;
            }
            tmp.renameTo(f);
        }
        new File(c.getCacheDir(), LiveList.CACHE).delete();
        new File(c.getCacheDir(), LiveList.CACHE_FOR).delete();
    }

    /** What Home Settings shows: the host only (the rest may hold a password). */
    static String describe(Context c) {
        String url = url(c);
        if (url.isEmpty()) return Ui.tr("Not set");
        String host = Uri.parse(url).getHost();
        return host == null ? Ui.tr("Set") : host;
    }

    /** Off the UI thread: null when the address answers with an M3U list, else why not (without the address). */
    static String check(String url) {
        url = url == null ? "" : url.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return Ui.tr("The address must start with http:// or https://.");
        }
        try (InputStream in = open(url, 20_000)) {
            byte[] head = new byte[64 * 1024];
            int n = 0, r;
            while (n < head.length && (r = in.read(head, n, head.length - n)) > 0) n += r;
            String text = new String(head, 0, n, StandardCharsets.UTF_8);
            if (text.contains("#EXTM3U") || text.contains("#EXTINF")) return null;
            return Ui.tr("That address didn't answer with a channel list (M3U).");
        } catch (IOException | RuntimeException e) {
            return Ui.trf("Couldn't open the list: {error}.", "error", why(e));
        }
    }

    /** An error for the person, never with the address in it (it may hold a password). */
    static String why(Exception e) {
        if (e instanceof java.net.UnknownHostException) return Ui.tr("server not found");
        if (e instanceof java.net.SocketTimeoutException) return Ui.tr("the server took too long");
        if (e instanceof HttpError) return "HTTP " + ((HttpError) e).code;
        if (e instanceof SecureFailed) return Ui.tr("secure connection failed") + " (" + ((SecureFailed) e).host + ")";
        if (e instanceof javax.net.ssl.SSLException) return Ui.tr("secure connection failed");
        return e.getClass().getSimpleName();
    }

    /** This fork: where the secure connection failed: the host only (the rest of the address may hold a password). */
    static final class SecureFailed extends javax.net.ssl.SSLException {
        final String host;

        SecureFailed(String host, Throwable cause) {
            super("secure connection failed", cause);
            this.host = host;
        }
    }

    static final class HttpError extends IOException {
        final int code;

        HttpError(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    /**
     * Opens an address, following redirects between http and https too (HttpURLConnection won't), and unpacks a
     * gzipped file (guides often are .xml.gz).
     */
    static InputStream open(String url, int timeoutMs) throws IOException {
        boolean plain = url.startsWith("http://");   // this fork: the address given has no secure connection
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", USER_AGENT);
            int code;
            try {
                code = c.getResponseCode();
            } catch (javax.net.ssl.SSLException e) {
                // This fork: an http list sent on to https that this TV can't open securely (Fire OS 8, an older
                // Android, doesn't trust every certificate): the same place over http, as the address given was.
                if (plain && url.startsWith("https://")) {
                    url = "http://" + url.substring("https://".length());
                    plain = false;   // only once
                    continue;
                }
                throw new SecureFailed(new URL(url).getHost(), e);
            }
            if (code >= 300 && code < 400) {
                String to = c.getHeaderField("Location");
                c.disconnect();
                if (to == null) throw new HttpError(code);
                url = new URL(new URL(url), to).toString();
                continue;
            }
            if (code != 200) {
                c.disconnect();
                throw new HttpError(code);
            }
            BufferedInputStream in = new BufferedInputStream(c.getInputStream(), 64 * 1024);
            in.mark(2);
            int a = in.read(), b = in.read();
            in.reset();
            return a == 0x1f && b == 0x8b ? new GZIPInputStream(in, 64 * 1024) : in;
        }
        throw new IOException("too many redirects");
    }
}
