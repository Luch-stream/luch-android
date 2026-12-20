// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The screen to a Miracast sink on the network through MiceScreen, against the fake MICE sink: no PIN where the sink
 * asks none; a plain invitation refused, then the PIN asked for through Link.Ui and proved; a wrong one asked again
 * (the sink shows a new one); none typed said in words; the PIN asked for at once the next time.
 */
public class MiceScreenTest {
    /** The person: the PINs typed in turn (null: Cancel), and what each ask said. */
    static final class Person implements Link.Ui {
        final List<String> typed;
        final List<String> asked = new ArrayList<>();

        Person(String... typed) {
            this.typed = new ArrayList<>(Arrays.asList(typed));
        }

        @Override public void allowOnTv() { }
        @Override public String code() { return null; }

        @Override
        public String micePin(String tvName, boolean wrong) {
            asked.add(tvName + (wrong ? " wrong" : ""));
            return typed.isEmpty() ? null : typed.remove(0);
        }
    }

    private static FakeWfdSink.Profile pinSink() {
        FakeWfdSink.Profile p = new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU);
        p.pin = "12345678";
        return p;
    }

    private static MiceScreen screen(FakeWfdSink sink, String id, Link.Ui ui) {
        return new MiceScreen(sink.miceAddress(), id, "Living room TV", "Pixel 9", ui, MiracastMiceTest.quick());
    }

    @Test
    public void aSinkWithoutAPinIsNeverAskedOne() throws Exception {
        Person person = new Person("12345678");
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU))) {
            MiceScreen s = screen(sink, "mice:plain", person);
            FakeCapture cap = new FakeCapture(s);
            cap.open(true);
            sink.until("Playing");
            cap.play(5, 60);
            assertEquals("constrained_baseline", s.avcProfile());
            s.close();
            sink.until("TeardownTrigger");
        }
        assertEquals(Collections.emptyList(), person.asked);
        assertFalse(MiceScreen.asksPin("mice:plain"));
    }

    @Test
    public void aRefusedInvitationAsksForThePinAndTheShowGoesOn() throws Exception {
        String id = "mice:pin-once";
        MiceScreen.forget(id);
        Person person = new Person("1234 5678");
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            MiceScreen s = screen(sink, id, person);
            FakeCapture cap = new FakeCapture(s);
            cap.open(true);
            assertEquals("RefusedPlain", sink.next());
            assertEquals("SecureHandshake", sink.next());
            assertEquals("PinChecked true", sink.next());
            assertTrue(sink.until("SourceReady").startsWith("SourceReady Pixel 9"));
            sink.until("Playing");
            cap.play(5, 60);
            s.close();
            sink.until("TeardownTrigger");
            sink.until("StopProjection");
        }
        assertEquals(Collections.singletonList("Living room TV"), person.asked);
        assertTrue(MiceScreen.asksPin(id));
        // the next show goes the secure way at once: no plain invitation the sink would refuse
        Person again = new Person("12345678");
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            MiceScreen s = screen(sink, id, again);
            new FakeCapture(s).open(false);
            assertEquals("SecureHandshake", sink.next());
            assertEquals("PinChecked true", sink.next());
            s.close();
        }
        MiceScreen.forget(id);
    }

    @Test
    public void aSinkWhosePinWasSwitchedOffIsInvitedPlainlyAgain() throws Exception {
        String id = "mice:pin-off";
        MiceScreen.forget(id);
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            MiceScreen s = screen(sink, id, new Person("12345678"));
            new FakeCapture(s).open(false);
            sink.until("PinChecked true");
            s.close();
        }
        assertTrue(MiceScreen.asksPin(id));
        // the same TV, its PIN off now: the secure way it is asked first turns down, the plain one goes on, no PIN
        Person again = new Person("12345678");
        try (FakeWfdSink sink = FakeWfdSink.mice(new FakeWfdSink.Profile("FakeSink", WfdProtoTest.ROKU))) {
            MiceScreen s = screen(sink, id, again);
            FakeCapture cap = new FakeCapture(s);
            cap.open(true);
            assertEquals("RefusedSecure", sink.next());
            assertTrue(sink.until("SourceReady").startsWith("SourceReady Pixel 9"));
            sink.until("Playing");
            cap.play(5, 60);
            s.close();
            sink.until("TeardownTrigger");
        }
        assertEquals(Collections.emptyList(), again.asked);
        assertFalse(MiceScreen.asksPin(id));
    }

    @Test
    public void aPinSinkThatCannotBeReachedKeepsItsPin() throws Exception {
        String id = "mice:pin-away";
        MiceScreen.forget(id);
        java.net.InetSocketAddress gone;
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            gone = sink.miceAddress();
            MiceScreen s = screen(sink, id, new Person("12345678"));
            new FakeCapture(s).open(false);
            sink.until("PinChecked true");
            s.close();
        }
        // switched off: no connection at all is no sign its PIN went, and no plain invitation goes after it
        MiceScreen s = new MiceScreen(gone, id, "Living room TV", "Pixel 9", new Person(), MiracastMiceTest.quick());
        try {
            new FakeCapture(s).open(false);
            fail("reached a closed port");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(MiracastMice.UNREACHABLE));
        }
        assertTrue(MiceScreen.asksPin(id));
        MiceScreen.forget(id);
    }

    @Test
    public void aWrongPinIsAskedForAgainAsWrong() throws Exception {
        String id = "mice:pin-wrong";
        MiceScreen.forget(id);
        Person person = new Person("87654321", "12345678");
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            MiceScreen s = screen(sink, id, person);
            FakeCapture cap = new FakeCapture(s);
            cap.open(true);
            assertEquals("RefusedPlain", sink.next());
            assertEquals("SecureHandshake", sink.next());
            assertEquals("PinChecked false", sink.next());
            assertEquals("SecureHandshake", sink.next());
            assertEquals("PinChecked true", sink.next());
            sink.until("Playing");
            s.close();
        }
        assertEquals(Arrays.asList("Living room TV", "Living room TV wrong"), person.asked);
        MiceScreen.forget(id);
    }

    @Test
    public void noPinTypedEndsInWordsAndThreeWrongOnesToo() throws Exception {
        String id = "mice:pin-none";
        MiceScreen.forget(id);
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            try {
                new FakeCapture(screen(sink, id, new Person())).open(true);
                fail("opened without a PIN");
            } catch (IOException e) {
                assertEquals(MiceScreen.NO_PIN, e.getMessage());
                assertEquals(MiracastWords.NO_PIN, MiracastWords.kind(ScreenCapture.words(e)));
            }
        }
        try (FakeWfdSink sink = FakeWfdSink.mice(pinSink())) {
            Person person = new Person("11111111", "22222222", "33333333", "12345678");
            try {
                new FakeCapture(screen(sink, id, person)).open(true);
                fail("three wrong PINs opened");
            } catch (IOException e) {
                assertEquals(MiceScreen.WRONG_PINS, e.getMessage());
                assertEquals(MiracastWords.WRONG_PIN, MiracastWords.kind(e.getMessage()));
            }
            assertEquals(MiceScreen.TRIES, person.asked.size());
        }
        MiceScreen.forget(id);
    }

    @Test
    public void thePinPromptTakesEightDigitsOnly() {
        CodeAsk a = CodeAsk.micePin("Living room TV", false);
        assertTrue(a.mice);
        assertEquals(Integer.valueOf(Mice.PIN_DIGITS), a.hint);
        assertNull(a.why);
        assertEquals("12345678", a.taken("1234 5678"));
        assertEquals("12345678", a.taken("1234-5678"));
        assertNull(a.taken("1234567"));
        assertNull(a.taken("123456789"));
        assertNull(a.taken("1234abcd"));
        assertEquals(CodeAsk.MICE_WRONG, CodeAsk.micePin("Living room TV", true).why);
        // a Luch TV's six digits and an AirPlay code stay as they were
        assertNull(new CodeAsk("TV", false, false, null, null).taken("12345678"));
        assertFalse(new CodeAsk("TV", true, false, 4, null).mice);
    }

    @Test
    public void thePinPromptAnswersOnceAndNothingAfter() throws Exception {
        CodeAsk a = CodeAsk.micePin("Living room TV", false);
        assertFalse("not a PIN: not sent", a.answer("1234"));
        assertTrue(a.answer("12345678"));
        // the first answer, though not a PIN, was Cancel-like: await sees it as given up
        assertNull(a.await(1));
        assertTrue(a.over());
        assertFalse(a.answer("12345678"));
    }
}
