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

    /**
     * A show takes the way picked by hand when that way does it, else the TV's best way that does (as the Mac's
     * WayPicks and luchd's pick): AirPlay picked on a Luch TV plays videos, its photos go by Luch when that AirPlay
     * shows none, and the phone's screen always goes by Luch (no way but Luch's shows it from the phone).
     */
    @Test
    public void aShowTakesThePickedWayWhenItDoesIt() {
        Ways.Way luch = way("luch");
        Ways.Way oldAirPlay = new Ways.Way("airplay", "airplay:1", Collections.singletonList("media"));
        Ways.Way pairedAirPlay = new Ways.Way("airplay", "airplay:2", Arrays.asList("media", "photo"));
        Ways.Way dlna = new Ways.Way("dlna", "dlna:1", Arrays.asList("media", "photo", "volume"));
        List<Ways.Way> tv = Arrays.asList(luch, oldAirPlay);
        assertEquals("luch", Ways.forShow(tv, null, "media").key);
        assertEquals("airplay", Ways.forShow(tv, "airplay", "media").key);
        assertEquals("luch", Ways.forShow(tv, "airplay", "photo").key);
        assertEquals("luch", Ways.forShow(tv, "airplay", "mirror").key);
        assertEquals("luch", Ways.forShow(tv, "airplay", "apps").key);
        assertEquals("airplay", Ways.forShow(Arrays.asList(luch, pairedAirPlay), "airplay", "photo").key);
        assertEquals("luch", Ways.forShow(tv, "luch", "media").key);
        // a TV without Luch: photos picked on an old-way AirPlay go by its DLNA; with no way that does it, the pick
        List<Ways.Way> noLuch = Arrays.asList(dlna, oldAirPlay);
        assertEquals("airplay", Ways.forShow(noLuch, "airplay", "media").key);
        assertEquals("dlna", Ways.forShow(noLuch, "airplay", "photo").key);
        assertEquals("airplay", Ways.forShow(Collections.singletonList(oldAirPlay), "airplay", "photo").key);
        assertEquals("dlna", Ways.forShow(noLuch, null, "media").key);
        // the gallery turns from videos to photos on one connection: the pick only when it does both
        assertEquals("luch", Ways.forShow(tv, "airplay", "photo+media").key);
        assertEquals("airplay", Ways.forShow(Arrays.asList(luch, pairedAirPlay), "airplay", "photo+media").key);
        assertEquals("dlna", Ways.forShow(noLuch, "airplay", "photo+media").key);
        // a pick whose way is gone, and a show no way of a TV without Luch does (its pick fails with why)
        assertEquals("luch", Ways.forShow(tv, "cast", "media").key);
        assertEquals("airplay", Ways.forShow(noLuch, "airplay", "apps").key);
        assertEquals("airplay", Ways.forShow(noLuch, "airplay", null).key);
    }

    /** What a TV's row offers: what any of its ways does (Luch's screen when AirPlay was picked for its videos). */
    @Test
    public void aRowOffersWhatAnyOfItsWaysDoes() {
        Ways.Way oldAirPlay = new Ways.Way("airplay", "airplay:1", Collections.singletonList("media"));
        assertTrue(Ways.canAny(Arrays.asList(way("luch"), oldAirPlay)).contains("mirror"));
        assertFalse(Ways.canAny(Collections.singletonList(oldAirPlay)).contains("mirror"));
        assertFalse(Ways.canAny(Collections.singletonList(oldAirPlay)).contains("photo"));
    }

    /**
     * Honest lines on the phone: an AirPlay way here plays videos and video links (photos too on a paired TV that
     * shows them), never the phone's screen; DLNA's says no screen too. Not the computers' "this computer's sound".
     */
    @Test
    public void aWayThatDoesNotMirrorHereSaysWhatItDoes() {
        assertEquals(R.string.way_airplay_line_no_mirror_media,
                Ways.line(new Ways.Way("airplay", "airplay:1", Collections.singletonList("media"))));
        assertEquals(R.string.way_airplay_line_no_mirror_photo,
                Ways.line(new Ways.Way("airplay", "airplay:2", Arrays.asList("media", "photo"))));
        assertEquals(R.string.way_airplay_line_no_mirror,
                Ways.line(new Ways.Way("airplay", "airplay:3", Arrays.asList("audio", "volume"))));
        assertEquals(R.string.way_airplay_line, Ways.line(way("airplay")));
        assertEquals(R.string.way_dlna_line_no_mirror,
                Ways.line(new Ways.Way("dlna", "dlna:1", Arrays.asList("media", "photo", "volume"))));
        assertEquals(R.string.way_cast_line_no_mirror,
                Ways.line(new Ways.Way("cast", "cast:1", Arrays.asList("media", "photo", "volume"))));
    }

    /** A Cast TV's row says the phone shows its screen there: CastScreen is a ScreenSink of ScreenSinks. */
    @Test
    public void aCastRowOffersTheScreen() {
        OtherTv tv = OtherTv.cast(java.util.Collections.singletonMap("id", "c1"), "Chromecast-c1", "192.168.1.40", 8009);
        assertTrue(tv.can().contains("mirror"));
        assertEquals(R.string.way_cast_line, Ways.line(tv.asWay()));
        assertEquals(Arrays.asList("mirror", "media"), Ways.badges(tv.asWay(), true));
        assertEquals("cast", Ways.forShow(Collections.singletonList(tv.asWay()), null, "mirror").key);
    }

    /** A way picked by hand that is not found now is said, and the automatic one goes instead. */
    @Test
    public void aPickedWayNotFoundNowIsSaid() {
        OtherTv cast = OtherTv.cast(java.util.Collections.singletonMap("id", "c1"), "Chromecast-c1", "192.168.1.40", 8009);
        // beside a Luch receiver: Google Cast picked, not found, so Luch's own way (null)
        assertTrue(ScreenSinks.pickedGone("cast", null));
        assertFalse(ScreenSinks.pickedGone("cast", cast));
        // a TV without Luch: AirPlay picked, only Google Cast found
        assertTrue(ScreenSinks.pickedGone("airplay", cast));
        assertFalse("nothing picked", ScreenSinks.pickedGone(null, cast));
        assertFalse("Luch picked: Luch's own way", ScreenSinks.pickedGone("luch", null));
    }

    @Test
    public void everyWayAndBadgeHasItsWordsInEveryLanguageAndItsIcons() throws Exception {
        for (String dir : new String[] {"values", "values-zh-rCN", "values-ru", "values-it", "values-uk"}) {
            String xml = new String(Files.readAllBytes(new File("src/main/res/" + dir + "/ways.xml").toPath()),
                    StandardCharsets.UTF_8);
            for (String w : Ways.ALL) {
                assertTrue(dir + " " + w, xml.contains("name=\"way_" + w + "_name\">"));
                assertTrue(dir + " " + w, xml.contains("name=\"way_" + w + "_line\">"));
            }
            for (String b : Ways.BADGES) assertTrue(dir + " " + b, xml.contains("name=\"badge_" + b + "_name\">"));
            for (String k : new String[] {"auto", "other_ways", "ways", "way_cast_line_no_mirror",
                    "way_airplay_line_no_mirror",
                    "way_airplay_line_no_mirror_media", "way_airplay_line_no_mirror_photo", "way_dlna_line_no_mirror"}) {
                assertTrue(dir + " " + k, xml.contains("name=\"" + (k.startsWith("way_") ? k : "ways_" + k) + "\">"));
            }
        }
        for (String w : Ways.ALL) assertTrue(w, new File("src/main/res/drawable/ic_way_" + w + ".xml").isFile());
        for (String b : Ways.BADGES) assertTrue(b, new File("src/main/res/drawable/ic_badge_" + b + ".xml").isFile());
    }

    /**
     * Files: Luch, Cast, DLNA, AirPlay as before, then Miracast (made into its screen stream on the phone) only when no
     * other way does them or picked by hand; the screen keeps Miracast on the network next to Cast.
     */
    @Test
    public void filesGoByMiracastLastOfAll() {
        List<String> files = Arrays.asList("media", "photo", "doc");
        Ways.Way mice = new Ways.Way("mice", "mice:1", Arrays.asList("mirror", "media", "photo", "doc"));
        Ways.Way direct = new Ways.Way("miracast", "miracast:1", Arrays.asList("mirror", "media", "photo", "doc"));
        Ways.Way dlna = new Ways.Way("dlna", "dlna:1", Arrays.asList("media", "photo", "doc", "volume"));
        Ways.Way air = new Ways.Way("airplay", "airplay:1", Arrays.asList("mirror", "media", "photo", "doc"));
        for (String need : files) {
            assertEquals("dlna", Ways.forShow(Arrays.asList(mice, direct, dlna), null, need).key);
            assertEquals("airplay", Ways.forShow(Arrays.asList(mice, direct, air), null, need).key);
            assertEquals("mice", Ways.forShow(Arrays.asList(direct, mice), null, need).key);
            assertEquals("picked by hand", "mice", Ways.forShow(Arrays.asList(mice, dlna), "mice", need).key);
        }
        assertEquals("mice", Ways.forShow(Arrays.asList(mice, dlna, air), null, "mirror").key);
        assertEquals("dlna", Ways.chosen(Arrays.asList(mice, dlna), null).key);
    }
}
