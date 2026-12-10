// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Collections;

/**
 * What every paired device sees of the TV's show and may do to it (PROTOCOL.md 4o): the show object as the schema has
 * it, only none or busy to an unpaired sender, what can lists per kind, when a change is news, who may do what.
 */
public class ShowStateTest {
    private static ShowState.Facts media(String state, boolean live) {
        ShowState.Facts f = new ShowState.Facts();
        f.kind = "media";
        f.fromId = "5f0c3a52-8d7e-4c1b-9a51-2b7d0e9f4c10";
        f.fromName = "Linux Laptop";
        f.title = "Big Buck Bunny";
        f.state = state;
        f.pos = 12.5;
        f.dur = 596.5;
        f.rate = 1;
        f.live = live;
        f.can = ShowState.mediaCan(live, false, true);
        return f;
    }

    private static void valid(JSONObject show) throws Exception {
        String msg = new JSONObject().put("t", "show_state").put("show", show).toString();
        assertEquals(msg, Collections.emptyList(), ProtocolSchema.errors("show_state", msg));
    }

    @Test
    public void aPairedSenderSeesAllOfIt() throws Exception {
        JSONObject s = ShowState.show(media("playing", false), true);
        valid(s);
        assertEquals("media", s.getString("kind"));
        assertEquals("Linux Laptop", s.getJSONObject("from").getString("name"));
        assertEquals("Big Buck Bunny", s.getString("title"));
        assertEquals(596.5, s.getDouble("dur"), 0);
        assertEquals("[\"play\",\"pause\",\"toggle\",\"seek\",\"skip\",\"next\",\"stop\"]", s.getJSONArray("can").toString());
    }

    @Test
    public void anUnpairedSenderSeesOnlyBusyOrNone() throws Exception {
        JSONObject busy = ShowState.show(media("playing", false), false);
        assertEquals("{\"kind\":\"busy\"}", busy.toString());
        assertEquals("{\"kind\":\"none\"}", ShowState.show(new ShowState.Facts(), false).toString());
        assertEquals("{\"kind\":\"none\"}", ShowState.show(new ShowState.Facts(), true).toString());
        valid(busy);
    }

    @Test
    public void aLiveStreamHasNoLengthNorSeek() throws Exception {
        JSONObject s = ShowState.show(media("loading", true), true);
        valid(s);
        assertTrue(s.isNull("dur"));
        assertFalse(s.getJSONArray("can").toString().contains("seek"));
        assertFalse(s.getJSONArray("can").toString().contains("skip"));
    }

    @Test
    public void aMirrorCanWhatItsSendersNowPlayingCan() throws Exception {
        assertArrayEquals(new String[]{"stop"}, ShowState.sessionCan(null));
        JSONObject np = new JSONObject("{\"t\":\"now_playing\",\"title\":\"Song\",\"artist\":\"Artist\",\"state\":\"paused\","
                + "\"can\":[\"play_pause\",\"next\",\"previous\",\"seek\",\"shuffle\"]}");
        assertArrayEquals(new String[]{"play", "pause", "toggle", "next", "prev", "skip", "stop"}, ShowState.sessionCan(np));
        assertEquals("Song — Artist", ShowState.nowPlayingTitle(np));
        assertEquals("paused", ShowState.nowPlayingState(np));
        assertNull(ShowState.nowPlayingState(new JSONObject("{\"state\":\"stopped\"}")));
        ShowState.Facts f = new ShowState.Facts();
        f.kind = "mirror";
        f.fromId = "x";
        f.title = ShowState.nowPlayingTitle(np);
        f.can = ShowState.sessionCan(np);
        valid(ShowState.show(f, true));
    }

    @Test
    public void photosAndPagesTurnWithinThemselves() throws Exception {
        assertArrayEquals(new String[]{"next", "stop"}, ShowState.pagesCan(0, 12));
        assertArrayEquals(new String[]{"next", "prev", "stop"}, ShowState.pagesCan(5, 12));
        assertArrayEquals(new String[]{"prev", "stop"}, ShowState.pagesCan(11, 12));
        assertArrayEquals(new String[]{"stop"}, ShowState.pagesCan(0, 1));
        // A document still loading: how many pages is not known yet, so there is no next.
        assertArrayEquals(new String[]{"stop"}, ShowState.pagesCan(0, 0));
        ShowState.Facts f = new ShowState.Facts();
        f.kind = "doc";
        f.fromId = "x";
        f.title = "slides.pdf";
        f.at = 0;
        f.of = 0;
        f.can = ShowState.pagesCan(0, 0);
        JSONObject s = ShowState.show(f, true);
        valid(s);
        assertFalse("of 0 is left out", s.has("of"));
    }

