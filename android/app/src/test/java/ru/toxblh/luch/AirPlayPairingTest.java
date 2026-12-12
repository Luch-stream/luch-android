// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A phone casting to an AirPlay 2 TV that asks for its code (an LG webOS TV showing 4 digits), end to end against
 * FakeTvs.AirPlay2 over sockets: the code asked with the TV's hint and never sent by itself, a wrong one asked again
 * with why, a TV that locks out not asked again, the pairing kept so the next show asks nothing, a TV that forgot the
 * phone paired again, a TV that lets anyone play paired for the session only; then the play queue over the sealed
 * connection, its state from the events connection, pause, seek and stop.
 */
public class AirPlayPairingTest {
    private static final InetAddress LOOPBACK = InetAddress.getLoopbackAddress();

    /** The person at the phone: answers each ask from a list, and writes down how it was asked. */
    static final class Person implements Link.Ui {
        final List<String> answers;
        final List<String> asked = Collections.synchronizedList(new ArrayList<>());

        Person(String... answers) {
            this.answers = new ArrayList<>(java.util.Arrays.asList(answers));
        }

        @Override
        public void allowOnTv() {
        }

        @Override
        public String code() {
            return null;
        }

        @Override
        public String airPlayCode(String tvName, boolean password, Integer hint, String why) {
            asked.add(tvName + "|" + (password ? "password" : "code") + "|" + hint + "|" + why);
            return answers.isEmpty() ? null : answers.remove(0);
        }
    }

