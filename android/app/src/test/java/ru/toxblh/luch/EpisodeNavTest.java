// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import androidx.media3.common.Player;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Iterator;
import java.util.Set;
import java.util.TreeSet;

public class EpisodeNavTest {
    private static final String FULL = "{\"show\":\"Show\",\"season\":1,\"episode\":5,\"title\":\"Five\","
            + "\"prev\":{\"season\":1,\"episode\":4,\"title\":\"Four\"},"
            + "\"next\":{\"season\":2,\"episode\":1,\"title\":\"One\"},\"outro_at\":1280.0,\"by\":\"kodik\"}";

    private static EpisodeNav nav(String json) throws Exception {
        return EpisodeNav.parse(new JSONObject("{\"nav\":" + json + "}").opt("nav"));
    }

    private static Set<String> keys(JSONObject o) {
        Set<String> k = new TreeSet<>();
        for (Iterator<String> i = o.keys(); i.hasNext(); ) k.add(i.next());
        return k;
    }

    private static Set<String> set(String... s) {
        return new TreeSet<>(Arrays.asList(s));
    }

    @Test
    public void cleanKeepsOnlyTheFieldsOfTheRule() throws Exception {
        JSONObject c = EpisodeNav.clean(new JSONObject("{\"show\":\"S\",\"title\":\"T\",\"season\":1,\"episode\":2,"
                + "\"outro_at\":1200,\"by\":\"kodik\",\"url\":\"http://x\",\"extra\":[1,{\"a\":2}],"
                + "\"prev\":{\"season\":1,\"episode\":1,\"title\":\"P\",\"url\":\"u\",\"prev\":{\"title\":\"deep\"}},"
                + "\"next\":{\"episode\":3,\"list\":[1]}}"));
        assertEquals(set("show", "title", "season", "episode", "outro_at", "by", "prev", "next"), keys(c));
        assertEquals(set("season", "episode", "title"), keys(c.getJSONObject("prev")));
        assertEquals(set("episode"), keys(c.getJSONObject("next")));
        assertNull("not an object: no nav", EpisodeNav.clean(new JSONArray("[1]")));
        assertNull(EpisodeNav.clean(JSONObject.NULL));
    }

    @Test
    public void cleanSidesThatAreNotObjectsAreNull() throws Exception {
        JSONObject c = EpisodeNav.clean(new JSONObject("{\"prev\":\"yes\",\"next\":[1]}"));
        assertTrue(c.isNull("prev"));
        assertTrue(c.isNull("next"));
        assertTrue(c.has("prev"));
        assertFalse("absent stays absent", EpisodeNav.clean(new JSONObject("{}")).has("next"));
    }

    @Test
    public void cleanNumbers() throws Exception {
        JSONObject c = EpisodeNav.clean(new JSONObject("{\"season\":\"1\",\"episode\":9007199254740991,"
                + "\"outro_at\":9007199254740992,\"next\":{\"season\":-1,\"episode\":12.5}}"));
        assertFalse("a numeric string is dropped", c.has("season"));
        assertEquals(9007199254740991L, c.getLong("episode"));
        assertFalse("past 2^53-1", c.has("outro_at"));
        assertFalse("negative", c.getJSONObject("next").has("season"));
        assertEquals(12.5, c.getJSONObject("next").getDouble("episode"), 0);
        assertFalse("1e400", EpisodeNav.clean(new JSONObject("{\"episode\":1e400}")).has("episode"));
        assertFalse(EpisodeNav.clean(new JSONObject("{\"episode\":true}")).has("episode"));
        assertEquals(-1, nav("{\"next\":{},\"outro_at\":9007199254740992}").outroAtMs);
    }

