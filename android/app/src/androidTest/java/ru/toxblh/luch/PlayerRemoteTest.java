// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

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
import java.io.InputStream;

/**
 * The video screen with the remote (PROTOCOL.md 4b, "On the TV" and "The page"): up shows the controls and hides them
 * again, the start says subtitles, quality and speed under them, and the tab's icon and title stand over the title.
 */
@RunWith(AndroidJUnit4.class)
public class PlayerRemoteTest {
    private Instrumentation instrumentation;
    private TestSender sender;
    private TestHttp http;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        Context context = instrumentation.getTargetContext();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        sender = TestSender.connect(10_000);
        sender.hello("media");
        long until = SystemClock.uptimeMillis() + 60_000;
        while ((Bench.cached(context) == null || Bench.running()) && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) {
            try {
                sender.send(new JSONObject().put("t", "stop"));
            } catch (Exception | AssertionError ignored) {
            }
            sender.close();
        }
        if (http != null) http.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MediaCast.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        shell("input keyevent KEYCODE_HOME");
    }

    private interface Holds {
        boolean now();
    }

    private static void waitFor(Holds ok, long ms, String what) {
        long until = SystemClock.uptimeMillis() + ms;
        while (!ok.now()) {
            if (SystemClock.uptimeMillis() > until) throw new AssertionError(what);
            SystemClock.sleep(100);
        }
    }

    private void untilPlaying() throws Exception {
        long end = SystemClock.uptimeMillis() + 15_000;
        while (true) {
            long left = end - SystemClock.uptimeMillis();
            if (left <= 0) throw new AssertionError("timed out waiting for playing");
            JSONObject m = sender.next(left);
            if ("media_state".equals(m.optString("t")) && "playing".equals(m.optString("state"))) return;
        }
    }

    private static <T> T onMain(java.util.concurrent.Callable<T> c) {
        Object[] out = new Object[1];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            try {
                out[0] = c.call();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }

    private static MediaActivity player() {
        MediaActivity a = MediaActivity.shown;
        assertNotNull("the player", a);
        return a;
    }

    private JSONObject clip(String title) throws Exception {
        return new JSONObject().put("t", "media").put("via", "sender").put("title", title)
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4")).put("mime", "video/mp4")
                        .put("w", 480).put("h", 270).put("codec", "avc1.4d401e")))
                .put("subs", new JSONArray().put(new JSONObject().put("id", "en").put("url", http.url("en.vtt"))
                        .put("mime", "text/vtt").put("lang", "en").put("label", "English")));
    }

    @Test
    public void startSaysSubtitlesQualityAndSpeedThenUpTogglesTheControls() throws Exception {
        sender.send(clip("Test clip").put("rate", 1.5));
        untilPlaying();
        waitFor(() -> MediaActivity.shown != null && onMain(() -> MediaActivity.shown.stateLineShown()) != null
                && onMain(() -> MediaActivity.shown.stateLineShown()).contains("270p"), 5_000, "the state line");
        String line = onMain(() -> player().stateLineShown());
        assertTrue(line, line.startsWith("Subtitles: "));
        assertTrue(line, line.endsWith("270p  ·  Speed 1.5×"));

        // left alone while playing, the controls and the line go
        waitFor(() -> !onMain(() -> player().osdUp()), 6_000, "the controls hidden");
        assertEquals(null, onMain(() -> player().stateLineShown()));

        shell("input keyevent KEYCODE_DPAD_UP");
        waitFor(() -> onMain(() -> player().osdUp()), 2_000, "up shows the controls");
        assertNotNull("up says the state too", onMain(() -> player().stateLineShown()));
        shell("input keyevent KEYCODE_DPAD_UP");
        waitFor(() -> !onMain(() -> player().osdUp()), 2_000, "up again hides them");
        shell("input keyevent KEYCODE_DPAD_UP");
        waitFor(() -> onMain(() -> player().osdUp()), 2_000, "and up shows them again");
    }

    @Test
    public void theTabsIconAndTitleStandOverTheTitle() throws Exception {
        sender.send(clip("Frieren · S1 E5").put("page", new JSONObject().put("title", "Kodik — Frieren")
                .put("icon", http.url("photo50.jpg"))));
        untilPlaying();
        assertEquals("Kodik — Frieren", onMain(() -> player().siteLine()));
        waitFor(() -> onMain(() -> player().siteIconShown()), 5_000, "the tab's icon");

        // the same title twice is said once; an icon the TV may not fetch is left out
        sender.send(clip("Same").put("page", new JSONObject().put("title", "Same").put("icon", "http://10.9.9.9/f.ico")));
        untilPlaying();
        waitFor(() -> "".equals(onMain(() -> player().siteLine())), 3_000, "no line for the same title");
        assertFalse(onMain(() -> player().siteIconShown()));
    }

    private void shell(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[4096];
            while (in.read(buf) > 0) {
                // wait for the command to finish
            }
        }
        pfd.close();
    }
}
