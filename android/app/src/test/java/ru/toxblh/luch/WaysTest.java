// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class WaysTest {
    private static Luch.Receiver r(String id) {
        return new Luch.Receiver(id, "Living room TV", "", "192.168.1.10", 47800, "", 47802);
    }

    private static Ways.Way way(String key) {
        return new Ways.Way(key, key + ":1", Ways.can(key));
    }

    @Test
    public void theWayComesFromTheKindAndTheId() {
        assertEquals("luch", Ways.of("luch", "3f0c2a8e-9d1b-4c7e-8a55-0b6f2d9e1c47", null));
        assertEquals("browser", Ways.of("luch", "web-3f0c2a8e", null));
        assertEquals("cast", Ways.of("cast", "cast:1c4f", null));
        assertEquals("miracast", Ways.of("miracast", "miracast:aa", null));
        assertEquals("mice", Ways.of("miracast", "miracast:aa", "mice"));
        assertEquals("mice", Ways.of("miracast", "mice:aa", null));
        assertNull(Ways.of("roku", "roku:1", null));
    }

    @Test
    public void aReceiverThePhoneFoundIsReachedByLuchOrItsBrowser() {
        List<Ways.Way> luch = Ways.forReceiver(r("3f0c2a8e"));
        assertEquals(1, luch.size());
        assertEquals("luch", luch.get(0).key);
        assertEquals("browser", Ways.forReceiver(r("web-1")).get(0).key);
    }

    @Test
    public void badgesSayWhatTheWayCanDo() {
        assertEquals(Arrays.asList("fast", "mirror", "media"), Ways.badges(way("luch"), true));
        // A browser mirrors, but not at Luch's delay, and plays no files.
        assertEquals(Collections.singletonList("mirror"), Ways.badges(way("browser"), true));
        assertEquals(Arrays.asList("mirror", "media"), Ways.badges(way("cast"), true));
        assertEquals(Collections.singletonList("media"), Ways.badges(way("dlna"), true));
        assertEquals(Collections.singletonList("mirror"), Ways.badges(way("miracast"), true));
        assertEquals(Arrays.asList("mirror", "media"), Ways.badges(way("airplay"), true));
        // An AirPlay speaker: its row says audio and volume only, and no screen.
        Ways.Way speaker = new Ways.Way("airplay", "airplay:1", Arrays.asList("audio", "volume"));
        assertEquals(Arrays.asList("audio", "speaker"), Ways.badges(speaker, false));
        assertTrue(Ways.saysNoMirror(speaker));
        // Cast mirrors; a sender that does not mirror over it says so on its row.
        assertFalse(Ways.saysNoMirror(way("cast")));
        Ways.Way mediaOnly = new Ways.Way("cast", "cast:1", Arrays.asList("media", "photo"));
        assertEquals(Collections.singletonList("media"), Ways.badges(mediaOnly, true));
        assertTrue(Ways.saysNoMirror(mediaOnly));
        assertFalse(Ways.saysNoMirror(way("dlna")));
    }

    @Test
    public void theBestWayIsUsedUnlessAnotherWasPicked() {
        List<Ways.Way> ways = Arrays.asList(way("dlna"), way("cast"), way("luch"));
        assertEquals("luch", Ways.chosen(ways, null).key);
        assertEquals("dlna", Ways.chosen(ways, "dlna").key);
        assertEquals("luch", Ways.chosen(ways, "airplay").key); // picked once, gone since
    }

    @Test
    public void everyWayAndBadgeHasItsWordsInEveryLanguageAndItsIcons() throws Exception {
        for (String dir : new String[] {"values", "values-ru", "values-it", "values-uk"}) {
            String xml = new String(Files.readAllBytes(new File("src/main/res/" + dir + "/ways.xml").toPath()),
                    StandardCharsets.UTF_8);
            for (String w : Ways.ALL) {
                assertTrue(dir + " " + w, xml.contains("name=\"way_" + w + "_name\">"));
                assertTrue(dir + " " + w, xml.contains("name=\"way_" + w + "_line\">"));
            }
            for (String b : Ways.BADGES) assertTrue(dir + " " + b, xml.contains("name=\"badge_" + b + "_name\">"));
            for (String k : new String[] {"auto", "other_ways", "ways", "way_cast_line_no_mirror",
                    "way_airplay_line_no_mirror"}) {
                assertTrue(dir + " " + k, xml.contains("name=\"" + (k.startsWith("way_") ? k : "ways_" + k) + "\">"));
            }
        }
        for (String w : Ways.ALL) assertTrue(w, new File("src/main/res/drawable/ic_way_" + w + ".xml").isFile());
        for (String b : Ways.BADGES) assertTrue(b, new File("src/main/res/drawable/ic_badge_" + b + ".xml").isFile());
    }
}
