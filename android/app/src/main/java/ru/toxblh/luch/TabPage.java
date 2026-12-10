// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.util.Locale;

/**
 * The browser tab a video was cast from (PROTOCOL.md 4b, "The page"): its title, by the text rule of episodes, and its
 * icon, an http(s) link the receiver may fetch as it would the media's poster ("" when it may not).
 */
final class TabPage {
    static final int TITLE_MAX = 200, ICON_MAX = 2048;

    /** "" when none. */
    final String title, icon;

    private TabPage(String title, String icon) {
        this.title = title;
        this.icon = icon;
    }

    /** {@code page} of a media message, or null when it says nothing usable. */
    static TabPage parse(Object page, String sender, boolean direct, MediaLink.Resolver dns) {
        if (!(page instanceof JSONObject)) return null;
        JSONObject p = (JSONObject) page;
        Object t = p.opt("title"), i = p.opt("icon");
        String title = t instanceof String ? EpisodeNav.text((String) t, TITLE_MAX) : "";
        String icon = i instanceof String ? icon((String) i, sender, direct, dns) : "";
        return title.isEmpty() && icon.isEmpty() ? null : new TabPage(title, icon);
    }

    private static String icon(String url, String sender, boolean direct, MediaLink.Resolver dns) {
        if (url.length() > ICON_MAX || !url.matches("(?i)^https?://.*")) return "";
        try {
            MediaLink.check(url, sender, direct, dns);
            return url;
        } catch (MediaLink.BadLink | RuntimeException bad) {
            return "";   // an icon that may not be fetched is not shown; the video still plays
        }
    }

    /** What goes over the media's title: the tab's title, or "" when it says the same. */
    String line(String mediaTitle) {
        String m = mediaTitle == null ? "" : EpisodeNav.text(mediaTitle, TITLE_MAX);
        return title.toLowerCase(Locale.ROOT).equals(m.toLowerCase(Locale.ROOT)) ? "" : title;
    }
}
