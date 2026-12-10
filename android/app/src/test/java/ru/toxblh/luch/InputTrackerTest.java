// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The phone as a sender obeying input (PROTOCOL.md 4i): the datagrams read back (InputWire.parse) and tracked
 * (InputTracker) as luchd and the Mac do; luch-parity's spec/input.json (copied into the test resources) row by row.
 */
public class InputTrackerTest {
    private static final long TOKEN = 0xaa;

    private static byte[] hex(String s) {
        return InputSealedTest.hex(s);
    }

    private static List<String> words(List<InputTracker.Event> events) {
        List<String> out = new ArrayList<>();
        for (InputTracker.Event e : events) out.add(e.toString());
        return out;
    }

    /** The datagrams through the tracker as the receiving thread takes them, 20 ms apart. */
    private static List<String> run(InputTracker t, MediaCrypt seal, byte[]... datagrams) {
        List<InputTracker.Event> out = new ArrayList<>();
        for (int i = 0; i < datagrams.length; i++) out.addAll(t.take(datagrams[i], datagrams[i].length, seal, 1000 + 20L * i));
        return words(out);
    }

    @Test
    public void theParityTable() throws Exception {
        JSONArray cases = new JSONObject(resource("/parity/input.json")).getJSONArray("cases");
        assertTrue(cases.length() >= 5);
        for (int i = 0; i < cases.length(); i++) {
            JSONObject c = cases.getJSONObject(i);
            long token = InputWire.parseToken(c.getString("token"));
            MediaCrypt seal = c.has("sealed_key") ? new MediaCrypt(hex(c.getString("sealed_key"))) : null;
            JSONArray d = c.getJSONArray("datagrams");
            byte[][] dgs = new byte[d.length()][];
            for (int k = 0; k < dgs.length; k++) dgs[k] = hex(d.getString(k));
            List<String> want = new ArrayList<>();
            for (int k = 0; k < c.getJSONArray("want").length(); k++) want.add(c.getJSONArray("want").getString(k));
            assertEquals(c.getString("id"), want, run(new InputTracker(token), seal, dgs));
        }
    }

    /** What the receiver writes (InputWire.encode) reads back, sealed and in the clear. */
    @Test
    public void theReceiversDatagramsReadBack() throws Exception {
        for (MediaCrypt crypt : new MediaCrypt[] {null, new MediaCrypt(InputSealedTest.KEY)}) {
            InputWire w = new InputWire(TOKEN, crypt);
            InputTracker t = new InputTracker(TOKEN);
            List<String> got = new ArrayList<>();
            w.moveTo(0.5f, 0.25f, 1);
            got.addAll(words(take(t, w, crypt, 0)));
            w.setButtons(InputWire.LEFT, 2);
            w.key(30, true, 10, 2);
            got.addAll(words(take(t, w, crypt, 10)));
            w.key(30, false, 20, 3);
            w.setButtons(0, 3);
            got.addAll(words(take(t, w, crypt, 20)));
            assertEquals(Arrays.asList("pointer 0.5000 0.2500", "button 272 down", "key 30 down", "button 272 up",
                    "key 30 up"), got);
        }
    }

    private static List<InputTracker.Event> take(InputTracker t, InputWire w, MediaCrypt crypt, long now) {
        byte[] d = w.encode(now);
        return t.take(d, d.length, crypt, now);
    }

    @Test
    public void aSealedDatagramOpensAndAWrongKeyDoesNot() throws Exception {
        InputWire.Packet p = InputWire.parse(InputSealedTest.DATAGRAM, InputSealedTest.DATAGRAM.length,
                new MediaCrypt(InputSealedTest.KEY));
        assertEquals(0x0123456789abcdefL, p.token);
        assertEquals(0x12345, p.timeUs);
        assertEquals(1, ((InputWire.Touch) p.records.get(0)).contacts.size());
        byte[] other = InputSealedTest.KEY.clone();
        other[0] ^= 1;
        try {
            InputWire.parse(InputSealedTest.DATAGRAM, InputSealedTest.DATAGRAM.length, new MediaCrypt(other));
            fail("opened under another key");
        } catch (InputWire.Bad expected) {
            assertEquals("does not open", expected.getMessage());
        }
        try {
            InputWire.parse(InputSealedTest.DATAGRAM, InputSealedTest.DATAGRAM.length, null);
            fail("a sealed datagram read without a key");
        } catch (InputWire.Bad expected) {
            // no key, nothing to open it with
        }
    }

