// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A mirroring session started the way a sender starts it: over the control port, with the bench clip as the video.
 * Runs on an emulator ({@code ./gradlew connectedAndroidTest}); the decoder there is a software one, which is enough
 * here: these tests are about the screen's lifecycle, not about latency.
 */
@RunWith(AndroidJUnit4.class)
public class MirrorStartTest {
    private Instrumentation instrumentation;
    private Context context;
    private TestSender sender;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        // As on a TV after installation (docs/install.md): the service may bring up the picture from the background.
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        wake();
        LuchService.start(context);
        sender = TestSender.connect(10_000);
        sender.hello("mirror");
        // The first hello measures the decoders (started just after the welcome); a session would compete with it.
        waitFor(() -> Bench.cached(context) != null && !Bench.running(), 60_000, "decoder bench did not finish");
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) sender.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MirrorSession.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        wake();
        shell("input keyevent KEYCODE_HOME");
        // Before Android 10 Home holds back activity starts from the background for 5 s: the next test's screen would
        // come up seconds late (the receiver asks again each second), after its few seconds of video.
        if (Build.VERSION.SDK_INT < 29) SystemClock.sleep(5_000);
    }

    /** Issue #1: with the screen asleep the picture used to close at once and the sender got "no decoder". */
    @Test
    public void startWithTheScreenAsleepWakesItAndShowsThePicture() throws Exception {
        sleepScreen();

        int port = sender.start();
        // Streams for up to 8 s and stops at the first second with frames shown: waking a phone and showing the
        // picture over its lock screen took more than 4 s now and then on the emulator, late in a long run.
        JSONObject stats = null;
        long until = SystemClock.uptimeMillis() + 8_000;
        while (stats == null && SystemClock.uptimeMillis() < until) {
            sender.stream(port, 1_000);
            for (JSONObject m : sender.drain()) {
                String t = m.getString("t");
                if ("error".equals(t) || "stop".equals(t)) fail("receiver gave up: " + m);
                if ("stats".equals(t) && m.optInt("fps") > 0) stats = m;
            }
        }
        assertNotNull("no frames shown", stats);
        assertTrue("screen still asleep", Compat.service(context, PowerManager.class).isInteractive());
    }

    /**
     * Home before the first picture: on Android 8+ the session goes on without the screen (muted, a stand-in surface)
     * until the screen comes back or 15 minutes pass; before 8 it ends, saying the screen closed, not the decoder.
     */
    @Test
    public void homeBeforeThePictureKeepsTheSessionOrSaysTheScreenClosed() throws Exception {
        int port = sender.start();
        waitFor(() -> MirrorActivity.isShown(), 10_000, "mirror screen did not open");
        shell("input keyevent KEYCODE_HOME");
        sender.stream(port, 3_000); // a stopped screen has a second to come back before the session counts as closed

        JSONObject stop = null;
        for (JSONObject m : sender.drain()) {
            String t = m.getString("t");
            if ("error".equals(t)) fail("expected no error, got " + m);
            if ("stop".equals(t)) stop = m;
        }
        if (MirrorSession.canStayAway()) {
            assertNull("the session goes on away from the screen: " + stop, stop);
            MirrorSession s = MirrorSession.current;
            assertNotNull("session still there", s);
            assertTrue("and knows it is away", s.isAway());
        } else {
            assertNotNull("no stop from the receiver", stop);
            assertEquals("receiver", stop.optString("by"));
            assertEquals("screen_closed", stop.optString("reason"));
        }
    }

    /** A stray Back only warns; a second one ends the session at once, without the grace a stopped screen gets. */
    @Test
    public void aSecondBackEndsTheSessionAtOnce() throws Exception {
        int port = sender.start();
        waitFor(() -> MirrorActivity.isShown(), 10_000, "mirror screen did not open");
        sender.stream(port, 1_000);
        shell("input keyevent KEYCODE_BACK");
        SystemClock.sleep(1_000);
        for (JSONObject m : sender.drain()) assertFalse("one Back stops nothing", "stop".equals(m.getString("t")));
        assertTrue("the screen stays", MirrorActivity.isShown());
        assertNotNull("and the session", MirrorSession.current);
        shell("input keyevent KEYCODE_BACK");
        JSONObject stop = null;
        long until = SystemClock.uptimeMillis() + 500;
        while (stop == null && SystemClock.uptimeMillis() < until) {
            for (JSONObject m : sender.drain()) if ("stop".equals(m.getString("t"))) stop = m;
            SystemClock.sleep(20);
        }
        assertNotNull("no stop within half a second of the second Back", stop);
        assertEquals("back", stop.optString("reason"));
    }

    /**
     * A sender stops and starts again at once (to show another way, say): the first session's screen, stopping
     * after the second has begun, must not end the second.
     */
    @Test
    public void aSessionStartedRightAfterAStopSurvivesTheOldScreen() throws Exception {
        int port = sender.start();
        waitFor(MirrorActivity::isShown, 10_000, "mirror screen did not open");
        sender.stream(port, 1_500);
        sender.drain();
        sender.send(new JSONObject().put("t", "stop"));
        port = sender.start();
        sender.stream(port, 3_000);
        for (JSONObject m : sender.drain()) assertFalse("the new session was ended: " + m, "stop".equals(m.getString("t")));
        assertNotNull("the new session", MirrorSession.current);
        assertTrue("and its screen", MirrorActivity.isShown());
    }

    /**
     * LUCH-BF, AQ, 8H, 8T, 8B: every new surface (the screen off and on, a visit to the launcher, a turn) counted as a
     * decoder failure, and the sixth ended the session with "decoder keeps failing: new surface". A new surface is no
     * failure: eight in a row and the session goes on, with pictures.
     */
    @Test
    public void newSurfacesAreNotDecoderFailures() throws Exception {
        int port = sender.start();
        waitFor(MirrorActivity::isShown, 10_000, "mirror screen did not open");
        sender.stream(port, 1_500);
        MirrorSession session = MirrorSession.current;
        assertNotNull(session);
        PowerManager pm = Compat.service(context, PowerManager.class);
        for (int i = 0; i < 8; i++) {
            shell("input keyevent KEYCODE_SLEEP");
            sender.stream(port, 1_000);
            assertFalse("screen did not go to sleep", pm.isInteractive());
            shell("input keyevent KEYCODE_WAKEUP");
            shell("wm dismiss-keyguard");
            sender.stream(port, 1_500);
            for (JSONObject m : sender.drain()) {
                String t = m.getString("t");
                if ("error".equals(t) || "stop".equals(t)) fail("the session ended after " + (i + 1) + " new surfaces: " + m);
            }
        }
        assertTrue("the surfaces were new: " + session.newSurfaces(), session.newSurfaces() >= 6);
        org.junit.Assert.assertSame("the same session", session, MirrorSession.current);
        boolean frames = false;
        for (int i = 0; i < 4 && !frames; i++) {
            sender.stream(port, 1_000);
            for (JSONObject m : sender.drain()) if ("stats".equals(m.optString("t")) && m.optInt("fps") > 0) frames = true;
        }
        assertTrue("pictures after them", frames);
    }

    @Test
    public void replacingSessionKeepsTheSameScreenAndShowsFrames() throws Exception {
        int port = sender.start();
        waitFor(MirrorActivity::isShown, 10_000, "mirror screen did not open");
        sender.stream(port, 1_500);
        java.lang.reflect.Field field = MirrorActivity.class.getDeclaredField("shown");
        field.setAccessible(true);
        Object screen = field.get(null);
        assertNotNull(screen);
        MirrorSession previous = MirrorSession.current;
        sender.drain();
        String other = sender.codec.equals("video/hevc") ? "video/avc" : "video/hevc";
        JSONObject measured = Bench.cached(context);
        JSONObject candidate = measured == null ? null : measured.optJSONObject(other);
        if (candidate == null || !candidate.has("ms") || candidate.has("error")) other = sender.codec;
        port = sender.startCodec(other, null).getInt("video_port");
        sender.stream(port, 2_500);
        assertTrue("new session missing", MirrorSession.current != previous);
        org.junit.Assert.assertSame("screen recreated during restart", screen, field.get(null));
        boolean frames = false;
        for (JSONObject m : sender.drain()) {
            if ("error".equals(m.optString("t")) || "stop".equals(m.optString("t"))) fail("restart failed: " + m);
            if ("stats".equals(m.optString("t")) && m.optInt("fps") > 0) frames = true;
        }
        assertTrue("no frames after restart", frames);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------

    private void sleepScreen() throws IOException {
        PowerManager pm = Compat.service(context, PowerManager.class);
        shell("input keyevent KEYCODE_SLEEP");
        waitFor(() -> !pm.isInteractive(), 5_000, "screen did not go to sleep");
        SystemClock.sleep(1_000); // let the display finish turning off, as on a TV left alone
    }

    private void wake() throws IOException {
        PowerManager pm = Compat.service(context, PowerManager.class);
        shell("input keyevent KEYCODE_WAKEUP");
        waitFor(pm::isInteractive, 5_000, "screen did not wake up");
        shell("wm dismiss-keyguard");
    }

    private interface Check {
        boolean ok() throws Exception;
    }

    private static void waitFor(Check c, long ms, String what) {
        long until = SystemClock.uptimeMillis() + ms;
        try {
            while (!c.ok()) {
                if (SystemClock.uptimeMillis() > until) fail(what);
                SystemClock.sleep(50);
            }
        } catch (Exception e) {
            throw new AssertionError(what, e);
        }
    }

    private void shell(String cmd) throws IOException {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] b = new byte[1024];
            while (in.read(b) >= 0) {
                // wait for the command to finish
            }
        }
        pfd.close();
    }
}
