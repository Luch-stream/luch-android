// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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
 * Another paired device sees the TV's show and controls it (PROTOCOL.md 4o): a laptop casts a video, a phone that
 * only watches (want control) sees it in its welcome, pauses it, is refused what the show cannot do, and stops it;
 * the laptop hears who did. A sender that is not paired sees only that the TV is busy.
 */
@RunWith(AndroidJUnit4.class)
public class ShowControlTest {
    private Instrumentation instrumentation;
    private Context context;
    private TestSender laptop, phone;
    private TestHttp http;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        laptop = TestSender.connect(10_000);
        laptop.name = "Linux Laptop";
        laptop.hello("media");
        laptop.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip")
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4"))
                        .put("mime", "video/mp4").put("w", 480).put("h", 270))));
        until(laptop, "media_ready", 15_000);
        long end = SystemClock.uptimeMillis() + 15_000;
        while (!"playing".equals(until(laptop, "media_state", end - SystemClock.uptimeMillis()).optString("state"))) {
            // loading first
        }
    }

    @After
    public void tearDown() throws Exception {
        if (phone != null) phone.close();
        if (laptop != null) laptop.close();
        if (http != null) http.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MediaCast.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        shell("input keyevent KEYCODE_HOME");
    }

    @Test
    public void aPairedPhoneSeesPausesAndStopsTheLaptopsVideo() throws Exception {
        phone = TestSender.connect(10_000);
        phone.id = "phone-in-the-kitchen";
        phone.name = "Phone";
        JSONObject show = phone.hello("control").getJSONObject("show");
        assertEquals("media", show.getString("kind"));
        assertEquals("Test clip", show.getString("title"));
        assertEquals(laptop.id, show.getJSONObject("from").getString("id"));
        assertEquals("Linux Laptop", show.getJSONObject("from").getString("name"));
        assertEquals("[\"play\",\"pause\",\"toggle\",\"seek\",\"skip\",\"stop\"]", show.getJSONArray("can").toString());

        phone.send(new JSONObject().put("t", "media_cmd").put("do", "pause"));
        assertEquals("paused", showState(phone, "paused", 5_000).getString("state"));
        // The laptop's own state says it was not its doing.
        JSONObject s;
        do {
            s = until(laptop, "media_state", 5_000);
        } while (!"paused".equals(s.optString("state")));
        assertEquals("receiver", s.getString("by"));

        // No next episode here: refused, and nothing changes.
        phone.send(new JSONObject().put("t", "media_cmd").put("do", "next"));
        JSONObject no = until(phone, "error", 5_000);
        assertEquals("cannot", no.getString("code"));
        assertEquals("media_cmd", no.getString("for"));

        phone.send(new JSONObject().put("t", "media_cmd").put("do", "stop"));
        JSONObject stop = until(laptop, "stop", 5_000);
        assertEquals("stopped_elsewhere", stop.getString("reason"));
        assertEquals("Phone", stop.getString("who"));
        showState(phone, null, 5_000);
        assertNull(MediaCast.current);
    }

    @Test
    public void aSenderNotPairedSeesOnlyBusyAndControlsNothing() throws Exception {
        TestSender probe = TestSender.tls(10_000, "show-control-stranger");
        try {
            probe.send(new JSONObject().put("t", "hello").put("v", 1).put("id", "stranger").put("name", "Stranger")
                    .put("want", new JSONArray()).put("probe", true));
            JSONObject w = probe.next(5_000);
            assertEquals("{\"kind\":\"busy\"}", w.getJSONObject("show").toString());
        } finally {
            probe.close();
        }
        phone = TestSender.plain(10_000);
        phone.id = "older-sender";
        JSONObject w = phone.helloOnly();
        assertEquals("{\"kind\":\"busy\"}", w.getJSONObject("show").toString());
        phone.send(new JSONObject().put("t", "media_cmd").put("do", "stop"));
        assertEquals("not_allowed", until(phone, "error", 5_000).getString("code"));
        PairPrompt p = PairPrompt.current;
        if (p != null) p.dismiss();
        SystemClock.sleep(500);
        assertEquals("the video goes on", laptop.id, ControlServer.senderId(ControlServer.onScreen()));
    }

    /** The next show_state whose show has {@code state} (null: whose kind is none). */
    private static JSONObject showState(TestSender s, String state, long ms) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (true) {
            JSONObject show = until(s, "show_state", end - SystemClock.uptimeMillis()).getJSONObject("show");
            if (state == null ? "none".equals(show.optString("kind")) : state.equals(show.optString("state"))) {
                return show;
            }
        }
    }

    /** The next message of {@code s} of type {@code t}, skipping the rest. */
    private static JSONObject until(TestSender s, String t, long ms) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < end) {
            JSONObject m = s.next(end - SystemClock.uptimeMillis());
            if (t.equals(m.optString("t"))) return m;
        }
        throw new AssertionError("no " + t);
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
