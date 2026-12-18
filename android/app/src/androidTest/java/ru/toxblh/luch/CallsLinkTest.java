// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNotNull;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Phone calls on a computer through the real control port (PROTOCOL.md 4r), on a phone or a phone emulator: a paired
 * computer reads its setting in welcome.calls and gets what that setting says (off: nothing; notify: the calls and
 * decline; voice: everything); it may ask for more, which the phone's card answers; the plain port gets nothing.
 *
 * <p>{@link #aRealCallIsHeardAnsweredAndEnded} needs a call from outside and runs only when asked
 * ({@code -e call 1}): while it waits, {@code adb -s emulator-NNNN emu gsm call 5550100} rings the emulator; the test
 * then answers and hangs up through call_cmd and logs what it heard under the tag LuchCalls. Emulators only.
 */
@RunWith(AndroidJUnit4.class)
public class CallsLinkTest {
    private Instrumentation instrumentation;
    private Context context;
    private CallsHub hub;
    private TestSender pc;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        assumeTrue("a device that makes phone calls", Calls.supported(context));
        LuchService.start(context);
        hub = Calls.hub(context);
        assumeNotNull(hub);
    }

    @After
    public void tearDown() throws Exception {
        if (pc != null) {
            if (hub != null) hub.set(Pairing.hex(pc.ownFp), CallsConsent.OFF);
            pc.send(new JSONObject().put("t", "bye"));
        }
        if (hub != null) hub.phone(CallTracker.Phone.IDLE);
    }

    private JSONObject until(TestSender s, String t, long ms) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (true) {
            JSONObject m = s.next(Math.max(1, end - SystemClock.uptimeMillis()));
            if (t.equals(m.optString("t"))) return m;
        }
    }

    private static String states(JSONObject calls) throws Exception {
        StringBuilder sb = new StringBuilder();
        JSONArray a = calls.getJSONArray("calls");
        for (int i = 0; i < a.length(); i++) {
            JSONObject c = a.getJSONObject(i);
            sb.append(sb.length() == 0 ? "" : ",").append(c.getString("state"))
                    .append(c.has("end") ? "/" + c.getString("end") : "");
        }
        return sb.toString();
    }

    private TestSender connect() throws Exception {
        TestSender s = TestSender.connect(10_000);
        s.name = "Linux Laptop";
        return s;
    }

    private void waitFor(java.util.concurrent.Callable<Boolean> what, long ms, String why) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (!what.call()) {
            assertTrue(why, SystemClock.uptimeMillis() < end);
            SystemClock.sleep(50);
        }
    }

    @Test
    public void eachSettingGivesWhatItSays() throws Exception {
        // Seeing calls, and ending them (decline): without the second a notification has no button at all.
        shell("pm grant " + context.getPackageName() + " android.permission.READ_PHONE_STATE");
        shell("pm grant " + context.getPackageName() + " android.permission.ANSWER_PHONE_CALLS");
        Calls.refresh(context);
        // Off: the welcome says so, for the computer to offer the setup; not a word of the calls, no command obeyed.
        pc = connect();
        String fp = Pairing.hex(pc.ownFp);
        hub.set(fp, CallsConsent.OFF);
        JSONObject calls = pc.hello("calls").getJSONObject("calls");
        assertEquals("off", calls.getString("mode"));
        assertEquals(0, calls.getJSONArray("can").length());
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "dial").put("number", "+15550123"));
        JSONObject no = until(pc, "error", 5_000);
        assertEquals("not_allowed", no.getString("code"));
        assertEquals("call_cmd", no.getString("for"));
        hub.phone(CallTracker.Phone.RINGING);
        hub.phone(CallTracker.Phone.IDLE);
        SystemClock.sleep(1_000);
        for (JSONObject m : pc.drain()) assertFalse("not a word of calls: " + m.optString("t"), "calls".equals(m.optString("t")));

        // Notify, chosen on the phone while the computer is connected: it hears "set", then the calls; it may
        // decline and nothing else.
        hub.set(fp, CallsConsent.NOTIFY);
        JSONObject set = until(pc, "calls_setup", 5_000);
        assertEquals("set", set.getString("state"));
        assertEquals("notify", set.getString("mode"));
        assertEquals("[\"decline\"]", set.getJSONObject("calls").getJSONArray("can").toString());
        hub.phone(CallTracker.Phone.RINGING);
        JSONObject m = until(pc, "calls", 5_000);
        while (!"ringing".equals(states(m))) m = until(pc, "calls", 5_000);
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "answer")
                .put("id", m.getJSONArray("calls").getJSONObject(0).getString("id")));
        assertEquals("what is not in can", "cannot", until(pc, "error", 5_000).getString("code"));
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "dial").put("number", "+15550123"));
        assertEquals("cannot", until(pc, "error", 5_000).getString("code"));
        hub.phone(CallTracker.Phone.IDLE);
        assertEquals("ended/missed", states(until(pc, "calls", 5_000)));
        // Bluetooth is for voice only.
        pc.send(new JSONObject().put("t", "calls_bt").put("do", "check"));
        assertEquals("not_allowed", until(pc, "error", 5_000).getString("code"));

        // Voice: a new connection reads it in the welcome.
        pc.send(new JSONObject().put("t", "bye"));
        hub.set(fp, CallsConsent.VOICE);
        pc = connect();
        calls = pc.hello("calls").getJSONObject("calls");
        assertEquals("voice", calls.getString("mode"));
        assertEquals(1, calls.getInt("v"));
        // The experimental voice: listed only where the shell was set up and its test passed (by hand, in the
        // settings, with Shizuku running); elsewhere it says why not, and without a call there is none to take.
        ShellSteps steps = Calls.steps(context);
        boolean shell = hub.consent().voice() && hub.consent().shellPassed() && steps != null && steps.works();
        assertEquals(shell ? "[\"luch\"]" : "[]", calls.getJSONArray("voice").toString());
        assertEquals("", states(until(pc, "calls", 5_000)));
        pc.send(new JSONObject().put("t", "call_voice").put("do", "start").put("id", "1").put("port", 50210)
                .put("audio", new JSONObject().put("codec", "audio/pcm").put("rate", 16000).put("channels", 1)
                        .put("frame_ms", 20)));
        assertEquals(shell ? "no_call" : "voice_unavailable", until(pc, "error", 5_000).getString("code"));
        // The Bluetooth pairing is answered with a state, whatever this device's Bluetooth is.
        pc.send(new JSONObject().put("t", "calls_bt").put("do", "pair").put("addr", "00:1A:7D:DA:71:13")
                .put("name", "Linux Laptop"));
        JSONObject bt = until(pc, "calls_bt", 10_000);
        android.util.Log.i("LuchCalls", "calls_bt " + bt.optString("state") + " " + bt.optString("reason"));
        assertTrue(bt.toString(), bt.has("state"));

        // The plain port: nothing about calls, whoever asks.
        TestSender old = TestSender.plain(10_000);
        JSONObject plain = old.helloOnly("calls");
        assertFalse(plain.toString(), plain.has("calls"));
        old.send(new JSONObject().put("t", "bye"));
    }

    /** The computer asks: more goes to the phone's card (denied, then allowed), less is done at once. */
    @Test
    public void theComputerAsksAndThePhoneAnswers() throws Exception {
        shell("pm grant " + context.getPackageName() + " android.permission.READ_PHONE_STATE");
        pc = connect();
        String fp = Pairing.hex(pc.ownFp);
        hub.set(fp, CallsConsent.OFF);
        pc.hello("calls");
        pc.send(new JSONObject().put("t", "calls_setup").put("want", "notify"));
        assertEquals("asking", until(pc, "calls_setup", 5_000).getString("state"));
        waitFor(() -> PairPrompt.current != null && PairPrompt.current.asking(), 5_000, "the phone did not ask");
        PairPrompt.current.pressDeny();
        JSONObject refused = until(pc, "calls_setup", 5_000);
        assertEquals("refused", refused.getString("state"));
        assertEquals("denied", refused.getString("reason"));
        assertEquals("off", refused.getString("mode"));
        assertEquals("off", hub.consent().mode(fp));

        pc.send(new JSONObject().put("t", "calls_setup").put("want", "notify"));
        assertEquals("asking", until(pc, "calls_setup", 5_000).getString("state"));
        waitFor(() -> PairPrompt.current != null && PairPrompt.current.asking(), 5_000, "the phone did not ask again");
        PairPrompt.current.pressAllow();
        JSONObject set = until(pc, "calls_setup", 5_000);
        assertEquals(set.toString(), "set", set.getString("state"));
        assertEquals("notify", set.getString("mode"));
        assertEquals("notify", hub.consent().mode(fp));
        assertEquals("the calls follow", "", states(until(pc, "calls", 5_000)));

        // Less than it has: no question.
        pc.send(new JSONObject().put("t", "calls_setup").put("want", "off"));
        set = until(pc, "calls_setup", 5_000);
        assertEquals("set", set.getString("state"));
        assertEquals("off", set.getString("mode"));
        assertNull("nobody was asked", PairPrompt.current);
    }

    /** With a call from outside ({@code emu gsm call}); see the class comment. */
    @Test
    public void aRealCallIsHeardAnsweredAndEnded() throws Exception {
        assumeTrue("only when asked: -e call 1", "1".equals(InstrumentationRegistry.getArguments().getString("call")));
        String pkg = context.getPackageName();
        // -e notes 1: who is calling only from the dialer's notification, as the play build has it. The call log's
        // permission must then be revoked beforehand (revoking kills the app) and CallNotes allowed:
        // cmd notification allow_listener <package>/ru.toxblh.luch.CallNotes
        boolean notes = "1".equals(InstrumentationRegistry.getArguments().getString("notes"));
        for (String p : notes ? new String[] {"READ_PHONE_STATE", "ANSWER_PHONE_CALLS", "CALL_PHONE"}
                : new String[] {"READ_PHONE_STATE", "ANSWER_PHONE_CALLS", "CALL_PHONE", "READ_CALL_LOG",
                "READ_CONTACTS"}) {
            shell("pm grant " + pkg + " android.permission." + p);
        }
        if (notes) {
            assertFalse("revoke READ_CALL_LOG first", Calls.granted(context, Calls.CALL_LOG));
            assertTrue("allow the listener first", CallNotes.enabled(context));
        }
        hub.consent().setWho(true);
        pc = TestSender.connect(10_000);
        pc.name = "Linux Laptop";
        hub.set(Pairing.hex(pc.ownFp), true);
        Calls.refresh(context);
        JSONObject welcome = pc.hello("calls");
        android.util.Log.i("LuchCalls", "welcome.calls " + welcome.optJSONObject("calls"));
        String can = welcome.getJSONObject("calls").getJSONArray("can").toString();
        assertTrue(can, can.contains("answer") && can.contains("hangup") && can.contains("dial"));
        until(pc, "calls", 5_000);
        android.util.Log.i("LuchCalls", "waiting for a call");

        JSONObject ringing = null;
        long end = SystemClock.uptimeMillis() + 90_000;
        while (ringing == null || !ringing.getJSONArray("calls").getJSONObject(0).has("number")) {
            JSONObject m = until(pc, "calls", end - SystemClock.uptimeMillis());
            android.util.Log.i("LuchCalls", "heard " + states(m) + " number="
                    + (m.getJSONArray("calls").length() > 0 && m.getJSONArray("calls").getJSONObject(0).has("number")));
            if ("ringing".equals(states(m))) ringing = m;
        }
        JSONObject call = ringing.getJSONArray("calls").getJSONObject(0);
        assertEquals("in", call.getString("dir"));
        assertEquals("the number the emulator's console called from", "5550100",
                call.getString("number").replaceAll("[^0-9]", "").replaceFirst("^1(?=555)", ""));
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "answer").put("id", call.getString("id")));
        JSONObject active = until(pc, "calls", 15_000);
        while (!"active".equals(states(active))) active = until(pc, "calls", 15_000);
        android.util.Log.i("LuchCalls", "answered: active");
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "mute").put("on", true));
        JSONObject muted = until(pc, "calls", 10_000);
        android.util.Log.i("LuchCalls", "muted=" + muted.optBoolean("muted"));
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "hangup").put("id", call.getString("id")));
        JSONObject ended = until(pc, "calls", 15_000);
        while (!states(ended).startsWith("ended")) ended = until(pc, "calls", 15_000);
        android.util.Log.i("LuchCalls", "hung up: " + states(ended));
        assertEquals("ended/local", states(ended));
        assertTrue("muted in the call", muted.optBoolean("muted"));
    }

    /**
     * The other paths, with a call from outside as above ({@code -e call 2}): the ringing call is declined from the
     * computer, then the computer dials and hangs up.
     */
    @Test
    public void aRealCallIsDeclinedAndAnotherDialled() throws Exception {
        assumeTrue("only when asked: -e call 2", "2".equals(InstrumentationRegistry.getArguments().getString("call")));
        String pkg = context.getPackageName();
        for (String p : new String[] {"READ_PHONE_STATE", "ANSWER_PHONE_CALLS", "CALL_PHONE"}) {
            shell("pm grant " + pkg + " android.permission." + p);
        }
        pc = TestSender.connect(10_000);
        pc.name = "Linux Laptop";
        hub.set(Pairing.hex(pc.ownFp), true);
        Calls.refresh(context);
        pc.hello("calls");
        until(pc, "calls", 5_000);
        android.util.Log.i("LuchCalls", "waiting for a call");
        JSONObject m = until(pc, "calls", 90_000);
        while (!"ringing".equals(states(m))) m = until(pc, "calls", 90_000);
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "decline")
                .put("id", m.getJSONArray("calls").getJSONObject(0).getString("id")));
        while (!states(m).startsWith("ended")) m = until(pc, "calls", 15_000);
        android.util.Log.i("LuchCalls", "declined: " + states(m));
        assertEquals("ended/declined", states(m));

        pc.send(new JSONObject().put("t", "call_cmd").put("do", "dial").put("number", "5550123"));
        m = until(pc, "calls", 20_000);
        while (!"active".equals(states(m))) m = until(pc, "calls", 20_000);
        JSONObject out = m.getJSONArray("calls").getJSONObject(0);
        android.util.Log.i("LuchCalls", "dialled: " + states(m) + " " + out.getString("dir"));
        assertEquals("out", out.getString("dir"));
        assertEquals("5550123", out.getString("number"));
        SystemClock.sleep(3_000);   // long enough for the console to list it (emu gsm list)
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "hangup"));
        while (!states(m).startsWith("ended")) m = until(pc, "calls", 15_000);
        android.util.Log.i("LuchCalls", "hung up: " + states(m));
        assertEquals("ended/local", states(m));
    }

    /**
     * EXPERIMENTAL. The voice through Luch, with a call from outside as above ({@code -e call 3}) on a device where
     * the shell was set up by hand (Shizuku running and allowed, the settings' test passed): the call is answered,
     * its voice asked for, and the shell's side opens the call's two directions and sends frames.
     */
    @Test
    public void aRealCallsVoiceIsOpenedThroughTheShell() throws Exception {
        assumeTrue("only when asked: -e call 3", "3".equals(InstrumentationRegistry.getArguments().getString("call")));
        String pkg = context.getPackageName();
        for (String p : new String[] {"READ_PHONE_STATE", "ANSWER_PHONE_CALLS", "CALL_PHONE"}) {
            shell("pm grant " + pkg + " android.permission." + p);
        }
        pc = connect();
        hub.set(Pairing.hex(pc.ownFp), CallsConsent.VOICE);
        Calls.refresh(context);
        JSONObject welcome = pc.hello("calls");
        android.util.Log.i("LuchCalls", "welcome.calls " + welcome.optJSONObject("calls"));
        assertEquals("set the shell up first", "[\"luch\"]",
                welcome.getJSONObject("calls").getJSONArray("voice").toString());
        until(pc, "calls", 5_000);
        android.util.Log.i("LuchCalls", "waiting for a call");
        JSONObject m = until(pc, "calls", 90_000);
        while (!"ringing".equals(states(m))) m = until(pc, "calls", 90_000);
        String id = m.getJSONArray("calls").getJSONObject(0).getString("id");
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "answer").put("id", id));
        while (!"active".equals(states(m))) m = until(pc, "calls", 15_000);
        pc.send(new JSONObject().put("t", "call_voice").put("do", "start").put("id", id).put("port", 50210)
                .put("audio", new JSONObject().put("codec", "audio/pcm").put("rate", 16000).put("channels", 1)
                        .put("frame_ms", 20)));
        JSONObject answer = pc.next(15_000);
        while (!"call_voice".equals(answer.optString("t")) && !"error".equals(answer.optString("t"))) {
            answer = pc.next(15_000);
        }
        android.util.Log.i("LuchCalls", "call_voice answered " + answer.optString("state") + answer.optString("code")
                + " " + answer.optString("message"));
        assertEquals(answer.optString("message"), "ready", answer.optString("state"));
        SystemClock.sleep(3_000);
        CallVoice session = hub.voiceSession();
        int sent = session == null ? -1 : session.sent;
        android.util.Log.i("LuchCalls", "frames of the far end's voice sent in 3 s: " + sent);
        pc.send(new JSONObject().put("t", "call_voice").put("do", "stop"));
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "hangup").put("id", id));
        while (!states(m).startsWith("ended")) m = until(pc, "calls", 15_000);
        assertTrue("frames sent: " + sent, sent > 50);
    }

    private void shell(String cmd) throws IOException {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            while (in.read() != -1) {
                // drain
            }
        }
    }
}
