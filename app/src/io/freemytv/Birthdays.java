package io.freemytv;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * This fork: the line under the greeting that reminds of a birthday two days ahead, the day before and on the day. The
 * names and dates come from config.properties (birthdays), which stays on the computer that builds the app: never here.
 */
final class Birthdays {
    private Birthdays() {}

    private static final int AHEAD = 2;

    /** The reminder for that moment, or "". */
    static String line(long now) {
        return line(now, Config.BIRTHDAYS, "pt".equals(Ui.language));
    }

    /** list: "DD/MM name; DD/MM name". In Portuguese a name may bring its own article ("do Pai"). */
    static String line(long now, String list, boolean portuguese) {
        StringBuilder out = new StringBuilder();
        for (int d = 0; d <= AHEAD; d++) {
            Calendar c = Calendar.getInstance();
            c.setTimeInMillis(now);
            c.add(Calendar.DAY_OF_YEAR, d);
            String day = String.format(Locale.ROOT, "%02d/%02d", c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.MONTH) + 1);
            List<String> names = new ArrayList<>();
            for (String one : list.split(";")) {
                String s = one.trim();
                if (s.length() > 6 && s.startsWith(day + " ")) names.add(s.substring(6).trim());
            }
            if (names.isEmpty()) continue;
            if (out.length() > 0) out.append("  \u00b7  ");
            out.append(Ui.trf(d == 0 ? "birthday|Today is the birthday of {names}" : d == 1 ? "birthday|Tomorrow is the birthday of {names}"
                    : "birthday|In 2 days it's the birthday of {names}", "names", join(names, portuguese)));
        }
        return out.toString();
    }

    /** "de Ana, Bia e Caio"; with an article among them, each takes its own: "de Ana e do Pai". */
    static String join(List<String> names, boolean portuguese) {
        boolean articles = false;
        for (String n : names) articles |= article(n);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) b.append(i < names.size() - 1 ? ", " : portuguese ? " e " : " & ");
            if (portuguese && !article(names.get(i)) && (i == 0 || articles)) b.append("de ");
            b.append(names.get(i));
        }
        return b.toString();
    }

    private static boolean article(String name) {
        return name.startsWith("do ") || name.startsWith("da ");
    }
}
