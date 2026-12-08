// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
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
import java.io.InputStream;

/**
 * A show's screen from the home screen (ScreenOpener): the player left in the background by Home comes back for the
 * next video, and a screen the system will not bring up is said to the sender and opened with Luch. An instrumented
 * app may always start its screens from the background, so the refusal is ScreenOpener.refuseForTest.
 */
@RunWith(AndroidJUnit4.class)
public class ScreenOpensTest {
    private Instrumentation instrumentation;
    private Context context;
    private TestSender sender;
    private TestHttp http;
    /** "Display over other apps" as it was before the test (allow, ignore, deny or default), put back after. */
    private String overlayWas;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        overlayWas = overlayMode(shell("appops get " + context.getPackageName() + " SYSTEM_ALERT_WINDOW"));
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        sender = TestSender.connect(10_000);
        sender.hello("media", "photo");
        long until = SystemClock.uptimeMillis() + 60_000;
        while ((Bench.cached(context) == null || Bench.running()) && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
        shell("input keyevent KEYCODE_HOME");
    }

    @After
    public void tearDown() throws Exception {
        ScreenOpener.refuseForTest = false;
        if (sender != null) sender.close();
        if (http != null) http.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MediaCast.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        shell("input keyevent KEYCODE_HOME");
        if (overlayWas != null) shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW " + overlayWas);
    }

    /** The mode in {@code appops get}'s answer ("SYSTEM_ALERT_WINDOW: allow; time=…"); "default" when none is set. */
    static String overlayMode(String answer) {
        for (String mode : new String[]{"allow", "ignore", "deny", "foreground"}) {
            if (answer.matches("(?s).*SYSTEM_ALERT_WINDOW: " + mode + "\\b.*")) return mode;
        }
        return "default";
    }

    private JSONObject media() throws Exception {
        return new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip")
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4"))
                        .put("mime", "video/mp4").put("w", 480).put("h", 270).put("codec", "avc1.4d401e")));
    }

    @Test
    public void thePlayerLeftByHomeComesBackForTheNextVideo() throws Exception {
        sender.send(media());
        until("media_ready", 5_000);
        state("playing", 15_000);
        shell("input keyevent KEYCODE_HOME");
        waitFor(() -> !ScreenOpener.inFront(MediaActivity.class), 5_000, "the player behind the home screen");
        assertNotNull("Home leaves the player in the background", MediaActivity.shown);
        sender.drain();
        sender.send(media());
        until("media_ready", 5_000);
        state("playing", 15_000);
        assertTrue("the player in front again", ScreenOpener.inFront(MediaActivity.class));
    }

    @Test
    public void aRefusedScreenIsSaidAndOpensWithLuch() throws Exception {
        ScreenOpener.refuseForTest = true;
        sender.send(media());
        JSONObject first = until(m -> m.optString("t").equals("media_ready") || m.optString("t").equals("error"),
                10_000, "an answer");
        assertEquals("not ready before the screen is up", "error", first.getString("t"));
        assertEquals("screen_not_shown", first.getString("code"));
        assertEquals("media", first.getString("for"));
        assertNotNull("the show waits for the person", MediaCast.current);
        // The person opens Luch: its status screen opens the show.
        ScreenOpener.refuseForTest = false;
        context.startActivity(new Intent(context, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        until("media_ready", 10_000);
        state("playing", 15_000);
    }

    /**
     * The player left in the background takes the next video while its screen is refused: it must not time its load
     * without a surface (an "error" stop after 30 s) but wait, said not shown, and play once Luch is opened.
     */
    @Test
    public void aBackgroundPlayerWaitsForItsScreenInsteadOfFailingTheLoad() throws Exception {
        sender.send(media());
        until("media_ready", 5_000);
        state("playing", 15_000);
        shell("input keyevent KEYCODE_HOME");
        waitFor(() -> !ScreenOpener.inFront(MediaActivity.class), 5_000, "the player behind the home screen");
        sender.drain();
        ScreenOpener.refuseForTest = true;
        sender.send(media());
        JSONObject e = until("error", 10_000);
        assertEquals("screen_not_shown", e.getString("code"));
        long until = SystemClock.uptimeMillis() + 40_000;
        while (SystemClock.uptimeMillis() < until) {
            JSONObject m;
            try {
                m = sender.next(until - SystemClock.uptimeMillis());
            } catch (AssertionError quiet) {
                break;
            }
            assertTrue("nothing ends it while it waits: " + m, !m.optString("t").equals("stop")
                    && !(m.optString("t").equals("media_state") && m.optString("state").equals("error")));
        }
        assertNotNull("still waiting for the person", MediaCast.current);
        ScreenOpener.refuseForTest = false;
        context.startActivity(new Intent(context, StatusActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        until("media_ready", 10_000);
        state("playing", 15_000);
    }

    @Test
    public void aRefusedPhotoNobodyOpensEndsAfterAMinute() throws Exception {
        ScreenOpener.refuseForTest = true;
        sender.send(new JSONObject().put("t", "photo").put("items", new JSONArray()
                .put(new JSONObject().put("url", http.url("photo50.jpg")).put("mime", "image/jpeg"))));
        JSONObject e = until("error", 10_000);
        assertEquals("screen_not_shown", e.getString("code"));
        assertEquals("photo", e.getString("for"));
        JSONObject stop = until(m -> m.optString("t").equals("stop"), ScreenPlan.WAIT_MS + 10_000, "the stop");
        assertEquals("screen_not_shown", stop.getString("reason"));
        assertNull(PhotoSession.current);
    }

    @Test
    public void aLauncherHearsOfEveryKindOfShow() throws Exception {
        sender.send(media());
        until("media_ready", 5_000);
        assertEquals("media", ScreenOpener.kindNow());
    }

    // ---- helpers ----

    interface Check {
        boolean test(JSONObject m) throws Exception;
    }

    interface Holds {
        boolean now();
    }

    private JSONObject until(String t, long ms) throws Exception {
        return until(m -> m.optString("t").equals(t), ms, t);
    }

    private JSONObject until(Check p, long ms, String what) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (true) {
            long left = end - SystemClock.uptimeMillis();
            if (left <= 0) throw new AssertionError("timed out waiting for " + what);
            JSONObject m;
            try {
                m = sender.next(left);
            } catch (AssertionError quiet) {
                throw new AssertionError("timed out waiting for " + what);
            }
            if (p.test(m)) return m;
        }
    }

    private void state(String s, long ms) throws Exception {
        until(m -> m.optString("t").equals("media_state") && m.optString("state").equals(s), ms, s);
    }

    private static void waitFor(Holds ok, long ms, String what) {
        long until = SystemClock.uptimeMillis() + ms;
        while (!ok.now()) {
            if (SystemClock.uptimeMillis() > until) throw new AssertionError(what);
            SystemClock.sleep(100);
        }
    }

    private String shell(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        pfd.close();
        return out.toString("UTF-8");
    }
}
