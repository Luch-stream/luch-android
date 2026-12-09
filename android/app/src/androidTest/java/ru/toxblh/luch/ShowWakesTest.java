// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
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

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Every show wakes the TV (Wake): from sleep and from its screensaver, as mirroring always did. On a box on a TV's HDMI
 * input that wake-up is what makes the box turn the TV on and switch to it (HdmiCec). Presses the sleep key: an
 * emulator only, never a TV on Wi-Fi.
 */
@RunWith(AndroidJUnit4.class)
public class ShowWakesTest {
    private Instrumentation instrumentation;
    private Context context;
    private TestSender sender;
    private TestHttp http;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        sender = TestSender.connect(10_000);
        sender.hello("media", "photo");
        shell("input keyevent KEYCODE_HOME");
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) sender.close();
        if (http != null) http.close();
        shell("cmd dreams stop-dreaming");
        shell("input keyevent KEYCODE_WAKEUP");
        shell("wm dismiss-keyguard");
        shell("input keyevent KEYCODE_HOME");
    }

    private JSONObject photo() throws Exception {
        return new JSONObject().put("t", "photo").put("index", 0).put("items", new JSONArray()
                .put(new JSONObject().put("url", http.url("photo50.jpg")).put("mime", "image/jpeg").put("name", "IMG_1.jpg")));
    }

    private JSONObject media() throws Exception {
        return new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip")
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4"))
                        .put("mime", "video/mp4").put("w", 480).put("h", 270).put("codec", "avc1.4d401e")));
    }

    @Test
    public void aPhotoWakesASleepingTv() throws Exception {
        sleep();
        sender.send(photo());
        awake("photo");
        until("photo_ready", 10_000);
    }

    @Test
    public void aVideoWakesASleepingTv() throws Exception {
        sleep();
        sender.send(media());
        awake("media");
        until("media_ready", 10_000);
    }

    @Test
    public void aPhotoEndsTheScreensaver() throws Exception {
        dream();
        sender.send(photo());
        awake("photo over a dream");
        until("photo_ready", 10_000);
    }

    @Test
    public void anAppWakesASleepingTv() throws Exception {
        assumeTrue("YouTube installed", Remote.installed(context, Remote.YOUTUBE) != null);
        sleep();
        sender.send(new JSONObject().put("t", "open_app").put("app", "youtube").put("id", "aqz-KE-bpKQ"));
        awake("open_app");
        shell("am force-stop " + Remote.installed(context, Remote.YOUTUBE));
    }

    @Test
    public void aTurnWithinAShowLeavesTheTvAsleep() throws Exception {
        JSONObject show = photo();
        show.getJSONArray("items").put(new JSONObject().put("url", http.url("photo.heic")).put("mime", "image/heic")
                .put("name", "IMG_2"));
        sender.send(show);
        until("photo_ready", 10_000);
        SystemClock.sleep(2_000);   // the screen's own turn-on is spent: a sleep before it is undone by it
        sleep();
        sender.send(new JSONObject().put("t", "photo_index").put("index", 1));
        SystemClock.sleep(3_000);
        assertEquals("the person put it to sleep", "Asleep", wakefulness());
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private void sleep() throws Exception {
        shell("input keyevent KEYCODE_SLEEP");
        waitFor("Asleep", 5_000, "did not go to sleep");
        SystemClock.sleep(1_000);   // the display finishes turning off, as on a TV left alone
    }

    private void dream() throws Exception {
        shell("cmd dreams start-dreaming");
        long until = SystemClock.uptimeMillis() + 5_000;
        while (!"Dreaming".equals(wakefulness()) && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        assumeTrue("this device dreams on request", "Dreaming".equals(wakefulness()));
        SystemClock.sleep(1_000);
    }

    private void awake(String what) throws Exception {
        waitFor("Awake", 5_000, what + " left the TV " + wakefulness());
    }

    private void waitFor(String state, long ms, String message) throws Exception {
        long until = SystemClock.uptimeMillis() + ms;
        while (!state.equals(wakefulness()) && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        assertEquals(message, state, wakefulness());
    }

    private void until(String t, long ms) throws Exception {
        long until = SystemClock.uptimeMillis() + ms;
        while (SystemClock.uptimeMillis() < until) {
            JSONObject m = sender.next(Math.max(1, until - SystemClock.uptimeMillis()));
            if (m != null && t.equals(m.optString("t"))) return;
        }
        assertTrue("no " + t, false);
    }

    private static final Pattern WAKEFULNESS = Pattern.compile("mWakefulness=(\\w+)");

    /** Awake, Asleep, Dreaming or Dozing, as dumpsys power says. */
    private String wakefulness() throws Exception {
        Matcher m = WAKEFULNESS.matcher(shell("dumpsys power"));
        return m.find() ? m.group(1) : "?";
    }

    private String shell(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        pfd.close();
        return out.toString("UTF-8");
    }
}