    @Before
    public void freshPairings() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
    }

    @After
    public void noPairings() {
        AirPlayPlay.pairings = AirPlayPairings.memory();
    }

    private static JSONObject media(String url) throws Exception {
        return new JSONObject().put("t", "media").put("via", "sender").put("title", "Holiday")
                .put("src", new JSONArray().put(new JSONObject().put("url", url).put("mime", "video/mp4")));
    }

    private static JSONObject until(TvLink l, String t, String state, long ms) throws IOException {
        long end = System.currentTimeMillis() + ms;
        List<String> seen = new ArrayList<>();
        while (System.currentTimeMillis() < end) {
            JSONObject m;
            try {
                m = l.next(200);
            } catch (SocketTimeoutException quiet) {
                continue;
            }
            seen.add(m.toString());
            if (t.equals(m.optString("t")) && (state == null || state.equals(m.optString("state")))) return m;
        }
        throw new AssertionError("no " + t + " " + state + " within " + ms + " ms; seen " + seen);
    }

    @Test
    public void anLgAsksForItsFourDigitsOnceThenPlaysOnTheQueue() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            String url = srv.share(OtherLinkTest.bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            Person person = new Person(" 12 34 ");   // typed with spaces: the digits go
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, person);
            // the field hints 4 digits for an LG, the first time with no reason
            assertEquals(Collections.singletonList("Living room TV|code|4|null"), person.asked);
            assertEquals(1, tv.known.size());
            assertNotNull(AirPlayPlay.pairings.get(tv.tv().id));
            // a pairing, then pair-verify on a new connection: sealed from there
            assertTrue(tv.log.toString(), tv.log.containsAll(java.util.Arrays.asList(
                    "POST /pair-pin-start", "POST /pair-setup", "POST /pair-verify")));
            l.request(media(url), "media_ready", person);
            assertTrue(tv.saw("SETUP session", 2000));
            assertTrue(tv.saw("RECORD", 2000));
            assertTrue(tv.saw("SETUP stream", 2000));
            assertTrue(tv.saw("command insertPlayQueueItem", 2000));
            assertTrue(tv.saw("command setRate", 2000));
            assertEquals(url, tv.contentLocation);
            assertEquals("file", tv.mediaType);
            assertEquals("a 16-byte stream id goes back as its decimal", "12345678901234567890", tv.streamIdHeader);
            assertTrue(tv.fetchedOk(3000));
            // first the state assumed after Play, then the TV's own, with its duration
            JSONObject playing = until(l, "media_state", "playing", 4000);
            while (!playing.has("dur")) playing = until(l, "media_state", "playing", 4000);
            assertEquals(10.0, playing.getDouble("dur"), 0.01);
            l.send(new JSONObject().put("t", "media_cmd").put("do", "pause"));
            assertEquals(0.0, waitRate(tv, 0.0), 0);
            until(l, "media_state", "paused", 4000);
            l.send(new JSONObject().put("t", "media_cmd").put("do", "seek").put("pos", 5));
            assertTrue(tv.saw("command seek", 2000));
            assertEquals("seek names the item given", tv.insertedUuid, tv.seekUuid);
            assertTrue(tv.saw("command playbackInfo", 3000));
            assertTrue(tv.saw("POST /feedback", 4000));
            tv.notifyEnd();
            assertEquals("ended", until(l, "stop", null, 4000).getString("reason"));
            l.close();

            // The next show: pair-verify with the kept pairing, no code asked.
            int pins = tv.shown.size();
            Person nobody = new Person();
            OtherLink again = OtherLink.open(tv.tv());
            again.hello(new JSONObject(), "x", null, nobody);
            assertTrue(nobody.asked.isEmpty());
            assertEquals(pins, tv.shown.size());
            again.close();
        }
    }

    private static double waitRate(FakeTvs.AirPlay2 tv, double want) throws InterruptedException {
        for (int i = 0; i < 100 && tv.rate != want; i++) Thread.sleep(20);
        return tv.rate;
    }

    @Test
    public void aWrongCodeIsAskedAgainWithWhyAndANewCode() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            Person person = new Person("9999", "1234");
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, person);
            assertEquals(java.util.Arrays.asList("Living room TV|code|4|null", "Living room TV|code|4|wrong (M4)"), person.asked);
            // each try asked the TV to show its code again
            assertEquals(2, tv.shown.size());
            assertEquals(1, tv.known.size());
            l.close();
        }
    }

    /**
     * A TV that locks out after a wrong code (here saying no delay: 60 s) says so at M2 of the next code typed: that code
     * stays on its screen and is asked for again with the wait; nobody typing it then, the show ends, and the next one
     * sends the TV nothing until the wait is over.
     */
    @Test
    public void aTvThatLocksOutSaysSoWhenTheNextCodeIsTyped() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            tv.triesBeforeLockout = 1;
            Person person = new Person("9999", "1234");
            OtherLink l = OtherLink.open(tv.tv());
            try {
                l.hello(new JSONObject(), "x", null, person);
                fail("locked out");
            } catch (Link.Refused r) {
                assertEquals("cancelled", r.reason);
            }
            assertEquals(java.util.Arrays.asList("Living room TV|code|4|null", "Living room TV|code|4|wrong (M4)",
                    "Living room TV|code|4|wait"), person.asked);
            assertEquals("one wrong code", 1, tv.wrong);
            assertNull(AirPlayPlay.pairings.get(tv.tv().id));
            l.close();
            int sent = tv.log.size();
            Person next = new Person("1234");
            OtherLink m = OtherLink.open(tv.tv());
            try {
                m.hello(new JSONObject(), "x", null, next);
                fail("locked out");
            } catch (Link.Failure f) {
                assertEquals("airplay_locked", f.code);
            }
            assertTrue(next.asked.isEmpty());
            assertEquals("nothing sent in its wait", sent, tv.log.size());
            m.close();
        } finally {
            AirPlayGate.reset();
        }
    }

    @Test
    public void noCodeTypedCancelsTheShowAndASecondKindIsTriedThreeTimesAtMost() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherLink l = OtherLink.open(tv.tv());
            try {
                l.hello(new JSONObject(), "x", null, new Person());
                fail("cancelled");
            } catch (Link.Refused r) {
                assertEquals("cancelled", r.reason);
            }
            l.close();
            Person wrongAlways = new Person("1111", "2222", "3333", "4444");
            OtherLink w = OtherLink.open(tv.tv());
            try {
                w.hello(new JSONObject(), "x", null, wrongAlways);
                fail("wrong three times");
            } catch (Link.Failure f) {
                assertEquals("airplay_wrong_code", f.code);
            }
            assertEquals(AirPlayPlay.CODE_TRIES, wrongAlways.asked.size());
            w.close();
            // a code that cannot be one (letters) is not sent to the TV
            Person letters = new Person("12a4");
            OtherLink x = OtherLink.open(tv.tv());
            int tries = tv.wrong;
            try {
                x.hello(new JSONObject(), "x", null, letters);
                fail("not a code");
            } catch (Link.Refused r) {
                assertEquals("cancelled", r.reason);
            }
            assertEquals(tries, tv.wrong);
            x.close();
        }
    }

    @Test
    public void aTvThatForgotThePhoneIsPairedAgainWithItsCode() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, new Person("1234"));
            l.close();
            tv.known.clear();   // reset on the TV
            Person person = new Person("1234");
            OtherLink again = OtherLink.open(tv.tv());
            again.hello(new JSONObject(), "x", null, person);
            assertEquals(Collections.singletonList("Living room TV|code|4|forgotten"), person.asked);
            assertEquals(1, tv.known.size());
            again.close();
        }
    }

    @Test
    public void aBusyTvAtVerifyKeepsThePairing() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, new Person("1234"));
            l.close();
            tv.busyAtVerify = true;
            Person nobody = new Person();
            OtherLink busy = OtherLink.open(tv.tv());
            try {
                busy.hello(new JSONObject(), "x", null, nobody);
                fail("busy");
            } catch (Link.Failure f) {
                assertEquals("busy", f.code);
            }
            busy.close();
            assertTrue("no code asked of a busy TV", nobody.asked.isEmpty());
            assertNotNull("the pairing is kept", AirPlayPlay.pairings.get(tv.tv().id));
        }
    }

    @Test
    public void aForgottenPairingAsksForTheCodeAgain() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2()) {
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, new Person("1234"));
            l.close();
            assertEquals(1, AirPlayPlay.pairings.paired().size());
            assertEquals("Living room TV", AirPlayPlay.pairings.paired().get(0).name);
            AirPlayPlay.pairings.forget(tv.tv().id);
            assertTrue(AirPlayPlay.pairings.paired().isEmpty());
            Person person = new Person("1234");
            OtherLink again = OtherLink.open(tv.tv());
            again.hello(new JSONObject(), "x", null, person);
            assertEquals(1, person.asked.size());
            again.close();
        }
    }

    @Test
    public void aTvThatLetsAnyonePlayPairsForTheSessionOnly() throws Exception {
        try (FakeTvs.AirPlay2 tv = new FakeTvs.AirPlay2(); ShareServer srv = new ShareServer(LOOPBACK, LOOPBACK)) {
            tv.flags = 0;
            String url = srv.share(OtherLinkTest.bytes("film"), "video/mp4", "Holiday.mp4", "127.0.0.1");
            Person nobody = new Person();
            OtherLink l = OtherLink.open(tv.tv());
            l.hello(new JSONObject(), "x", null, nobody);
            assertTrue(nobody.asked.isEmpty());
            assertFalse(tv.log.contains("POST /pair-pin-start"));
            assertNull("nothing kept", AirPlayPlay.pairings.get(tv.tv().id));
            l.request(media(url), "media_ready", nobody);
            assertTrue(tv.saw("command insertPlayQueueItem", 2000));
            until(l, "media_state", "playing", 4000);
            l.send(new JSONObject().put("t", "stop"));
            assertTrue(tv.saw("command stop", 2000));
            assertTrue(tv.saw("TEARDOWN", 2000));
            l.close();
        }
    }

    @Test
    public void theIdentityIsThePhonesOneForEveryTv() {
        AirPlayPairings p = AirPlayPairings.memory();
        Hap.Identity a = p.identity(), b = p.identity();
        assertEquals(a.id, b.id);
        assertArrayEquals(a.seed, b.seed);
        String dev = p.deviceId();
        assertEquals(dev, p.deviceId());
        assertTrue(dev, dev.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}"));
        assertEquals("locally administered", 2, Integer.parseInt(dev.substring(0, 2), 16) & 3);
    }

    @Test
    public void timingIsAnsweredAsNtp() {
        byte[] req = new byte[32];
        req[0] = (byte) 0x80;
        req[1] = (byte) 0xd2;
        req[3] = 7;
        for (int i = 24; i < 32; i++) req[i] = 9;
        byte[] r = AirPlayPlay.timingReply(req, 0x10, 0x20);
        assertEquals("80d30007", HapTest.hex(java.util.Arrays.copyOf(r, 4)));
        assertEquals("0909090909090909", HapTest.hex(java.util.Arrays.copyOfRange(r, 8, 16)));
        assertEquals("0000000000000010", HapTest.hex(java.util.Arrays.copyOfRange(r, 16, 24)));
        assertEquals("0000000000000020", HapTest.hex(java.util.Arrays.copyOfRange(r, 24, 32)));
        assertNull(AirPlayPlay.timingReply(java.util.Arrays.copyOf(req, 31), 0, 0));
        assertEquals(1.5, AirPlayPlay.seconds(AirPlayPlay.cmtime(1.5)), 1e-9);
        assertNull(AirPlayPlay.seconds(null));
    }
}
