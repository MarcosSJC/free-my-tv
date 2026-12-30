package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Today's games (this fork): Brazilian clubs' football games from ESPN's public scoreboard (site.api.espn.com, not an
 * official API: if it changes, the panel just doesn't show). Brazil's leagues, and the South American cups only where a
 * Brazilian club plays (Série A and B clubs). The week comes from each league's month every 3 hours; today's scores
 * from today's page, every minute while a game is on. Nothing is sent but the league and the date.
 */
final class Games {
    private static final String BASE = "https://site.api.espn.com/apis/site/v2/sports/soccer/";
    /** League id at ESPN, the name shown, and whether only games with a Brazilian club count. */
    private static final String[][] LEAGUES = {
        {"bra.1", "Brasileirão", ""},
        {"bra.copa_do_brazil", "Copa do Brasil", ""},
        {"bra.supercopa_do_brazil", "Supercopa do Brasil", ""},   // this fork
        {"bra.camp.paulista", "Paulistão", ""},
        {"bra.camp.carioca", "Carioca", ""},
        {"conmebol.libertadores", "Libertadores", "br"},
        {"conmebol.sudamericana", "Sul-Americana", "br"},
        {"fifa.intercontinental_cup", "Mundial de Clubes", ""},   // this fork: FIFA's yearly one (Intercontinental Cup)
    };
    static final int MAX = 40;   // the week: the panel scrolls
    /** This fork: with fewer games than this (the panel's rows) today and this week, the ones after it show too. */
    private static final int FEW = 7;
    /** A side not known yet ("TBD Home" at ESPN: the winner of an earlier game). */
    private static final String TO_COME = "A definir";
    private static final long WEEK_MS = 7 * 24 * 3600_000L, WEEK_EVERY = 3 * 3600_000L, CLUBS_EVERY = 24 * 3600_000L;

    static final class Game {
        String id, league, home, away, homeScore = "", awayScore = "", state = "pre", type = "", detail = "";
        String homeId, awayId, homeLogoUrl, awayLogoUrl;
        /** ESPN's longer names ("EC Noroeste", "Sampaio Correa RJ"): to find a crest ESPN lacks (this fork). */
        String homeFull = "", awayFull = "";
        /** This fork: a Formula 1 session (home: the GP, away: the session; no score). */
        boolean race;
        /** Where it's on in Brazil ("Premiere, SporTV"), from Futebol na TV for today and tomorrow; "" if unknown. */
        String channels = "";
        /** Where it's played: "Arena da Baixada · Curitiba" ("Estadio" left out); "" if ESPN doesn't say. */
        String venue = "";
        long start;
        /** Shown: the time or the state ("Intervalo", "67'", "Encerrado", "Amanhã, 21:30"). */
        String status = "";
        Bitmap homeLogo, awayLogo;

        boolean live() {
            return "in".equals(state);
        }
    }

    private static Games instance;

    static synchronized Games get() {
        if (instance == null) instance = new Games();
        return instance;
    }

    private volatile List<Game> shown = Collections.emptyList();
    private volatile boolean today;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final Map<String, Game> week = new HashMap<>();
    private final Set<String> clubs = new HashSet<>();
    private final Map<String, Bitmap> logos = new HashMap<>();
    private long weekAt, clubsAt;

    /** The games to show now (at most MAX), today's first; empty when there are none this week. */
    List<Game> shown() {
        return shown;
    }

    /** True when the list holds today's games ("Jogos de hoje"), else the next days' ("Próximos jogos"). */
    boolean today() {
        return today;
    }

    /** A game is on, or one starts within 10 minutes: refresh every minute instead of every 15. */
    boolean busyMinute() {
        long now = System.currentTimeMillis();
        for (Game g : shown) if (g.live() || "pre".equals(g.state) && g.start - now < 10 * 60_000L && g.start > now - 3 * 3600_000L) return true;
        return false;
    }

    private File dir;
    private boolean restored;

    private int ahead(java.util.Collection<Game> games, long now) {
        int n = 0;
        for (Game g : games) if (g.start > now && !"post".equals(g.state) && wanted(g)) n++;
        return n;
    }

    // MARK: - The filter (this fork): any leagues, any teams and Formula 1, kept in Prefs

    /** The leagues picked (F1 among them when it is) and the teams' ESPN ids; none: all. Never changed, only replaced. */
    private volatile Set<String> onlyLeagues = Collections.emptySet(), onlyTeams = Collections.emptySet();
    private boolean filterRead;
    /** The new filter leaves few games: the next load reads the months ahead again, whatever their age. */
    private volatile boolean farther;
    /** Asked again while a load was on: once more when it ends. */
    private volatile boolean again;
    /** When ESPN last answered (the time in the panel's corner); 0 before the first time. */
    private volatile long loadedAt;
    private volatile boolean answered;
    /** The games read, for picking while a load changes `week`. */
    private volatile List<Game> all = Collections.emptyList();

    private void readFilter() {
        if (filterRead) return;
        filterRead = true;
        onlyLeagues = Prefs.gamesFilter("League");
        onlyTeams = Prefs.gamesFilter("Team");
    }