    @Test
    public void unknownRecordsAreSkippedACutOneDropsTheDatagram() throws Exception {
        byte[] header = hex("03000000" + "00000001" + "00000000" + "00000000000000aa");
        byte[] ok = concat(header, hex("09020000" + "0304" + "0000" + "00" + "00"));   // type 9 skipped, keys: nothing
        InputWire.Packet p = InputWire.parse(ok, ok.length, null);
        assertEquals(1, p.records.size());
        byte[] cut = concat(header, hex("0216000180004000"));
        try {
            InputWire.parse(cut, cut.length, null);
            fail("a record cut short was taken");
        } catch (InputWire.Bad expected) {
            // the whole datagram is dropped
        }
        assertEquals(Collections.emptyList(), new InputTracker(0xaa).take(cut, cut.length, null, 0));
        byte[] video = Arrays.copyOf(ok, ok.length);
        video[0] = 1;   // another kind on the same flow
        assertEquals(Collections.emptyList(), new InputTracker(0xaa).take(video, video.length, null, 0));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    public void touchesGoDownMoveAndUp() {
        InputWire w = new InputWire(TOKEN);
        InputTracker t = new InputTracker(TOKEN);
        w.setContacts(Collections.singletonList(new InputWire.Contact(3, InputWire.TOOL_FINGER, 0, 65535, 0)), 1);
        assertEquals("TOUCH_DOWN 3", brief(take(t, w, null, 0)));
        assertEquals("", brief(take(t, w, null, 50)));   // the same state again: nothing
        w.setContacts(Collections.singletonList(new InputWire.Contact(3, InputWire.TOOL_FINGER, 65535, 65535, 0)), 2);
        List<InputTracker.Event> moved = take(t, w, null, 60);
        assertEquals("TOUCH_MOVE 3", brief(moved));
        assertEquals(1.0, moved.get(0).x, 1e-9);
        w.setContacts(Collections.<InputWire.Contact>emptyList(), 3);
        assertEquals("TOUCH_UP 3", brief(take(t, w, null, 70)));
        assertFalse(t.busy());
    }

    @Test
    public void theStylusIsOneTouchingOrHovering() {
        InputWire w = new InputWire(TOKEN);
        InputTracker t = new InputTracker(TOKEN);
        w.setContacts(Collections.singletonList(new InputWire.Contact(0, InputWire.TOOL_STYLUS | InputWire.TOOL_HOVER,
                100, 100, 0)), 1);
        List<InputTracker.Event> e = take(t, w, null, 0);
        assertEquals("PEN 0", brief(e));
        assertFalse(e.get(0).flag);
        assertFalse(t.busy());
        w.setContacts(Collections.singletonList(new InputWire.Contact(0, InputWire.TOOL_STYLUS, 100, 100, 9)), 2);
        assertTrue(take(t, w, null, 10).get(0).flag);
        assertTrue(t.busy());
        w.setContacts(Collections.<InputWire.Contact>emptyList(), 3);
        assertEquals("PEN_OUT 0", brief(take(t, w, null, 20)));
    }

    @Test
    public void relativeMotionAndTheWheelAreDifferencesOfTheTotals() {
        InputWire w = new InputWire(TOKEN);
        InputTracker t = new InputTracker(TOKEN);
        w.moveBy(1, 1, 1);
        assertEquals("", brief(take(t, w, null, 0)));   // the first record sets where the totals start
        w.moveBy(10, -2.5, 2);
        List<InputTracker.Event> e = take(t, w, null, 10);
        assertEquals("POINTER_REL 0", brief(e));
        assertEquals(10.0, e.get(0).x, 1e-9);
        assertEquals(-2.5, e.get(0).y, 1e-9);
        w.wheel(60, 0, false, 3);
        assertEquals("", brief(take(t, w, null, 20)));   // half a notch waits for the rest
        w.wheel(60, 0, false, 4);
        e = take(t, w, null, 30);
        assertEquals("NOTCHES 1", brief(e));
        w.wheel(240, 0, true, 5);
        e = take(t, w, null, 40);
        assertEquals("SCROLL 0", brief(e));
        assertEquals(30.0, e.get(0).y, 1e-9);
        e = take(t, w, null, 50);
        assertEquals("SCROLL 0", brief(e));
        assertTrue(e.get(0).flag);   // the run ends
    }

    @Test
    public void keyNumbersWrapAround() {
        InputTracker t = new InputTracker(TOKEN);
        byte[] header = hex("03000000" + "00000001" + "00000000" + "00000000000000aa");
        // events 65535 (30 down) and 0 (30 up), then 1 (31 down) in the next datagram
        byte[] a = concat(header, hex("030a" + "ffff" + "02" + "001e01" + "001e00" + "00"));
        byte[] b = concat(hex("03000000" + "00000002" + "00000000" + "00000000000000aa"),
                hex("030f" + "ffff" + "03" + "001e01" + "001e00" + "001f01" + "01001f"));
        List<InputTracker.Event> got = new ArrayList<>(t.take(a, a.length, null, 0));
        got.addAll(t.take(b, b.length, null, 20));
        assertEquals(Arrays.asList("key 30 down", "key 30 up", "key 31 down"), words(got));
    }

    @Test
    public void theHeldListLetsGoOfAKeyWhoseUpWasLost() {
        InputTracker t = new InputTracker(TOKEN);
        byte[] a = concat(hex("03000000" + "00000001" + "00000000" + "00000000000000aa"),
                hex("0309" + "0000" + "01" + "001e01" + "01001e"));
        byte[] b = concat(hex("03000000" + "00000009" + "00000000" + "00000000000000aa"),
                hex("0304" + "0005" + "00" + "00"));   // the up and its repeats lost: nothing held now
        List<InputTracker.Event> got = new ArrayList<>(t.take(a, a.length, null, 0));
        got.addAll(t.take(b, b.length, null, 900));
        assertEquals(Arrays.asList("key 30 down", "key 30 up"), words(got));
    }

    @Test
    public void sequenceNumbersWrapAround() {
        InputTracker t = new InputTracker(TOKEN);
        byte[] a = hex("03000000" + "ffffffff" + "00000000" + "00000000000000aa" + "0216000180004000" + "0000000000000000"
                + "0000000000000000");
        byte[] b = hex("03000000" + "00000000" + "00000000" + "00000000000000aa" + "0216000100004000" + "0000000000000000"
                + "0000000000000000");
        assertEquals(1, t.take(a, a.length, null, 0).size());
        assertEquals(Collections.singletonList("pointer 0.0000 0.2500"), words(t.take(b, b.length, null, 20)));
        assertEquals(Collections.emptyList(), t.take(a, a.length, null, 40));   // the older one again: dropped
    }

    @Test
    public void silenceWithSomethingHeldLetsEverythingGo() {
        InputWire w = new InputWire(TOKEN);
        InputTracker t = new InputTracker(TOKEN);
        w.setContacts(Collections.singletonList(new InputWire.Contact(1, InputWire.TOOL_FINGER, 5, 5, 0)), 1);
        w.setButtons(InputWire.LEFT, 1);
        w.key(42, true, 0, 1);
        take(t, w, null, 0);
        assertEquals(Collections.emptyList(), t.watchdog(499));
        assertEquals("TOUCH_UP 1, BUTTON 272, KEY 42", brief(t.watchdog(500)));
        assertFalse(t.busy());
        assertEquals(Collections.emptyList(), t.watchdog(2000));   // nothing held: nothing more
    }

    @Test
    public void nothingHeldNoWatchdog() {
        InputWire w = new InputWire(TOKEN);
        InputTracker t = new InputTracker(TOKEN);
        w.moveTo(0.1f, 0.1f, 1);
        take(t, w, null, 0);
        assertEquals(Collections.emptyList(), t.watchdog(10_000));
        assertEquals(Collections.emptyList(), t.releaseAll());
    }

    /** Types and codes, for the cases where the words of the parity table say too little. */
    private static String brief(List<InputTracker.Event> events) {
        StringBuilder b = new StringBuilder();
        for (InputTracker.Event e : events) {
            if (b.length() > 0) b.append(", ");
            b.append(e.type).append(' ').append(e.code);
        }
        return b.toString();
    }

    private static String resource(String name) throws Exception {
        try (InputStream in = InputTrackerTest.class.getResourceAsStream(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
