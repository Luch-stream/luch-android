// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

import java.net.InetAddress;

/** A cast's page (PROTOCOL.md 4b, "The page"): its title by the text rule, its icon only where a poster may be. */
public class TabPageTest {
    private static MediaLink.Resolver to(String ip) {
        return host -> new InetAddress[]{InetAddress.getByName(ip)};
    }

    private static TabPage page(String json, boolean direct) throws Exception {
        return TabPage.parse(new JSONObject("{\"page\":" + json + "}").opt("page"), "192.168.1.20", direct,
                to("93.184.216.34"));
    }

    @Test
    public void titleAndIconTaken() throws Exception {
        TabPage p = page("{\"title\":\"Frieren — watch online\",\"icon\":\"https://kodik.example/favicon.ico\"}", true);
        assertEquals("Frieren — watch online", p.title);
        assertEquals("https://kodik.example/favicon.ico", p.icon);
    }

    @Test
    public void titleCleanedByTheTextRule() throws Exception {
        TabPage p = page("{\"title\":\"  a\\u202Eb\\n\\tc  \"}", true);
        assertEquals("a b c", p.title);
        StringBuilder longOne = new StringBuilder();
        for (int i = 0; i < 300; i++) longOne.append('x');
        assertEquals(200, page("{\"title\":\"" + longOne + "\"}", true).title.length());
    }

    @Test
    public void iconOnlyHttpAndOnlyWhereItMayBeFetched() throws Exception {
        assertEquals("", page("{\"title\":\"t\",\"icon\":\"data:image/png;base64,AAAA\"}", true).icon);
        assertEquals("", page("{\"title\":\"t\",\"icon\":\"HTTPS://a.example/f.ico\"}", true).icon);
        assertEquals("", page("{\"title\":\"t\",\"icon\":\"file:///etc/passwd\"}", true).icon);
        // a direct link into the TV's network, not the sender's: refused as the media would be
        assertEquals("", TabPage.parse(new JSONObject("{\"title\":\"t\",\"icon\":\"http://10.0.0.1/f.ico\"}"), "192.168.1.20", true,
                to("10.0.0.1")).icon);
        // the sender relays it
        assertEquals("http://192.168.1.20:47810/t/icon", TabPage.parse(
                new JSONObject("{\"icon\":\"http://192.168.1.20:47810/t/icon\"}"), "192.168.1.20", false,
                to("192.168.1.20")).icon);
        StringBuilder huge = new StringBuilder("https://a.example/");
        while (huge.length() <= 2048) huge.append('a');
        assertEquals("", page("{\"title\":\"t\",\"icon\":\"" + huge + "\"}", true).icon);
    }

    @Test
    public void noPageIsNone() throws Exception {
        assertNull(TabPage.parse(null, "192.168.1.20", true, to("93.184.216.34")));
        assertNull(TabPage.parse("text", "192.168.1.20", true, to("93.184.216.34")));
        assertNull(page("{\"title\":\"  \",\"icon\":7}", true));
    }

    @Test
    public void theLineOverTheTitleIsTheTabsTitleUnlessTheSame() throws Exception {
        TabPage p = page("{\"title\":\"Kodik — Frieren\"}", true);
        assertEquals("Kodik — Frieren", p.line("Frieren · S1 E5"));
        assertEquals("", p.line("Kodik — Frieren"));
        assertEquals("", p.line(" kodik — frieren "));
    }
}