    /**
     * Football by its leagues and its teams (both, when both are picked); Formula 1 beside it when it is picked, alone
     * when nothing of football is.
     */
    private boolean wanted(Game g) {
        Set<String> leagues = onlyLeagues, teams = onlyTeams;
        if (leagues.isEmpty() && teams.isEmpty()) return true;
        boolean f1 = leagues.contains(F1);
        if (g.race) return f1;
        if (teams.isEmpty() && f1 && leagues.size() == 1) return false;
        return (leagues.size() == (f1 ? 1 : 0) || leagues.contains(g.league))
                && (teams.isEmpty() || teams.contains(g.homeId) || teams.contains(g.awayId));
    }

    boolean filtered() {
        return !onlyLeagues.isEmpty() || !onlyTeams.isEmpty();
    }

    /** What is picked: leagues' names (and F1), teams' ids. Copies, in the order picked. */
    Set<String> leagues() {
        return new java.util.LinkedHashSet<>(onlyLeagues);
    }

    Set<String> teamIds() {
        return new java.util.LinkedHashSet<>(onlyTeams);
    }

    long loadedAt() {
        return loadedAt;
    }

    boolean loading() {
        return busy.get();
    }

    /** The filter's name for Formula 1: its own choice, apart from football's leagues. */
    static final String F1 = "Fórmula 1";

    /** Football's leagues that can be picked. */
    static List<String> leagueNames() {
        List<String> out = new ArrayList<>();
        for (String[] l : LEAGUES) out.add(l[1]);
        return out;
    }

    /** The teams that can be picked: the 13 founders of the Clube dos 13, whatever their division, with ESPN's ids. */
    private static final String[][] TEAMS = {
        {"Atlético-MG", "7632"}, {"Bahia", "9967"}, {"Botafogo", "6086"}, {"Corinthians", "874"}, {"Cruzeiro", "2022"},
        {"Flamengo", "819"}, {"Fluminense", "3445"}, {"Grêmio", "6273"}, {"Internacional", "1936"},
        {"Palmeiras", "2029"}, {"Santos", "2674"}, {"São Paulo", "2026"}, {"Vasco", "3454"},
    };

