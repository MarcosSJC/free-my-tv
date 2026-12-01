package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The city over the date on the home screen (this fork): the weather's city (Prefs.city), with its state's
 * abbreviation in Brazil ("São José dos Campos/SP"). Only the name and the coordinates are kept, so the state comes once
 * from Open-Meteo's city search (already used to pick a city), the place nearest those coordinates, and is kept for that
 * city: changing the city in Home Settings asks again.
 */
final class CityLabel {
    private CityLabel() {}

    private static final Map<String, String> UF = new HashMap<>();
    static {
        String[] pairs = {"Acre", "AC", "Alagoas", "AL", "Amapá", "AP", "Amazonas", "AM", "Bahia", "BA", "Ceará", "CE",
            "Distrito Federal", "DF", "Espírito Santo", "ES", "Goiás", "GO", "Maranhão", "MA", "Mato Grosso", "MT",
            "Mato Grosso do Sul", "MS", "Minas Gerais", "MG", "Pará", "PA", "Paraíba", "PB", "Paraná", "PR",
            "Pernambuco", "PE", "Piauí", "PI", "Rio de Janeiro", "RJ", "Rio Grande do Norte", "RN",
            "Rio Grande do Sul", "RS", "Rondônia", "RO", "Roraima", "RR", "Santa Catarina", "SC", "São Paulo", "SP",
            "Sergipe", "SE", "Tocantins", "TO"};
        for (int i = 0; i < pairs.length; i += 2) UF.put(pairs[i], pairs[i + 1]);
    }

    private static final AtomicBoolean BUSY = new AtomicBoolean();

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("cityLabel", Context.MODE_PRIVATE);
    }

    private static String key() {
        return Prefs.city() + "|" + Prefs.latitude() + "|" + Prefs.longitude();
    }

    /** What to show now: "City/UF" once the state is known for this city, else the city alone ("" without one). */
    static String text(Context c) {
        String city = Prefs.city();
        if (city.isEmpty()) return "";
        SharedPreferences p = prefs(c);
        String state = key().equals(p.getString("for", "")) ? p.getString("state", "") : "";
        return state.isEmpty() ? city : city + "/" + state;
    }

    /** Off the UI thread, once per city: finds its state and calls changed if it did. */
    static void refresh(Context c, Runnable changed) {
        if (Prefs.city().isEmpty() || key().equals(prefs(c).getString("for", ""))) return;
        if (!BUSY.compareAndSet(false, true)) return;
        Context app = c.getApplicationContext();
        String city = Prefs.city(), forKey = key();
        Thread t = new Thread(() -> {
            try {
                String state = lookup(city, Double.parseDouble(Prefs.latitude()), Double.parseDouble(Prefs.longitude()));
                if (state == null) return;   // no answer: try again at the next resume
                prefs(app).edit().putString("for", forKey).putString("state", state).apply();
                changed.run();
            } catch (Throwable e) {   // never take the home screen down
                AppLog.w("city label: " + e.getClass().getSimpleName());
            } finally {
                BUSY.set(false);
            }
        }, "CityLabel");
        t.setDaemon(true);
        t.start();
    }

    /** The state's abbreviation in Brazil ("" elsewhere, or if none is near), or null when the search failed. */
    private static String lookup(String city, double lat, double lon) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("https://geocoding-api.open-meteo.com/v1/search?count=10&format=json&language=pt&name="
                + URLEncoder.encode(city, "UTF-8")).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("User-Agent", "FreeMyTV");
        String body;
        try {
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                body = out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            c.disconnect();
        }
        JSONArray results = new JSONObject(body).optJSONArray("results");
        JSONObject best = null;
        double bestD = Double.MAX_VALUE;
        for (int i = 0; results != null && i < results.length(); i++) {
            JSONObject r = results.getJSONObject(i);
            double d = Math.abs(r.optDouble("latitude", 999) - lat) + Math.abs(r.optDouble("longitude", 999) - lon);
            if (d < bestD) {
                bestD = d;
                best = r;
            }
        }
        if (best == null || bestD > 0.5 || !"BR".equals(best.optString("country_code").toUpperCase(Locale.ROOT))) return "";
        String state = UF.get(best.optString("admin1", ""));
        return state == null ? "" : state;
    }
}