    @Test
    public void anAppOpenedIsTheShowAndCanOnlyStop() throws Exception {
        ShowState.Facts f = new ShowState.Facts();
        f.kind = "app";
        f.fromId = "5d2e8a41-7c3b-4f60-9a1e-3b8c2f7d9e05";
        f.fromName = "Pixel 8";
        f.title = "YouTube";
        f.can = ShowState.appCan(true);
        JSONObject s = ShowState.show(f, true);
        valid(s);
        assertEquals("app", s.getString("kind"));
        assertEquals("Pixel 8", s.getJSONObject("from").getString("name"));
        assertEquals("YouTube", s.getString("title"));
        assertEquals("[\"stop\"]", s.getJSONArray("can").toString());
        assertFalse(s.has("at") || s.has("of") || s.has("state"));
        assertEquals("{\"kind\":\"busy\"}", ShowState.show(f, false).toString());
        // Stopping it is what anyone paired may do; nothing else.
        assertNull(ShowState.refusal(s, "stop", false, true));
        assertEquals("cannot", ShowState.refusal(s, "toggle", false, true));
        assertEquals("not_allowed", ShowState.refusal(s, "stop", false, false));
        // Where Android would not let Luch go to the home screen from the background, nobody may stop it.
        assertEquals(0, ShowState.appCan(false).length);
        // An app has no pages: a show that said it had would not validate.
        assertFalse(ProtocolSchema.errors("show_state",
                new JSONObject().put("t", "show_state").put("show", new JSONObject(s.toString()).put("at", 0)).toString())
                .isEmpty());
    }

    @Test
    public void aNumberThatIsNotFiniteIsLeftOut() throws Exception {
        // org.json reads 1e999 as Infinity, and would refuse to write it back.
        ShowState.Facts f = media("playing", false);
        f.pos = Double.POSITIVE_INFINITY;
        f.dur = Double.POSITIVE_INFINITY;
        f.rate = Double.POSITIVE_INFINITY;
        JSONObject s = ShowState.show(f, true);
        valid(s);
        assertFalse(s.has("pos"));
        assertTrue(s.isNull("dur"));
        assertFalse(s.has("rate"));
    }

    @Test
    public void onlyNewsIsTold() throws Exception {
        JSONObject a = ShowState.show(media("playing", false), true);
        assertTrue(ShowState.news(null, a, 0));
        // Playing on: pos moved by the time that passed is not news.
        JSONObject b = new JSONObject(a.toString()).put("pos", 17.5);
        assertFalse(ShowState.news(a, b, 5));
        // A seek is.
        assertTrue(ShowState.news(a, new JSONObject(a.toString()).put("pos", 100.0), 5));
        // Paused: pos stays, so a move of more than 2 s is a seek.
        JSONObject p = new JSONObject(a.toString()).put("state", "paused");
        assertTrue(ShowState.news(a, p, 0));
        assertFalse(ShowState.news(p, new JSONObject(p.toString()), 30));
        assertTrue(ShowState.news(p, new JSONObject(p.toString()).put("pos", 15.0), 30));
        // Anything else that changes is.
        assertTrue(ShowState.news(a, new JSONObject(a.toString()).put("title", "Other"), 0));
        // Numbers equal as numbers, whatever org.json kept them as.
        assertFalse(ShowState.news(new JSONObject("{\"kind\":\"doc\",\"at\":1}"), new JSONObject("{\"kind\":\"doc\",\"at\":1.0}"), 0));
    }

    @Test
    public void whoMayDoWhat() throws Exception {
        JSONObject s = ShowState.show(media("playing", false), true);
        assertNull(ShowState.refusal(s, "pause", false, true));
        assertNull(ShowState.refusal(s, "next", false, true));
        assertEquals("cannot", ShowState.refusal(s, "prev", false, true));
        assertEquals("cannot", ShowState.refusal(s, "rate", false, true));
        assertEquals("not_allowed", ShowState.refusal(s, "pause", false, false));
        assertEquals("nothing_shown", ShowState.refusal(new JSONObject("{\"kind\":\"none\"}"), "pause", false, true));
        // The show's own sender may always stop it, even on the plain port.
        assertNull(ShowState.refusal(new JSONObject("{\"kind\":\"mirror\",\"can\":[]}"), "stop", true, false));
        assertEquals("only a paired device controls another's show", ShowState.refusalDetail("not_allowed", "pause"));
    }

    @Test
    public void aMirrorsSenderGetsTheRemotesKeys() {
        assertEquals("play_pause", ShowState.mediaKey("toggle", 0));
        assertEquals("previous", ShowState.mediaKey("prev", 0));
        assertEquals("next", ShowState.mediaKey("next", 0));
        assertEquals("seek_back", ShowState.mediaKey("skip", -10));
        assertEquals("seek_forward", ShowState.mediaKey("skip", 10));
        assertNull(ShowState.mediaKey("stop", 0));
    }

    @Test
    public void anotherDevicesStopSaysWho() throws Exception {
        JSONObject s = ShowState.stoppedElsewhere("Phone");
        assertEquals("stop", s.getString("t"));
        assertEquals("receiver", s.getString("by"));
        assertEquals("stopped_elsewhere", s.getString("reason"));
        assertEquals("Phone", s.getString("who"));
    }

    @Test
    public void aControlOnlyHelloIsQuiet() throws Exception {
        assertTrue(ControlServer.onlyReport(new JSONObject("{\"t\":\"hello\",\"want\":[\"control\"]}")));
        assertFalse(ControlServer.onlyReport(new JSONObject("{\"t\":\"hello\",\"want\":[\"control\",\"media\"]}")));
    }

    @Test
    public void everyMediaCmdExampleValidates() throws Exception {
        for (String d : ShowState.SHARED) {
            String cmd = new JSONObject().put("t", "media_cmd").put("do", d).toString();
            assertEquals(cmd, Collections.emptyList(), ProtocolSchema.errors("media_cmd", cmd));
        }
    }
}