    /** Name to ESPN id, in order. */
    static Map<String, String> teams() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String[] t : TEAMS) out.put(t[0], t[1]);
        return out;
    }

    /** Keeps the new filter, picks again from the games already read, then asks the network (further if few are left). */
    void filter(Context context, Set<String> leagues, Set<String> teams, Runnable changed) {
        filterRead = true;
        onlyLeagues = new java.util.LinkedHashSet<>(leagues);
        onlyTeams = new java.util.LinkedHashSet<>(teams);
        Prefs.setGamesFilter(leagues, teams);
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                long now = System.currentTimeMillis();
                if (ahead(all, now) < FEW) farther = true;
                pick(now);
            } catch (Throwable e) {
                AppLog.w("games: filter " + e.getClass().getSimpleName());
            }
            refresh(app, changed);
            changed.run();   // after refresh() started, so the panel knows it's still looking
            crests();
            changed.run();
        }, "GamesFilter");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Loads off the UI thread, then calls changed (on that thread) when it ends. One load at a time. The first
     * time in a process, the last list kept on disk shows at once (its times and states made again for now), before
     * the network is asked: the panel no longer waits seconds for ESPN after the home screen starts.
     */
    void refresh(Context context, Runnable changed) {
        readFilter();
        again = true;
        if (!busy.compareAndSet(false, true)) return;
        again = false;
        if (dir == null) dir = context.getApplicationContext().getCacheDir();
        Thread t = new Thread(() -> {
            try {
                long t0 = android.os.SystemClock.elapsedRealtime();
                if (!restored) {
                    restored = true;
                    boolean kept = restore() && pick(System.currentTimeMillis());
                    if (kept) changed.run();
                    AppLog.w("games: " + (kept ? "kept list shown in " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms ("
                            + shown.size() + " games)" : "no kept list"));
                }
                answered = false;
                boolean newer = load();
                if (answered) loadedAt = System.currentTimeMillis();
                changed.run();
                crests();
                AppLog.w("games: network answer in " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms"
                        + (newer ? ", the panel changed" : ""));
                keep();
            } catch (Throwable e) {   // never take the home screen down: :home's watchdog counts its crashes
                AppLog.w("games: " + e.getClass().getSimpleName());
            } finally {
                busy.set(false);
                changed.run();   // the time of this load too
                if (again) refresh(context, changed);
            }
        }, "Games");
        t.setDaemon(true);
        t.start();
    }

    private boolean load() throws Exception {
        long now = System.currentTimeMillis();
        if (clubs.isEmpty() || now - clubsAt > CLUBS_EVERY) {
            Set<String> got = new HashSet<>();
            for (String l : new String[] {"bra.1", "bra.2"}) {
                try {
                    JSONArray teams = new JSONObject(fetch(BASE + l + "/teams")).getJSONArray("sports").getJSONObject(0)
                            .getJSONArray("leagues").getJSONObject(0).getJSONArray("teams");
                    for (int i = 0; i < teams.length(); i++) got.add(teams.getJSONObject(i).getJSONObject("team").optString("id"));
                } catch (Exception e) {
                    AppLog.w("games: clubs of " + l + " not read");
                }
            }
            if (!got.isEmpty()) {
                clubs.clear();
                clubs.addAll(got);
                clubsAt = now;
            }
        }
        Calendar cal = Calendar.getInstance();
        if (week.isEmpty() || now - weekAt > WEEK_EVERY || farther) {
            farther = false;
            Map<String, Game> got = new HashMap<>();
            Calendar end = (Calendar) cal.clone();
            end.add(Calendar.DAY_OF_YEAR, 7);
            List<String> months = new ArrayList<>();
            months.add(new SimpleDateFormat("yyyyMM", Locale.ROOT).format(cal.getTime()));
            String last = new SimpleDateFormat("yyyyMM", Locale.ROOT).format(end.getTime());
            if (!months.contains(last)) months.add(last);
            for (String[] l : LEAGUES) for (String m : months) read(l, m, got);
            for (String m : months) readF1(m, got);
            // This fork: few games ahead (the season's break): the next months, up to 3, until there are enough to fill
            // the panel, so it still says when the next ones are.
            Calendar ahead = (Calendar) end.clone();
            for (int i = 0; i < 3 && ahead(got.values(), now) < FEW; i++) {
                ahead.add(Calendar.MONTH, 1);
                String m = new SimpleDateFormat("yyyyMM", Locale.ROOT).format(ahead.getTime());
                if (months.contains(m)) continue;
                months.add(m);
                for (String[] l : LEAGUES) read(l, m, got);
                readF1(m, got);
            }
            if (answered) {   // without network, what was there stays, and the next load tries again
                week.clear();
                week.putAll(got);
                weekAt = now;
            } else {
                farther = true;
            }
        }
        // Today's page for the scores: small, and fresh at ESPN.
        String day = new SimpleDateFormat("yyyyMMdd", Locale.ROOT).format(cal.getTime());
        for (String[] l : LEAGUES) read(l, day, week);
        readF1(day, week);
        if (listings.isEmpty() || now - listingsAt > WEEK_EVERY || !day.equals(listingsDay)) {
            List<Listing> got = new ArrayList<>();
            for (String page : new String[] {"jogos-hoje/", "jogos-amanha/"}) {
                try {
                    got.addAll(listings(fetch(LISTINGS + page)));
                } catch (Exception e) {
                    AppLog.w("games: channels not read");
                }
            }
            if (!got.isEmpty()) {
                listings.clear();
                listings.addAll(got);
                listingsAt = now;
                listingsDay = day;
            }
        }
        if (!listings.isEmpty()) for (Game g : week.values()) if (!g.race) g.channels = channels(g);   // else the kept ones stay
        all = new ArrayList<>(week.values());
        return pick(now);
    }

    // MARK: - Channels (Futebol na TV: a web page, not an API; if it changes, games just show no channel)

    private static final String LISTINGS = "https://www.futebolnatv.com.br/";
    private final List<Listing> listings = new ArrayList<>();
    private long listingsAt;
    private String listingsDay = "";

    private static final class Listing {
        long start;
        String home = "", away = "";
        final List<String> channels = new ArrayList<>();
    }

    private static final java.util.regex.Pattern TS = java.util.regex.Pattern.compile("data-ts=" + '"' + "(\\d+)" + '"'),
            NAME = java.util.regex.Pattern.compile("class=" + '"' + "m-name" + '"' + ">([^<]+)<"),
            CHANNEL = java.util.regex.Pattern.compile("<b>([^<]+)</b>");

    /** Each <article class="match">: its start (data-ts), its two teams (m-name) and its channels (<b> in m-channels). */
    private static List<Listing> listings(String html) {
        List<Listing> out = new ArrayList<>();
        String[] parts = html.split("<article class=" + '"' + "match" + '"');
        for (int i = 1; i < parts.length; i++) {
            String a = parts[i];
            int end = a.indexOf("</article>");
            if (end > 0) a = a.substring(0, end);
            java.util.regex.Matcher ts = TS.matcher(a);
            if (!ts.find()) continue;
            Listing l = new Listing();
            l.start = Long.parseLong(ts.group(1)) * 1000;
            java.util.regex.Matcher name = NAME.matcher(a);
            if (name.find()) l.home = unescape(name.group(1));
            if (name.find()) l.away = unescape(name.group(1));
            int ch = a.indexOf("m-channels");
            if (ch >= 0) {
                java.util.regex.Matcher m = CHANNEL.matcher(a.substring(ch));
                while (m.find()) {
                    String c = pretty(unescape(m.group(1)).trim());
                    if (!c.isEmpty() && !l.channels.contains(c)) l.channels.add(c);
                }
            }
            if (!l.home.isEmpty() && !l.away.isEmpty()) out.add(l);
        }
        return out;
    }

    private static String unescape(String s) {
        return s.replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", String.valueOf('"')).trim();
    }

    /** "SPORTV" -> "SporTV", "PRIME VIDEO" -> "Prime Video"; short ones (ESPN, SBT) stay as they are. */
    private static String pretty(String c) {
        String u = c.toUpperCase(Locale.ROOT);
        switch (u) {
            case "SPORTV": return "SporTV";
            case "SPORTV 2": return "SporTV 2";
            case "SPORTV 3": return "SporTV 3";
            case "GE TV": case "GETV": return "ge tv";
            case "CAZÉ TV": case "CAZE TV": case "CAZÉTV": case "CAZETV": return "CazéTV";
            case "GLOBOPLAY": return "Globoplay";
            case "PREMIERE": return "Premiere";
            case "GLOBO": return "Globo";
            case "RECORD": return "Record";
            case "YOUTUBE": return "YouTube";
            default: break;
        }
        StringBuilder b = new StringBuilder();
        for (String w : c.split(" ")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(w.length() <= 4 ? w : w.charAt(0) + w.substring(1).toLowerCase(Locale.ROOT));
        }
        return b.toString();
    }

    /** The listing at the same time (15 min either way) with a team in common, by the words of their names. */
    private String channels(Game g) {
        for (Listing l : listings) {
            if (Math.abs(l.start - g.start) > 15 * 60_000L) continue;
            if (!sameTeam(g.home, l.home) && !sameTeam(g.away, l.away) && !sameTeam(g.home, l.away)) continue;
            StringBuilder b = new StringBuilder();
            for (String c : l.channels) {
                if (numbered(c, l.channels)) continue;
                if (b.length() > 0) b.append(", ");
                b.append(c);
            }
            return b.toString();
        }
        return "";
    }

    /** "Premiere" when "Premiere 6" or "Premiere FC" is also listed: the longer one says more, so the bare name goes (this fork). */
    private static boolean numbered(String c, List<String> all) {
        String head = c.toLowerCase(Locale.ROOT) + " ";
        for (String o : all) {
            String l = o.toLowerCase(Locale.ROOT);
            if (l.startsWith(head) && !l.substring(head.length()).trim().isEmpty()) return true;
        }
        return false;
    }

    private static final java.util.Set<String> NOISE = new HashSet<>(java.util.Arrays.asList(
            "rb", "fc", "ec", "sc", "ac", "sp", "rj", "mg", "rs", "pr", "ba", "ce", "pe", "go", "clube", "esporte", "de",
            "do", "da", "futebol"));

    private static boolean sameTeam(String a, String b) {
        Set<String> wa = words(a), wb = words(b);
        for (String w : wa) if (wb.contains(w)) return true;
        return false;
    }

    private static Set<String> words(String name) {
        String n = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
        Set<String> out = new HashSet<>();
        for (String w : n.split("[^a-z0-9]+")) if (w.length() >= 3 && !NOISE.contains(w)) out.add(w);
        return out;
    }

    // MARK: - Formula 1 (this fork): practice, qualifying, sprint and race of each GP, from ESPN's racing scoreboard

    private static final String F1_LOGO = "https://a.espncdn.com/i/teamlogos/leagues/500/f1.png";
    /** The words of ESPN's name ("Qatar Airways Australian Grand Prix") and the GP's name in Brazil; first match wins. */
    private static final String[][] GP_NAMES = {
        {"in Malaysia", "GP da Malásia"}, {"Australian Grand", "GP da Austrália"}, {"Chinese Grand", "GP da China"},
        {"Japanese Grand", "GP do Japão"}, {"Bahrain Grand", "GP do Bahrein"}, {"Saudi Arabian Grand", "GP da Arábia Saudita"},
        {"Miami Grand", "GP de Miami"}, {"Canadian Grand", "GP do Canadá"}, {"Monaco Grand", "GP de Mônaco"},
        {"Barcelona", "GP de Barcelona"}, {"Spanish Grand", "GP da Espanha"}, {"Austrian Grand", "GP da Áustria"},
        {"British Grand", "GP da Inglaterra"}, {"Belgian Grand", "GP da Bélgica"}, {"Hungarian Grand", "GP da Hungria"},
        {"Dutch Grand", "GP da Holanda"}, {"Italian Grand", "GP da Itália"}, {"Emilia", "GP da Emília-Romanha"},
        {"Azerbaijan Grand", "GP do Azerbaijão"}, {"Singapore Grand", "GP de Singapura"},
        {"United States Grand", "GP dos EUA"}, {"Mexico City Grand", "GP da Cidade do México"},
        {"Mexican Grand", "GP do México"}, {"Paulo Grand", "GP de São Paulo"}, {"Brazilian Grand", "GP do Brasil"},
        {"Las Vegas Grand", "GP de Las Vegas"}, {"Qatar Grand", "GP do Catar"}, {"Abu Dhabi Grand", "GP de Abu Dhabi"},
        {"Portuguese Grand", "GP de Portugal"}, {"Turkish Grand", "GP da Turquia"}, {"French Grand", "GP da França"},
        {"German Grand", "GP da Alemanha"}, {"South African Grand", "GP da África do Sul"},
    };

    /** "Grand Prix" and the sponsors out: the GP's name in Brazil, or ESPN's own made short. */
    static String gpName(String espn) {
        for (String[] n : GP_NAMES) if (espn.contains(n[0])) return n[1];
        return espn.replaceFirst(".*?(\\S+ Grand Prix.*)", "$1").replace("Grand Prix", "GP");
    }

    /**
     * Formula 1 for a date (yyyyMMdd) or a month (yyyyMM): each GP's practices, qualifying, sprint and race, one game each. Where
     * to watch it in Brazil by the Globo deal (2026-28): the race on Globo, SporTV and F1 TV; practice, qualifying
     * and sprint on SporTV and F1 TV (no listing says which SporTV, or which races Globo leaves out).
     */
    private void readF1(String dates, Map<String, Game> into) {
        JSONArray events;
        try {
            events = new JSONObject(fetch(BASE.replace("soccer/", "racing/f1/scoreboard?dates=") + dates)).optJSONArray("events");
        } catch (Exception e) {
            AppLog.w("games: f1 " + dates + " not read");
            return;
        }
        answered = true;
        if (events == null) return;
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.ROOT);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        for (int i = 0; i < events.length(); i++) {
            try {
                JSONObject e = events.getJSONObject(i);
                String gp = gpName(e.optString("name", ""));
                String venue = "";
                JSONObject circuit = e.optJSONObject("circuit");
                if (circuit != null) {
                    JSONObject address = circuit.optJSONObject("address");
                    venue = address == null ? "" : address.optString("city", "").trim();
                }
                JSONArray comps = e.getJSONArray("competitions");
                for (int j = 0; j < comps.length(); j++) {
                    JSONObject comp = comps.getJSONObject(j);
                    String kind = comp.optJSONObject("type") == null ? "" : comp.getJSONObject("type").optString("abbreviation");
                    String session = "Race".equals(kind) ? "Corrida" : "Qual".equals(kind) ? "Classificação"
                            : "SR".equals(kind) ? "Sprint" : "SS".equals(kind) ? "Classificação da Sprint"
                            : kind.matches("FP[1-3]") ? "Treino livre " + kind.charAt(2) : null;
                    if (session == null) continue;
                    Game g = new Game();
                    g.race = true;
                    g.id = "f1-" + e.getString("id") + "-" + kind;
                    g.league = F1;
                    g.start = iso.parse(comp.getString("date")).getTime();
                    g.home = gp;
                    g.homeId = "f1";
                    g.homeLogoUrl = F1_LOGO;
                    g.away = session;
                    g.venue = venue;
                    g.channels = "Race".equals(kind) ? "Globo, SporTV, F1 TV" : "SporTV, F1 TV";
                    JSONObject st = comp.optJSONObject("status");
                    JSONObject type = st == null ? null : st.optJSONObject("type");
                    if (type != null) {
                        g.state = type.optString("state", "pre");
                        g.type = type.optString("name", "");
                        g.detail = type.optString("shortDetail", "");
                    }
                    into.put(g.id, g);
                }
            } catch (Exception ignored) {
                // one odd GP: skip it
            }
        }
    }

    /** One league's page for a date (yyyyMMdd) or a month (yyyyMM), into games by id. */
    private void read(String[] league, String dates, Map<String, Game> into) {
        JSONArray events;
        try {
            events = new JSONObject(fetch(BASE + league[0] + "/scoreboard?dates=" + dates)).optJSONArray("events");
        } catch (Exception e) {
            AppLog.w("games: " + league[0] + " not read");
            return;
        }
        answered = true;
        if (events == null) {
            AppLog.w("games: " + league[0] + " " + dates + ": no events");
            return;
        }
        int before = into.size();
        String err = null;
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.ROOT);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        for (int i = 0; i < events.length(); i++) {
            try {
                JSONObject e = events.getJSONObject(i);
                JSONObject comp = e.getJSONArray("competitions").getJSONObject(0);
                JSONArray teams = comp.getJSONArray("competitors");
                Game g = new Game();
                g.id = e.getString("id");
                g.league = league[1];
                g.start = iso.parse(e.getString("date")).getTime();
                JSONObject place = comp.optJSONObject("venue");
                if (place != null) {
                    String name = place.optString("fullName", "").replaceFirst("^(?i)est[aá]dio\\s+(?!d[aeo]s?\\s)", "").trim();
                    JSONObject address = place.optJSONObject("address");
                    String city = address == null ? "" : address.optString("city", "").trim();
                    g.venue = name.isEmpty() ? city : city.isEmpty() || name.contains(city) ? name : name + " · " + city;
                }
                JSONObject st = e.getJSONObject("status").getJSONObject("type");
                g.state = st.optString("state", "pre");
                g.type = st.optString("name", "");
                g.detail = st.optString("shortDetail", "");
                for (int t = 0; t < teams.length(); t++) {
                    JSONObject side = teams.getJSONObject(t), team = side.getJSONObject("team");
                    boolean home = "home".equals(side.optString("homeAway"));
                    String name = team.optString("shortDisplayName", team.optString("displayName", "?"));
                    boolean toCome = name.startsWith("TBD");
                    if (toCome) name = TO_COME;
                    if (home) {
                        g.home = name;
                        g.homeId = team.optString("id");
                        g.homeScore = side.optString("score", "");
                        g.homeLogoUrl = team.optString("logo", null);
                        g.homeFull = toCome ? name : team.optString("displayName", name);
                    } else {
                        g.away = name;
                        g.awayId = team.optString("id");
                        g.awayScore = side.optString("score", "");
                        g.awayLogoUrl = team.optString("logo", null);
                        g.awayFull = toCome ? name : team.optString("displayName", name);
                    }
                }
                if (g.home == null || g.away == null) continue;
                if (!league[2].isEmpty() && !clubs.contains(g.homeId) && !clubs.contains(g.awayId)) continue;
                into.put(g.id, g);
            } catch (Exception ex) {   // one odd game: skip it
                if (err == null) err = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            }
        }
        if (dates.length() == 6) AppLog.w("games: " + league[0] + " " + dates + ": " + events.length() + " events, "
                + (into.size() - before) + " new" + (err == null ? "" : " (" + err + ")"));
    }

    /** Today's games (on, next, then over), then the next days' to fill MAX; their texts and logos. True if changed. */
    private synchronized boolean pick(long now) {   // no network in here: the filter would wait for it
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long dayStart = c.getTimeInMillis(), dayEnd = dayStart + 24 * 3600_000L;
        List<Game> todays = new ArrayList<>(), later = new ArrayList<>(), far = new ArrayList<>();
        for (Game g : all) {
            if (!wanted(g)) continue;
            if (g.start >= dayStart && g.start < dayEnd) todays.add(g);
            else if (g.start >= dayEnd && !"post".equals(g.state)) (g.start < dayStart + WEEK_MS ? later : far).add(g);
        }
        // This fork: little or nothing this week, the next ones too, however far (the date shows).
        if (todays.size() + later.size() < FEW) later.addAll(far);
        Collections.sort(todays, (a, b) -> a.live() != b.live() ? (a.live() ? -1 : 1)
                : "post".equals(a.state) != "post".equals(b.state) ? ("post".equals(a.state) ? 1 : -1)
                : sameTime(a, b));
        Collections.sort(later, Games::sameTime);
        List<Game> list = new ArrayList<>(todays);
        for (Game g : later) if (list.size() < MAX) list.add(g);
        if (list.size() > MAX) list = new ArrayList<>(list.subList(0, MAX));
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.getDefault());
        SimpleDateFormat weekday = new SimpleDateFormat("EEE", Ui.locale());
        StringBuilder key = new StringBuilder();
        for (Game g : list) {
            g.status = status(g, dayStart, hm, weekday);
            g.homeLogo = logo(g.homeId, g.homeLogoUrl, g.homeFull, g.league, false);
            g.awayLogo = logo(g.awayId, g.awayLogoUrl, g.awayFull, g.league, false);
            key.append(g.id).append(g.status).append(g.homeScore).append(g.awayScore).append(g.homeLogo != null).append(g.awayLogo != null).append(g.channels);
        }
        StringBuilder was = new StringBuilder();
        for (Game g : shown) {
            was.append(g.id).append(g.status).append(g.homeScore).append(g.awayScore).append(g.homeLogo != null).append(g.awayLogo != null)
                    .append(g.channels);
        }
        boolean changed = !key.toString().equals(was.toString()) || today != !todays.isEmpty();
        today = !todays.isEmpty();
        shown = Collections.unmodifiableList(list);
        return changed;
    }

    /** The crests that the games shown still lack, from the network. */
    private void crests() {
        for (Game g : shown) {
            if (g.homeLogo == null) g.homeLogo = logo(g.homeId, g.homeLogoUrl, g.homeFull, g.league, true);
            if (g.awayLogo == null) g.awayLogo = logo(g.awayId, g.awayLogoUrl, g.awayFull, g.league, true);
        }
    }

    /** By start, then by league (in LEAGUES' order), then by home team: games at the same time keep one order. */
    private static int sameTime(Game a, Game b) {
        if (a.start != b.start) return Long.compare(a.start, b.start);
        int la = leagueRank(a.league), lb = leagueRank(b.league);
        return la != lb ? Integer.compare(la, lb) : a.home.compareToIgnoreCase(b.home);
    }

    private static int leagueRank(String name) {
        for (int i = 0; i < LEAGUES.length; i++) if (LEAGUES[i][1].equals(name)) return i;
        return LEAGUES.length;
    }

    private static String status(Game g, long dayStart, SimpleDateFormat hm, SimpleDateFormat weekday) {
        if (g.type.contains("POSTPONED")) return Ui.tr("games|Postponed");
        if (g.type.contains("CANCELED")) return Ui.tr("games|Canceled");
        if (g.live()) return g.type.contains("HALFTIME") || "HT".equals(g.detail) ? Ui.tr("games|Half time") : g.detail;
        if ("post".equals(g.state)) return Ui.tr("games|Full time");
        String time = hm.format(new Date(g.start));
        long day = (g.start - dayStart) / (24 * 3600_000L);
        if (day <= 0) return time;
        if (day == 1) return Ui.trf("games|Tomorrow, {time}", "time", time);
        if (day >= 7) {   // this fork: a game past this week, with its date ("dom 10/01, 17:00")
            String date = weekday.format(new Date(g.start)) + " " + new SimpleDateFormat("dd/MM", Locale.ROOT).format(new Date(g.start));
            return Ui.trf("games|{day}, {time}", "day", date, "time", time);
        }
        return Ui.trf("games|{day}, {time}", "day", weekday.format(new Date(g.start)), "time", time);
    }

    /** Who asks (Wikipedia's rules want a name and where to find out more). */
    private static final String AGENT = "FreeMyTV/1.5 (https://github.com/MarcosSJC/free-my-tv)";
    private static final long NO_CREST_AGAIN = 7 * 24 * 3600_000L;

    /**
     * A club's crest at 80 px (ESPN's resizer), kept on disk (crests don't change) and for the process. This fork: when
     * ESPN has none (small clubs of the state leagues), its page's picture on Portuguese Wikipedia (wikiCrest).
     */
    private Bitmap logo(String id, String url, String fullName, String league, boolean network) {
        if (id == null || TO_COME.equals(fullName)) return null;
        boolean espn = url != null && url.startsWith("https://a.espncdn.com/");
        synchronized (logos) {
            if (logos.containsKey(id)) return logos.get(id);
        }
        Bitmap b = null;
        String safe = id.replaceAll("[^0-9A-Za-z]", "");
        File kept = dir == null ? null : new File(dir, "crest-" + safe + ".png"),
                none = dir == null ? null : new File(dir, "crest-" + safe + ".nowiki");
        try {
            if (kept != null && kept.length() > 0) b = BitmapFactory.decodeFile(kept.getPath());
            if (b == null && !network) return null;
            // A game from a list kept by an older version may lack the long name ("Am. Campos" finds nothing): no
            // search, and nothing remembered, until the network gives it.
            if (b == null && !espn && (fullName == null || fullName.isEmpty())) return null;
            if (b == null) {
                byte[] data = null;
                if (espn) {
                    String path = url.substring("https://a.espncdn.com".length());
                    data = bytes("https://a.espncdn.com/combiner/i?img=" + path + "&h=80&w=80");
                } else if (none == null || System.currentTimeMillis() - none.lastModified() > NO_CREST_AGAIN) {
                    String found = wikiCrest(fullName, league);
                    AppLog.w("games: crest of " + fullName + (found == null ? " not found" : " from Wikipedia"));
                    if (found != null) data = bytes(found);
                    else if (none != null) new java.io.FileOutputStream(none).close();   // not asked again for a week
                }
                if (data != null) b = BitmapFactory.decodeByteArray(data, 0, data.length);
                if (b != null && kept != null) {
                    try (java.io.FileOutputStream out = new java.io.FileOutputStream(kept)) {
                        out.write(data);
                    }
                }
            }
        } catch (Exception | OutOfMemoryError e) {
            // no crest: the name alone
        }
        synchronized (logos) {
            logos.put(id, b);
        }
        return b;
    }

    /** For the standings: a crest or a flag of ESPN's, kept with the games' own. */
    Bitmap crest(Context app, String id, String url, boolean network) {
        if (dir == null) dir = app.getCacheDir();
        return logo(id, url, "", "", network);
    }

    /**
     * This fork: the picture (the crest) of the club's page on Portuguese Wikipedia, as a PNG of 80 px, or null. Its
     * search, for "EC Noroeste" -> "Esporte Clube Noroeste futebol clube", takes the first page whose title holds the
     * name's main word and whose opening names the league's state (Paulistão: São Paulo), so a namesake from another
     * state (Sampaio Corrêa of Maranhão) is passed over. Only the club's name is sent.
     */
    private static String wikiCrest(String fullName, String league) throws Exception {
        String name = fullName.replaceFirst("^EC ", "Esporte Clube ").replaceFirst("^CA ", "Clube Atlético ")
                .replaceFirst(" (RJ|SP|MG|RS|PR)$", "").trim();
        String state = "Paulistão".equals(league) ? "sao paulo" : "Carioca".equals(league) ? "rio de janeiro" : "";
        String word = null;
        for (String w : plain(name).split("\\s+")) {
            if (w.length() > 3 && !w.equals("clube") && !w.equals("esporte") && !w.equals("atletico") && !w.equals("futebol")) {
                word = w;
                break;
            }
        }
        if (word == null) return null;
        String q = "https://pt.wikipedia.org/w/api.php?action=query&format=json&generator=search&gsrlimit=5"
                + "&prop=pageimages%7Cextracts&exintro=1&explaintext=1&exsentences=2&exlimit=5&pithumbsize=80&gsrsearch="
                + java.net.URLEncoder.encode(name + " futebol clube", "UTF-8");
        JSONObject pages = new JSONObject(fetch(q)).optJSONObject("query");
        pages = pages == null ? null : pages.optJSONObject("pages");
        if (pages == null) return null;
        String best = null;
        int bestIndex = Integer.MAX_VALUE;
        for (java.util.Iterator<String> it = pages.keys(); it.hasNext(); ) {
            JSONObject p = pages.getJSONObject(it.next());
            JSONObject thumb = p.optJSONObject("thumbnail");
            int index = p.optInt("index", 99);
            if (thumb == null || index >= bestIndex || !plain(p.optString("title")).contains(word)) continue;
            if (!state.isEmpty() && !plain(p.optString("extract")).contains(state)) continue;
            String src = thumb.optString("source");
            if (!src.startsWith("https://upload.wikimedia.org/") && !src.startsWith("https://thumb.wikimedia.org/")) continue;
            best = src;
            bestIndex = index;
        }
        return best;
    }

    /** Lower case, without accents ("São Paulo" -> "sao paulo"). */
    private static String plain(String s) {
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT);
    }

    // MARK: - The last week's games, on disk (this fork): shown at once when the home screen starts again

    private static final String KEPT = "games.json";
    /** What a load reads: raised when it reads more, so a list kept by an older version is read again at once. */
    private static final int KEPT_VERSION = 2;   // 2: Formula 1's practices

    /** The week as read last, with when; written after each load. */
    private void keep() {
        if (dir == null || week.isEmpty()) return;
        try {
            JSONArray list = new JSONArray();
            for (Game g : week.values()) {
                JSONObject o = new JSONObject();
                o.put("id", g.id).put("league", g.league).put("home", g.home).put("away", g.away)
                        .put("homeScore", g.homeScore).put("awayScore", g.awayScore).put("state", g.state).put("type", g.type)
                        .put("detail", g.detail).put("homeId", g.homeId).put("awayId", g.awayId)
                        .put("homeLogoUrl", g.homeLogoUrl).put("awayLogoUrl", g.awayLogoUrl).put("homeFull", g.homeFull).put("awayFull", g.awayFull).put("race", g.race).put("channels", g.channels)
                        .put("venue", g.venue).put("start", g.start);
                list.put(o);
            }
            JSONObject root = new JSONObject().put("at", weekAt).put("loaded", loadedAt).put("version", KEPT_VERSION).put("leagues", LEAGUES.length).put("games", list);
            File tmp = new File(dir, KEPT + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(tmp)) {
                out.write(root.toString().getBytes(StandardCharsets.UTF_8));
            }
            tmp.renameTo(new File(dir, KEPT));
        } catch (Exception e) {
            AppLog.w("games: not kept (" + e.getClass().getSimpleName() + ")");
        }
    }

    /** The kept week, if there is one from the last 7 days. True if it gave games. */
    private boolean restore() {
        File f = dir == null ? null : new File(dir, KEPT);
        if (f == null || !f.exists()) return false;
        try {
            byte[] data = new byte[(int) f.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int got = 0;
                for (int n; got < data.length && (n = in.read(data, got, data.length - got)) > 0; ) got += n;
            }
            JSONObject root = new JSONObject(new String(data, StandardCharsets.UTF_8));
            long at = root.optLong("at");
            if (System.currentTimeMillis() - at > WEEK_MS) return false;   // its far games come again with the network
            JSONArray list = root.getJSONArray("games");
            Map<String, Game> got = new HashMap<>();
            // Kept by a version without the long names, or with fewer leagues.
            boolean older = root.optInt("leagues") != LEAGUES.length || root.optInt("version") != KEPT_VERSION;
            for (int i = 0; i < list.length(); i++) {
                JSONObject o = list.getJSONObject(i);
                Game g = new Game();
                g.id = o.getString("id");
                g.league = o.optString("league");
                g.home = o.optString("home");
                g.away = o.optString("away");
                g.homeScore = o.optString("homeScore");
                g.awayScore = o.optString("awayScore");
                g.state = o.optString("state", "pre");
                g.type = o.optString("type");
                g.detail = o.optString("detail");
                g.homeId = o.optString("homeId", null);
                g.awayId = o.optString("awayId", null);
                g.homeLogoUrl = o.optString("homeLogoUrl", null);
                g.awayLogoUrl = o.optString("awayLogoUrl", null);
                g.homeFull = o.optString("homeFull");
                g.race = o.optBoolean("race");
                if (!g.race && (g.homeFull.isEmpty() || o.optString("awayFull").isEmpty())) older = true;
                g.awayFull = o.optString("awayFull");
                g.channels = o.optString("channels");
                g.venue = o.optString("venue");
                g.start = o.optLong("start");
                got.put(g.id, g);
            }
            if (got.isEmpty()) return false;
            week.putAll(got);
            all = new ArrayList<>(got.values());
            loadedAt = root.optLong("loaded");
            // The month pages are asked again only once it's 3 hours old; at once if it has no game ahead (this fork:
            // it may come from before the next months were looked for).
            weekAt = ahead(got.values(), System.currentTimeMillis()) > 0 && !older ? at : 0;
            return true;
        } catch (Exception e) {
            AppLog.w("games: kept list not read (" + e.getClass().getSimpleName() + ")");
            return false;
        }
    }

    static String fetch(String url) throws IOException {
        return new String(bytes(url), StandardCharsets.UTF_8);
    }

    /** https only, no redirects, 15 s, at most 2 MB. */
    private static byte[] bytes(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(15_000);
            c.setReadTimeout(15_000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", AGENT);
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    if (out.size() > 2 * 1024 * 1024) throw new IOException("too large");
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }
}
