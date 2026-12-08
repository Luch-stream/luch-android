// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Just enough XML for UPnP: the text of an element by its local name (any namespace prefix), every element of a name,
 * escaping. A renderer's description and SOAP answers are small and flat; a parser would be more than they need, and
 * TVs write them loosely (prefixes, odd namespaces) in ways a strict one refuses. As luch-linux's tv/xml.rs. Plain Java.
 */
final class TvXml {
    private TvXml() {
    }

    /** The unescaped, trimmed text of the first {@code <tag>} (or {@code <x:tag>}), null when there is none. */
    static String text(String xml, String tag) {
        if (xml == null) return null;
        Matcher m = element(tag).matcher(xml);
        return m.find() ? unescape(m.group(2)).trim() : null;
    }

    /** The inner XML of every {@code <tag>}, in order. */
    static List<String> all(String xml, String tag) {
        List<String> out = new ArrayList<>();
        if (xml == null) return out;
        Matcher m = element(tag).matcher(xml);
        while (m.find()) out.add(m.group(2));
        return out;
    }

    private static Pattern element(String tag) {
        String t = Pattern.quote(tag);
        return Pattern.compile("<((?:[\\w.-]+:)?" + t + ")(?:\\s[^>]*)?>(.*?)</\\1\\s*>", Pattern.DOTALL);
    }

    static String escape(String s) {
        StringBuilder b = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': b.append("&amp;"); break;
                case '<': b.append("&lt;"); break;
                case '>': b.append("&gt;"); break;
                case '"': b.append("&quot;"); break;
                case '\'': b.append("&apos;"); break;
                default: b.append(c);
            }
        }
        return b.toString();
    }

    static String unescape(String s) {
        if (s.indexOf('&') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            char c = s.charAt(i);
            int semi = c == '&' ? s.indexOf(';', i) : -1;
            if (semi < 0 || semi - i > 10) {
                b.append(c);
                i++;
                continue;
            }
            String e = s.substring(i + 1, semi);
            String r;
            switch (e) {
                case "amp": r = "&"; break;
                case "lt": r = "<"; break;
                case "gt": r = ">"; break;
                case "quot": r = "\""; break;
                case "apos": r = "'"; break;
                default:
                    r = null;
                    try {
                        if (e.startsWith("#x")) r = new String(Character.toChars(Integer.parseInt(e.substring(2), 16)));
                        else if (e.startsWith("#")) r = new String(Character.toChars(Integer.parseInt(e.substring(1))));
                    } catch (IllegalArgumentException ignored) {
                        // not an entity: kept as it is
                    }
            }
            if (r == null) {
                b.append(c);
                i++;
            } else {
                b.append(r);
                i = semi + 1;
            }
        }
        return b.toString();
    }
}
