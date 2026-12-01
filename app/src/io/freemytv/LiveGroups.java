package io.freemytv;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Live TV (this fork): the groups the Channels filter gathers its categories in (TV Aberta, Países, Esporte), by the
 * first words of each category's name. A category that matches none stays on its own, after the groups.
 */
final class LiveGroups {
    private LiveGroups() {}

    /** The groups, in the order they show. */
    static final String[] NAMES = {"TV Aberta", "Países", "Esporte", "Filmes e Séries", "24h", "Variedades"};
    private static final int ALL_DAY = 4;   // "24h": by "24h" or "24 horas" anywhere in the name, before the others

    // What a name starts with (lower case, without accents), per group.
    private static final String[][] STARTS = {
        {"abertos", "aberta", "band", "globo", "record", "sbt", "rede tv", "redetv", "cultura", "tv brasil", "gazeta",
            "tv aberta"},
        {"africa", "alemanha", "arabia", "argentina", "australia", "austria", "belgica", "bolivia",
            "bulgaria", "canada", "chile", "china", "colombia", "coreia", "croacia", "dinamarca", "equador",
            "escocia", "eslovenia", "espanha", "estados unidos", "eua", "usa", "filipinas", "finlandia", "franca",
            "grecia", "holanda", "hungria", "india", "inglaterra", "irlanda", "israel", "italia", "japao", "latino",
            "mexico", "noruega", "paises", "paquistao", "paraguai", "peru", "polonia", "portugal", "reino unido",
            "romenia", "russia", "servia", "suecia", "suica", "tailandia", "turquia", "ucrania", "uruguai",
            "venezuela"},
        {"esporte", "esportes", "jogos", "copinha", "copinhas", "estaduais", "formula", "f1", "goat", "dazn", "espn", "mls", "sporty", "sportynet",
            "nba", "nfl", "nhl", "premiere", "sportv", "combate", "ufc", "futebol", "tenis", "eventos", "ppv",
            "campeonato", "brasileirao", "libertadores", "champions", "fifa", "motorsport", "golf", "lutas",
            "apple tv", "disney", "amazon", "prime video", "paramount", "hbo max"},
        {"filmes", "legendados", "hbo", "telecine"},
        {},
        {"a fazenda", "variedades", "documentario", "documentarios", "art & music"},
    };

    /** Channels categories left out altogether (their channels too): lower case, without accents. */
    private static final String[] HIDDEN = {"4k"};

    /** A Channels category not to show. */
    static boolean hidden(String label) {
        String n = Normalizer.normalize(label, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).trim();
        for (String h : HIDDEN) if (n.equals(h)) return true;
        return false;
    }

    /** The group a Channels category belongs to (its index in NAMES), or -1. */
    static int of(String label) {
        String n = Normalizer.normalize(label, Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).trim();
        if (n.contains("24h") || n.contains("24 horas")) return ALL_DAY;
        for (int g = 0; g < STARTS.length; g++) {
            for (String start : STARTS[g]) {
                // The whole first word(s), not a piece of one: "band" is Band, not "Bandas".
                if (n.startsWith(start) && (n.length() == start.length() || !Character.isLetter(n.charAt(start.length())))) {
                    return g;
                }
            }
        }
        return -1;
    }
}