    @Test
    public void cleanBy() throws Exception {
        assertEquals("kodik", EpisodeNav.clean(new JSONObject("{\"by\":\"Kodik\"}")).getString("by"));
        assertEquals("my-site.tv_2", EpisodeNav.clean(new JSONObject("{\"by\":\"my-site.tv_2\"}")).getString("by"));
        assertFalse(EpisodeNav.clean(new JSONObject("{\"by\":\"bad by!\"}")).has("by"));
        assertFalse(EpisodeNav.clean(new JSONObject("{\"by\":\"\"}")).has("by"));
        assertFalse(EpisodeNav.clean(new JSONObject("{\"by\":7}")).has("by"));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 41; i++) b.append('a');
        assertFalse("41 characters", EpisodeNav.clean(new JSONObject("{\"by\":\"" + b + "\"}")).has("by"));
        assertEquals(40, EpisodeNav.clean(new JSONObject("{\"by\":\"" + b.substring(1) + "\"}")).getString("by")
                .length());
        assertEquals("kodik", nav("{\"by\":\"KODIK\"}").by);
        assertNull(nav("{\"by\":\"no way\"}").by);
    }

    @Test
    public void cleanTextInvisibleAndSeparatorCharactersBecomeSpaces() throws Exception {
        JSONObject o = new JSONObject();
        o.put("show", "a b c​d‌e‍f⁠g⁤h⁥i﻿j￹k￺l￻m");
        o.put("title", " ​﻿  ");
        JSONObject c = EpisodeNav.clean(o);
        assertEquals("a b c d e f g h i j k l m", c.getString("show"));
        assertFalse("empty after cleaning: dropped", c.has("title"));
    }

    @Test
    public void cleanTextIsCutTo200CodePoints() throws Exception {
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < 199; i++) t.append('x');
        t.append("😀😀");   // two emoji: the 200th and 201st code points
        JSONObject o = new JSONObject();
        o.put("title", t.toString());
        o.put("next", new JSONObject().put("title", t.toString()));
        JSONObject c = EpisodeNav.clean(o);
        String cut = c.getString("title");
        assertEquals(EpisodeNav.TEXT_MAX, cut.codePointCount(0, cut.length()));
        assertTrue("the pair kept whole", cut.endsWith("x😀"));
        assertEquals(cut, c.getJSONObject("next").getString("title"));
        StringBuilder u = new StringBuilder();
        for (int i = 0; i < 199; i++) u.append('y');
        u.append("😀");
        assertEquals("200 code points (201 chars) stay", u.toString(),
                EpisodeNav.clean(new JSONObject().put("show", u.toString())).getString("show"));
    }

    @Test
    public void navFailedDetailFollowsTheTextRuleCutTo300() {
        assertEquals("page closed", EpisodeNav.detail(" page\n‮closed\t "));
        assertEquals("", EpisodeNav.detail("​ "));
        assertEquals("", EpisodeNav.detail(null));
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < 299; i++) d.append('d');
        d.append(" 😀tail");
        String c = EpisodeNav.detail(d.toString());
        assertEquals("cut at 300, the space left at the end trimmed", 299, c.codePointCount(0, c.length()));
        assertEquals(EpisodeNav.DETAIL_MAX, EpisodeNav.detail(d.substring(0, 299) + "😀😀")
                .codePointCount(0, 301));
    }

    @Test
    public void textCutLeavesNoSpaceAtTheEnd() throws Exception {
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < 199; i++) t.append('x');
        t.append(" more");
        assertEquals(199, EpisodeNav.clean(new JSONObject().put("title", t.toString())).getString("title").length());
    }

    @Test
    public void outroAtWithTheLengthUnknownNeedsAMinute() throws Exception {
        assertEquals("under 60 s: ignored", -1, nav("{\"next\":{},\"outro_at\":30}").cardAt(-1, false));
        assertEquals(-1, nav("{\"next\":{},\"outro_at\":59.9}").cardAt(0, false));
        assertEquals("60 s and on: taken", 60_000, nav("{\"next\":{},\"outro_at\":60}").cardAt(-1, false));
        assertEquals(1_280_000, nav("{\"next\":{},\"outro_at\":1280}").cardAt(-1, false));
    }

    @Test
    public void onlyRealPlaybackCounts() {
        assertTrue(EpisodeNav.Ending.counts(Player.STATE_READY, true, Player.PLAYBACK_SUPPRESSION_REASON_NONE));
        assertFalse("buffering", EpisodeNav.Ending.counts(Player.STATE_BUFFERING, true,
                Player.PLAYBACK_SUPPRESSION_REASON_NONE));
        assertFalse("paused", EpisodeNav.Ending.counts(Player.STATE_READY, false,
                Player.PLAYBACK_SUPPRESSION_REASON_NONE));
        assertFalse("audio focus lost", EpisodeNav.Ending.counts(Player.STATE_READY, true,
                Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS));
        assertFalse(EpisodeNav.Ending.counts(Player.STATE_IDLE, true, Player.PLAYBACK_SUPPRESSION_REASON_NONE));
        assertFalse(EpisodeNav.Ending.counts(Player.STATE_ENDED, true, Player.PLAYBACK_SUPPRESSION_REASON_NONE));
    }

    @Test
    public void readsEverything() throws Exception {
        EpisodeNav n = nav(FULL);
        assertNotNull(n);
        assertEquals("Show", n.show);
        assertEquals("S1 E5 · Five", EpisodeNav.label(n.now));
        assertEquals("S1 E4 · Four", EpisodeNav.label(n.prev));
        assertEquals("S2 E1 · One", EpisodeNav.label(n.next));
        assertEquals(1_280_000, n.outroAtMs);
        assertTrue(n.has("prev"));
        assertTrue(n.has("next"));
        assertFalse(n.has("sideways"));
    }

    @Test
    public void absentOrNullOrWrongIsNoNav() throws Exception {
        assertNull(EpisodeNav.parse(null));
        assertNull(EpisodeNav.parse(JSONObject.NULL));
        assertNull(EpisodeNav.parse("text"));
        assertNull(EpisodeNav.parse(5));
        assertNull(nav("[1,2]"));
    }

    @Test
    public void onlyTheSidesThatAreThere() throws Exception {
        EpisodeNav first = nav("{\"prev\":null,\"next\":{\"episode\":2}}");
        assertFalse(first.has("prev"));
        assertTrue(first.has("next"));
        EpisodeNav last = nav("{\"prev\":{\"episode\":9}}");
        assertTrue(last.has("prev"));
        assertFalse("absent next", last.has("next"));
        EpisodeNav none = nav("{}");
        assertFalse(none.has("prev"));
        assertFalse(none.has("next"));
        // An empty object is still an episode: the button shows without a label.
        assertTrue(nav("{\"next\":{}}").has("next"));
        // Not an object: as if absent.
        assertFalse(nav("{\"next\":\"yes\",\"prev\":3}").has("next"));
    }

    @Test
    public void wrongTypesReadAsAbsent() throws Exception {
        EpisodeNav n = nav("{\"season\":\"one\",\"episode\":true,\"title\":7,\"outro_at\":\"soon\","
                + "\"next\":{\"season\":-1,\"episode\":\"2\",\"title\":null}}");
        assertNotNull(n);
        assertEquals("", EpisodeNav.label(n.now));
        assertEquals("", EpisodeNav.label(n.next));
        assertEquals(-1, n.outroAtMs);
        assertEquals(-1, nav("{\"outro_at\":-5}").outroAtMs);
    }

    @Test
    public void labels() throws Exception {
        assertEquals("E6 · Title", EpisodeNav.label(nav("{\"next\":{\"episode\":6,\"title\":\"Title\"}}").next));
        assertEquals("Title", EpisodeNav.label(nav("{\"next\":{\"title\":\"Title\"}}").next));
        assertEquals("S1 E6", EpisodeNav.label(nav("{\"next\":{\"season\":1,\"episode\":6}}").next));
        assertEquals("E12.5 · Recap", EpisodeNav.label(nav("{\"next\":{\"episode\":12.5,\"title\":\"Recap\"}}").next));
        assertEquals("S2", EpisodeNav.label(nav("{\"next\":{\"season\":2}}").next));
        assertEquals("E3", EpisodeNav.label(nav("{\"next\":{\"episode\":3,\"title\":\"  \"}}").next));
        assertEquals("", EpisodeNav.label(null));
    }

    @Test
    public void controlAndBidiCharactersBecomeOneSpace() throws Exception {
        EpisodeNav n = nav("{\"show\":\" A\\nB\\r\\nC \","
                + "\"next\":{\"episode\":2,\"title\":\"One\\ttwo\\u0000three\\u001f\\u007ffour\\u0085five\\u009f\"},"
                + "\"prev\":{\"title\":\"\\u200eL\\u200fR\\u202aa\\u202bb\\u202cc\\u202dd\\u202ee"
                + "\\u2066f\\u2067g\\u2068h\\u2069i\\u061cj   k\\u202e\"}}");
        assertEquals("A B C", n.show);
        assertEquals("E2 · One two three four five", EpisodeNav.label(n.next));
        assertEquals("L R a b c d e f g h i j k", EpisodeNav.label(n.prev));
        assertEquals("only controls: nothing", "",
                EpisodeNav.label(nav("{\"next\":{\"title\":\"\\n\\u202e\\t\"}}").next));
        assertEquals("Next episode · Two lines ▶",
                EpisodeNav.button("Next episode", nav("{\"next\":{\"title\":\"Two\\nlines\"}}").next, true));
    }

    @Test
    public void longTitlesAreCut() throws Exception {
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < 100; i++) t.append('x');
        String l = EpisodeNav.label(nav("{\"next\":{\"episode\":1,\"title\":\"" + t + "\"}}").next);
        assertTrue(l, l.startsWith("E1 · xxx"));
        assertTrue(l, l.endsWith("…"));
        assertEquals(EpisodeNav.TITLE_MAX, l.length() - "E1 · ".length());
    }

    @Test
    public void buttonTexts() throws Exception {
        EpisodeNav n = nav(FULL);
        assertEquals("◀ Previous episode · S1 E4 · Four", EpisodeNav.button("Previous episode", n.prev, false));
        assertEquals("Next episode · S2 E1 · One ▶", EpisodeNav.button("Next episode", n.next, true));
        assertEquals("Next episode ▶", EpisodeNav.button("Next episode", nav("{\"next\":{}}").next, true));
    }

    @Test
    public void whenTheCardComes() throws Exception {
        EpisodeNav n = nav(FULL);
        assertEquals("at outro_at", 1_280_000, n.cardAt(1_400_000, false));
        assertEquals("never live", -1, n.cardAt(-1, true));
        assertEquals("live even with outro_at", -1, n.cardAt(1_400_000, true));
        EpisodeNav plain = nav("{\"next\":{\"episode\":2}}");
        assertEquals("30 s before the end", 1_370_000, plain.cardAt(1_400_000, false));
        assertEquals("not for 2 minutes or less", -1, plain.cardAt(120_000, false));
        assertEquals(91_000, plain.cardAt(121_000, false));
        assertEquals("length unknown", -1, plain.cardAt(-1, false));
        assertEquals("no next, no card", -1, nav("{\"prev\":{\"episode\":1},\"outro_at\":10}").cardAt(1_400_000, false));
        // outro_at past the end is no use: the end itself goes on.
        assertEquals(1_370_000, nav("{\"next\":{},\"outro_at\":5000}").cardAt(1_400_000, false));
    }

    @Test
    public void outroAtBeforeHalfTheVideoIsIgnored() throws Exception {
        // A wrong outro_at (an intro end, seconds instead of a position) would cut the episode short.
        assertEquals("before half: the default", 1_370_000,
                nav("{\"next\":{},\"outro_at\":60}").cardAt(1_400_000, false));
        assertEquals("0 is before half too", 1_370_000, nav("{\"next\":{},\"outro_at\":0}").cardAt(1_400_000, false));
        assertEquals("at half it counts", 700_000, nav("{\"next\":{},\"outro_at\":700}").cardAt(1_400_000, false));
        assertEquals("at the very end: the default", 1_370_000,
                nav("{\"next\":{},\"outro_at\":1400}").cardAt(1_400_000, false));
        assertEquals("short video, bad outro_at: no card", -1,
                nav("{\"next\":{},\"outro_at\":10}").cardAt(100_000, false));
        assertEquals("short video, good outro_at", 90_000, nav("{\"next\":{},\"outro_at\":90}").cardAt(100_000, false));
    }

    @Test
    public void theCardCountsDownTenSecondsThenGoes() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        long dur = 1_400_000;
        assertEquals(-1, e.card(n, 1_000_000, dur, false, 0));
        assertFalse(e.cardUp());
        assertEquals(10, e.card(n, 1_370_000, dur, false, 1000));
        assertTrue(e.cardUp());
        assertEquals(10, e.card(n, 1_370_400, dur, false, 1400));
        assertEquals(9, e.card(n, 1_371_000, dur, false, 2000));
        assertEquals(1, e.card(n, 1_379_500, dur, false, 10_500));
        assertEquals("go", 0, e.card(n, 1_380_000, dur, false, 11_000));
    }

    @Test
    public void pauseHoldsTheCountdown() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        long dur = 1_400_000;
        assertEquals(10, e.card(n, 1_370_000, dur, false, 0, true));
        assertEquals(7, e.card(n, 1_373_000, dur, false, 3000, true));
        // Paused: the position stands, the count holds however long it is.
        assertEquals(7, e.card(n, 1_373_000, dur, false, 3500, false));
        assertEquals(7, e.card(n, 1_373_000, dur, false, 60_000, false));
        assertTrue(e.cardUp());
        // Played again: it goes on from where it held.
        assertEquals(7, e.card(n, 1_373_000, dur, false, 60_500, true));
        assertEquals(6, e.card(n, 1_374_000, dur, false, 61_000, true));
        assertEquals("go", 0, e.card(n, 1_380_000, dur, false, 67_000, true));
    }

    @Test
    public void pausedWhenTheCardComesItWaits() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        assertEquals(10, e.card(n, 1_375_000, 1_400_000, false, 0, false));
        assertEquals(10, e.card(n, 1_375_000, 1_400_000, false, 30_000, false));
        assertEquals(10, e.card(n, 1_375_000, 1_400_000, false, 30_400, true));
        assertEquals(9, e.card(n, 1_376_000, 1_400_000, false, 31_000, true));
    }

    @Test
    public void seekingBackBeforeTheCardTakesItAway() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        assertEquals(10, e.card(n, 1_375_000, 1_400_000, false, 0));
        assertEquals(-1, e.card(n, 600_000, 1_400_000, false, 5000));
        assertFalse(e.cardUp());
        assertEquals("a fresh 10 s", 10, e.card(n, 1_375_000, 1_400_000, false, 9000));
    }

    @Test
    public void cancelledStaysCancelledAndTheEndIsAsBefore() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        e.card(n, 1_375_000, 1_400_000, false, 0);
        e.cancel();
        assertFalse(e.cardUp());
        assertEquals(-1, e.card(n, 1_376_000, 1_400_000, false, 1000));
        assertEquals(-1, e.card(n, 1_390_000, 1_400_000, false, 30_000));
        assertFalse("ends as before", e.atEnd(n));
        assertTrue(e.ended());
    }

    @Test
    public void theEndGoesNextWhenThereIsOne() throws Exception {
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        assertTrue(e.atEnd(nav("{\"next\":{\"episode\":2}}")));
        assertFalse(new EpisodeNav.Ending().atEnd(nav("{\"prev\":{\"episode\":2}}")));
        assertFalse(new EpisodeNav.Ending().atEnd(null));
        // A short video with a next one: no card, but the end still goes on to it.
        EpisodeNav.Ending s = new EpisodeNav.Ending();
        assertEquals(-1, s.card(nav("{\"next\":{}}"), 59_000, 60_000, false, 0));
        assertTrue(s.atEnd(nav("{\"next\":{}}")));
    }

    @Test
    public void askedOnceThenWaitsAndGivesUpAfter40s() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        e.card(n, 1_375_000, 1_400_000, false, 0);
        e.asked(10_000);
        assertTrue(e.waiting());
        assertFalse(e.cardUp());
        assertEquals("no card while waiting", -1, e.card(n, 1_385_000, 1_400_000, false, 11_000));
        assertTrue("the end while waiting keeps waiting", e.atEnd(n));
        assertFalse(e.gaveUp(49_999));
        assertTrue(e.gaveUp(50_000));
        assertFalse("once", e.gaveUp(60_000));
        assertFalse(e.waiting());
        assertTrue(e.ended());
        assertEquals("no second card after giving up", -1, e.card(n, 1_390_000, 1_400_000, false, 61_000));
    }

    @Test
    public void navFailedStopsWaitingAtOnce() throws Exception {
        EpisodeNav n = nav("{\"next\":{\"episode\":2}}");
        EpisodeNav.Ending e = new EpisodeNav.Ending();
        assertFalse("nothing asked: nothing to fail", e.failed());
        e.asked(0);
        assertTrue(e.failed());
        assertFalse(e.waiting());
        assertFalse(e.gaveUp(100_000));
        assertFalse(e.ended());
        assertEquals("no card again", -1, e.card(n, 1_390_000, 1_400_000, false, 1000));
        assertFalse("and the end ends", e.atEnd(n));
    }
}
