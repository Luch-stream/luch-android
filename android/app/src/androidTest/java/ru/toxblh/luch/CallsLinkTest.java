// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
 * computer hears nothing of calls until it is switched on, then gets welcome.calls and the calls as they change; the
 * plain port and a computer not switched on get nothing.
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
            if (hub != null) hub.set(Pairing.hex(pc.ownFp), false);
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

    @Test
    public void onlyAComputerSwitchedOnHearsOfCalls() throws Exception {
        // Paired, not switched on: nothing about calls, and its command is refused.
        pc = TestSender.connect(10_000);
        pc.name = "Linux Laptop";
        hub.set(Pairing.hex(pc.ownFp), false);
        JSONObject welcome = pc.hello("calls");
        assertFalse(welcome.toString(), welcome.has("calls"));
        pc.send(new JSONObject().put("t", "call_cmd").put("do", "dial").put("number", "+15550123"));
        JSONObject no = until(pc, "error", 5_000);
        assertEquals("not_allowed", no.getString("code"));
        assertEquals("call_cmd", no.getString("for"));
        hub.phone(CallTracker.Phone.RINGING);
        hub.phone(CallTracker.Phone.IDLE);
        SystemClock.sleep(1_000);
        for (JSONObject m : pc.drain()) assertFalse("not a word of calls: " + m.optString("t"), "calls".equals(m.optString("t")));
        pc.send(new JSONObject().put("t", "bye"));

        // Switched on: the welcome says what the phone can do, and the calls come as they change.
        hub.set(Pairing.hex(pc.ownFp), true);
        pc = TestSender.connect(10_000);
        pc.name = "Linux Laptop";
        welcome = pc.hello("calls");
        JSONObject calls = welcome.getJSONObject("calls");
        assertEquals(1, calls.getInt("v"));
        assertNotNull(calls.getJSONArray("can"));
        assertEquals("the experiment cannot work in this build", 0, calls.getJSONArray("voice").length());
        assertEquals("", states(until(pc, "calls", 5_000)));
        hub.phone(CallTracker.Phone.RINGING);
        assertEquals("ringing", states(until(pc, "calls", 5_000)));
        hub.phone(CallTracker.Phone.IDLE);
        assertEquals("ended/missed", states(until(pc, "calls", 5_000)));
        // The experimental voice says why not, never ready.
        pc.send(new JSONObject().put("t", "call_voice").put("do", "start").put("id", "1").put("port", 50210)
                .put("audio", new JSONObject().put("codec", "audio/pcm").put("rate", 16000).put("channels", 1)
                        .put("frame_ms", 20)));
        assertEquals("voice_unavailable", until(pc, "error", 5_000).getString("code"));

        // The plain port: nothing about calls, whoever asks.
        TestSender old = TestSender.plain(10_000);
        JSONObject plain = old.helloOnly("calls");
        assertFalse(plain.toString(), plain.has("calls"));
        old.send(new JSONObject().put("t", "bye"));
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

    private void shell(String cmd) throws IOException {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            while (in.read() != -1) {
                // drain
            }
        }
    }
}
