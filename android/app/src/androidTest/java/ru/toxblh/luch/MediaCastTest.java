// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.TextureView;
import android.view.ViewGroup;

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
 * Media (PROTOCOL.md section 4b) as a sender plays it: a 12 s clip with two sound tracks and WebVTT subtitles, served
 * over HTTP on loopback, so the sender's address is 127.0.0.1 and the "only from the sender" rule holds. Its picture
 * is H.264 Constrained Baseline: the Android 5.0 emulator's software decoder takes no other profile.
 */
@RunWith(AndroidJUnit4.class)
public class MediaCastTest {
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
        LuchService.start(context);
        http = new TestHttp(instrumentation.getContext().getAssets());
        sender = TestSender.connect(10_000);
        JSONObject welcome = sender.hello("media");
        assertTrue("media in modes: " + welcome, welcome.getJSONArray("modes").toString().contains("media"));
        long until = SystemClock.uptimeMillis() + 60_000;
        while ((Bench.cached(context) == null || Bench.running()) && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) sender.close();
        if (http != null) http.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MediaCast.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        shell("input keyevent KEYCODE_HOME");
    }

    private JSONObject media() throws Exception {
        return new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip")
                .put("src", new JSONArray()
                        .put(new JSONObject().put("url", http.url("huge.mp4")).put("mime", "video/mp4")
                                .put("w", 15360).put("h", 8640).put("codec", "hevc"))
                        .put(new JSONObject().put("url", http.url("clip.mp4")).put("mime", "video/mp4")
                                .put("w", 480).put("h", 270).put("codec", "avc1.4d401e")))
                .put("subs", new JSONArray().put(new JSONObject().put("id", "en").put("url", http.url("en.vtt"))
                        .put("mime", "text/vtt").put("lang", "en").put("label", "English")));
    }

    interface Check {
        boolean test(JSONObject m) throws Exception;
    }

    /** The next message that matches, skipping the rest; fails after {@code ms}. */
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

    private JSONObject state(Check p, String what) throws Exception {
        return until(m -> m.optString("t").equals("media_state") && p.test(m), 15_000, what);
    }

    /** The state of the last {@link #sample}. */
    private String lastState;

    /** {uptime ms, position s} right now. */
    private double[] sample() throws Exception {
        sender.drain(); // older reports still queued would give an old position
        cmd(new JSONObject().put("do", "state"));
        JSONObject m = state(x -> true, "state");
        lastState = m.optString("state");
        return new double[]{SystemClock.uptimeMillis(), m.getDouble("pos")};
    }

    /** A {@link #sample} once the player plays (not loading) past {@code from} s; fails after {@code ms}. */
    private double[] moving(double from, long ms) throws Exception {
        long end = SystemClock.uptimeMillis() + ms;
        while (true) {
            double[] s = sample();
            if ("playing".equals(lastState) && s[1] > from + 0.05) return s;
            if (SystemClock.uptimeMillis() > end) {
                throw new AssertionError("not playing past " + from + " s: " + lastState + " at " + s[1]);
            }
            SystemClock.sleep(100);
        }
    }

    private void cmd(JSONObject c) throws Exception {
        sender.send(c.put("t", "media_cmd"));
    }

    @Test
    public void aLinkOffTheSenderIsRefused() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender")
                .put("src", new JSONArray().put(new JSONObject().put("url", "http://192.0.2.1/x.mp4"))));
        JSONObject e = until(m -> m.optString("t").equals("error"), 5_000, "error");
        assertEquals("bad_link", e.getString("code"));
        assertNull(MediaCast.current);
    }

    @Test
    public void nothingPlayableIsSaid() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender").put("src", new JSONArray()
                .put(new JSONObject().put("url", http.url("x.flv")).put("mime", "video/x-flv"))));
        JSONObject e = until(m -> m.optString("t").equals("error"), 5_000, "error");
        assertEquals("media_failed", e.getString("code"));
    }

    @Test
    public void playsAndFollowsTheSender() throws Exception {
        sender.send(media());
        until(m -> m.optString("t").equals("media_ready"), 5_000, "media_ready");
        state(m -> m.optString("state").equals("loading"), "loading said at once");
        JSONObject playing = state(m -> m.optString("state").equals("playing"), "playing");
        assertEquals("the source that fits the screen", 480, playing.optInt("w", 480));
        assertFalse(http.requests.contains("huge.mp4"));
        JSONObject listed = state(m -> m.getJSONObject("tracks").getJSONArray("sub").length() > 0, "subtitles listed");
        assertEquals(2, listed.getJSONObject("tracks").getJSONArray("audio").length());
        assertEquals("en", listed.getJSONObject("tracks").getJSONArray("sub").getJSONObject(0).getString("id"));
        assertEquals(12.0, listed.getDouble("dur"), 0.5);
        assertTrue(listed.getJSONObject("sel").isNull("sub"));

        cmd(new JSONObject().put("do", "pause"));
        JSONObject paused = state(m -> m.optString("state").equals("paused"), "paused");
        assertEquals("sender", paused.getString("by"));

        cmd(new JSONObject().put("do", "seek").put("pos", 8));
        state(m -> Math.abs(m.getDouble("pos") - 8) < 1.2, "at 8 s");
        // Range on seeking is checked by tools/testmedia.py with a 30 s clip: this one is small enough to be cached whole.

        cmd(new JSONObject().put("do", "rate").put("rate", 1.5));
        cmd(new JSONObject().put("do", "seek").put("pos", 1));
        cmd(new JSONObject().put("do", "play"));
        JSONObject fast = state(m -> m.optString("state").equals("playing") && Math.abs(m.getDouble("rate") - 1.5) < 0.01,
                "playing at 1.5x");
        // "playing" is said as play is pressed, before the seek to 1 s has its data: on a slow emulator the position
        // then stood at 1 s well past a fixed second's wait, and the speed came out low (1.32x). Measured from a
        // moment the position is past the seek and moving, the player no longer loading.
        double[] first = moving(1, 10_000);
        SystemClock.sleep(4000);
        double[] second = sample();
        assertEquals("still playing, not loading again", "playing", lastState);
        double speed = (second[1] - first[1]) / ((second[0] - first[0]) / 1000.0);
        assertTrue("runs at about 1.5x: " + speed, speed > 1.35 && speed < 1.65);

        cmd(new JSONObject().put("do", "sub").put("id", "en"));
        state(m -> "en".equals(m.getJSONObject("sel").optString("sub")), "subtitles on");
        String other = listed.getJSONObject("tracks").getJSONArray("audio").getJSONObject(1).getString("id");
        cmd(new JSONObject().put("do", "audio").put("id", other));
        state(m -> other.equals(m.getJSONObject("sel").optString("audio")), "second sound track");
        cmd(new JSONObject().put("do", "sub").put("id", JSONObject.NULL));
        state(m -> m.getJSONObject("sel").isNull("sub"), "subtitles off");

        sender.send(new JSONObject().put("t", "stop"));
        waitFor(() -> MediaCast.current == null, 3_000, "the player closed");
    }

    /**
     * What Android's MediaPlayer could not play: DASH, and HLS in fragmented MP4 with its sound tracks as separate
     * renditions (made from the clip with ffmpeg; see the assets' folders).
     */
    @Test
    public void dashAndFragmentedHlsWithSeparateSoundPlay() throws Exception {
        String[][] kinds = {{"dash/clip.mpd", "application/dash+xml"}, {"cmaf/master.m3u8", "application/vnd.apple.mpegurl"}};
        for (String[] k : kinds) {
            sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", k[0])
                    .put("src", new JSONArray().put(new JSONObject().put("url", http.url(k[0])).put("mime", k[1]))));
            until(m -> m.optString("t").equals("media_ready"), 5_000, "media_ready for " + k[0]);
            JSONObject s = state(m -> "error".equals(m.optString("state"))
                    || "playing".equals(m.optString("state")) && m.optDouble("pos", 0) > 1, "playing " + k[0]);
            assertEquals(s.toString(), "playing", s.getString("state"));
            assertEquals(s.toString(), 2, s.getJSONObject("tracks").getJSONArray("audio").length());
            assertEquals(12.0, s.getDouble("dur"), 0.6);
        }
    }

    /** A live HLS playlist of the clip's own pieces over and over, {@code first} the oldest still there. */
    private void live(long first) {
        StringBuilder b = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:")
                .append(first).append("\n#EXT-X-DISCONTINUITY-SEQUENCE:").append(first).append('\n');
        for (long n = first; n < first + 6; n++) {
            b.append("#EXT-X-DISCONTINUITY\n#EXT-X-MAP:URI=\"init_0.mp4\"\n#EXTINF:4.0,\nseg_0_").append(n % 3)
                    .append(".m4s?").append(n).append('\n');
        }
        http.put("cmaf/live.m3u8", b.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** The stream moves on past all this TV has of it (LUCH-EL): the show goes on from the live edge. */
    @Test
    public void aLiveStreamThatMovedOnIsPlayedFromItsEdge() throws Exception {
        java.util.concurrent.atomic.AtomicLong ahead = new java.util.concurrent.atomic.AtomicLong(30);
        long from = SystemClock.uptimeMillis();
        live(30);
        Thread moves = new Thread(() -> {
            try {
                while (true) {
                    live(ahead.get() + (SystemClock.uptimeMillis() - from) / 4_000);
                    Thread.sleep(500);
                }
            } catch (InterruptedException over) {
                // the test is over
            }
        });
        moves.start();
        try {
            sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Live")
                    .put("src", new JSONArray().put(new JSONObject().put("url", http.url("cmaf/live.m3u8"))
                            .put("mime", "application/vnd.apple.mpegurl"))));
            JSONObject s = state(m -> !"loading".equals(m.optString("state")), "live plays");
            assertEquals(s.toString(), "playing", s.getString("state"));
            ahead.set(3_000);
            long end = SystemClock.uptimeMillis() + 40_000;
            while (http.requests.stream().noneMatch(r -> r.matches("cmaf/seg_0_\\d\\.m4s\\?30\\d\\d"))) {
                for (JSONObject m : sender.drain()) assertFalse(m.toString(), "error".equals(m.optString("state")));
                assertTrue("never asked for the new pieces", SystemClock.uptimeMillis() < end);
                SystemClock.sleep(200);
            }
            SystemClock.sleep(4_000);   // past the moment a failed show's screen would have closed
            for (JSONObject m : sender.drain()) {
                assertFalse(m.toString(), "error".equals(m.optString("state")) || m.optString("t").equals("stop"));
            }
            cmd(new JSONObject().put("do", "state"));
            assertEquals("playing", state(m -> true, "state after").optString("state"));
        } finally {
            moves.interrupt();
        }
    }

    @Test
    public void theRemoteTogglesAndBackStops() throws Exception {
        sender.send(media());
        state(m -> m.optString("state").equals("playing"), "playing");
        SystemClock.sleep(800);
        shell("input keyevent KEYCODE_DPAD_CENTER");
        JSONObject paused = state(m -> m.optString("state").equals("paused"), "paused by OK");
        assertEquals("receiver", paused.getString("by"));
        shell("input keyevent KEYCODE_MEDIA_PLAY_PAUSE");
        state(m -> m.optString("state").equals("playing"), "playing again");
        double before = paused.getDouble("pos");
        shell("input keyevent KEYCODE_DPAD_RIGHT");
        state(m -> m.getDouble("pos") >= before + 8, "10 s on");
        shell("input keyevent KEYCODE_BACK");
        shell("input keyevent KEYCODE_BACK"); // the first only warns (BackGuard)
        JSONObject stop = until(m -> m.optString("t").equals("stop"), 5_000, "stop");
        assertEquals("back", stop.getString("reason"));
        assertNull(MediaCast.current);
    }

    /** Another quality of the same video from the same sender: no stop, the new one plays from where it is asked. */
    /** Down opens the buttons with speed chosen: OK, one down, OK is the next speed up. */
    @Test
    public void downOpensTheButtonsOnSpeed() throws Exception {
        sender.send(media());
        state(m -> m.optString("state").equals("playing"), "playing");
        shell("input keyevent KEYCODE_DPAD_DOWN");
        waitFor(() -> MediaActivity.shown != null && MediaActivity.shown.focusedButton() != null, 3_000, "the buttons");
        assertTrue(MediaActivity.shown.focusedButton(), MediaActivity.shown.focusedButton().startsWith("Speed"));
        shell("input keyevent KEYCODE_DPAD_CENTER");
        SystemClock.sleep(500);
        shell("input keyevent KEYCODE_DPAD_DOWN");
        shell("input keyevent KEYCODE_DPAD_CENTER");
        state(m -> Math.abs(m.optDouble("rate") - 1.25) < 0.01, "1.25x after down, OK, down, OK");
    }

    /** Two qualities: the button left of speed lists them; the other one plays on from about where it was. */
    @Test
    public void qualityIsPickedOnTheTv() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Two qualities")
                .put("src", new JSONArray()
                        .put(new JSONObject().put("url", http.url("clip.mp4?q=720")).put("mime", "video/mp4")
                                .put("w", 1280).put("h", 720))
                        .put(new JSONObject().put("url", http.url("clip.mp4?q=360")).put("mime", "video/mp4")
                                .put("w", 640).put("h", 360))));
        state(m -> m.optString("state").equals("playing") && m.getDouble("pos") > 1, "playing a while");
        assertTrue("the bigger one first", http.requests.contains("clip.mp4?q=720"));
        shell("input keyevent KEYCODE_DPAD_DOWN");
        waitFor(() -> MediaActivity.shown != null && MediaActivity.shown.focusedButton() != null, 3_000, "the buttons");
        shell("input keyevent KEYCODE_DPAD_LEFT");
        SystemClock.sleep(300);
        assertEquals("Quality  ·  720p", MediaActivity.shown.focusedButton());
        double before = sample()[1];
        shell("input keyevent KEYCODE_DPAD_CENTER");
        SystemClock.sleep(500);
        shell("input keyevent KEYCODE_DPAD_DOWN");
        shell("input keyevent KEYCODE_DPAD_CENTER");
        waitFor(() -> http.requests.contains("clip.mp4?q=360"), 5_000, "the other quality fetched");
        JSONObject again = state(m -> m.optString("state").equals("playing"), "playing again");
        assertTrue("from where it was, not the start: " + again.getDouble("pos") + " vs " + before,
                again.getDouble("pos") >= before - 1);
        assertNotNull("still the same cast", MediaCast.current);
    }

    @Test
    public void theSameSenderSwitchesQualityWithoutAStop() throws Exception {
        sender.send(media());
        state(m -> m.optString("state").equals("playing"), "playing");
        sender.send(media().put("start", 6));
        until(m -> m.optString("t").equals("media_ready"), 5_000, "media_ready again");
        JSONObject again = state(m -> m.optString("state").equals("playing") && m.getDouble("pos") >= 5.5, "playing from 6 s");
        assertTrue(again.toString(), again.getDouble("pos") < 9);
        for (JSONObject m : sender.drain()) {
            assertTrue("no stop for a switch: " + m, !m.optString("t").equals("stop"));
        }
    }

    @Test
    public void theEndIsSaid() throws Exception {
        sender.send(media().put("start", 10.5));
        state(m -> m.optString("state").equals("playing"), "playing");
        state(m -> m.optString("state").equals("ended"), "ended");
        JSONObject stop = until(m -> m.optString("t").equals("stop"), 5_000, "stop");
        assertEquals("ended", stop.getString("reason"));
    }

    /** Down twice reaches "Next episode", OK asks for it; nav_failed lets the video play on. */
    @Test
    public void theEpisodesRowAsksForTheNext() throws Exception {
        sender.send(media().put("nav", new JSONObject().put("season", 1).put("episode", 1)
                .put("prev", JSONObject.NULL).put("next", new JSONObject().put("season", 1).put("episode", 2).put("title", "Two"))));
        state(m -> m.optString("state").equals("playing"), "playing");
        shell("input keyevent KEYCODE_DPAD_DOWN");
        waitFor(() -> MediaActivity.shown != null && MediaActivity.shown.focusedButton() != null, 3_000, "the buttons");
        shell("input keyevent KEYCODE_DPAD_DOWN");
        SystemClock.sleep(300);
        assertEquals("Next episode · S1 E2 · Two ▶", MediaActivity.shown.focusedButton());
        shell("input keyevent KEYCODE_DPAD_CENTER");
        JSONObject go = until(m -> m.optString("t").equals("media_go"), 5_000, "media_go");
        assertEquals("next", go.getString("to"));
        sender.send(new JSONObject().put("t", "error").put("code", "nav_failed").put("for", "media_go"));
        SystemClock.sleep(1000);
        assertNotNull("plays on", MediaCast.current);
        sender.send(new JSONObject().put("t", "media_nav").put("nav", JSONObject.NULL));
        waitFor(() -> MediaCast.current != null && MediaCast.current.nav == null, 3_000, "the offer taken away");
    }

    /** With a next episode the end asks for it instead of stopping; nav_failed then ends it as before. */
    @Test
    public void theEndAsksForTheNextEpisode() throws Exception {
        sender.send(media().put("start", 10.5).put("nav", new JSONObject().put("next", new JSONObject().put("episode", 2))));
        state(m -> m.optString("state").equals("playing"), "playing");
        JSONObject go = until(m -> m.optString("t").equals("media_go") || m.optString("t").equals("stop"), 15_000, "media_go");
        assertEquals("media_go, not stop: " + go, "media_go", go.optString("t"));
        sender.send(new JSONObject().put("t", "error").put("code", "nav_failed").put("for", "media_go"));
        JSONObject stop = until(m -> m.optString("t").equals("stop"), 8_000, "stop");
        assertEquals("ended", stop.getString("reason"));
    }

    /**
     * A sender that tries the link another way right after the TV failed it (the browser extension: direct, then
     * relayed) gets the second cast played on, not closed with the first one's error screen a moment later.
     */
    @Test
    public void aCastRightAfterAFailurePlaysOn() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Gone")
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("gone.mp4")).put("mime", "video/mp4"))));
        JSONObject failed = state(m -> m.optString("state").equals("error"), "the first one fails");
        assertTrue(failed.toString(), failed.optString("detail").contains("HTTP 404"));
        sender.send(media());
        state(m -> m.optString("state").equals("playing"), "the second one plays");
        // past the moment the failed one's screen would have closed
        SystemClock.sleep(4_000);
        for (JSONObject m : sender.drain()) {
            assertFalse("no stop: " + m, m.optString("t").equals("stop"));
        }
        assertNotNull(MediaCast.current);
        cmd(new JSONObject().put("do", "state"));
        assertEquals("playing", state(m -> true, "state after").optString("state"));
    }

    @Test
    public void aSenderThatGoesTakesItsVideoAlong() throws Exception {
        sender.send(media());
        state(m -> m.optString("state").equals("playing"), "playing");
        assertNotNull(MediaCast.current);
        sender.close();
        sender = null;
        waitFor(() -> MediaCast.current == null, 5_000, "closed with the connection");
    }

    @Test
    public void aSecondMediaReplacesTheFirst() throws Exception {
        sender.send(media());
        state(m -> m.optString("state").equals("playing"), "playing");
        TestSender other = TestSender.connect(5_000);
        try {
            other.hello("media");
            other.send(media());
            JSONObject r = other.next(5_000);
            // A second media replaces the first: the first sender is told.
            assertEquals("media_ready", r.getString("t"));
            JSONObject stop = until(m -> m.optString("t").equals("stop"), 5_000, "replaced");
            assertEquals("replaced", stop.getString("reason"));
        } finally {
            other.close();
        }
    }

    /**
     * A phone films upright lying down and marks the file to be turned (here by 90 degrees: red on the left becomes red
     * on top). Whether a TV's video layer follows the mark is up to the TV (Amlogic: MIBOX4 does not), so the picture
     * has to come from the app's own renderer; an ordinary video after it goes back to the video layer.
     */
    @Test
    public void aTurnedVideoStandsUpright() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Turned").put("src",
                new JSONArray().put(new JSONObject().put("url", http.url("turned.mp4")).put("mime", "video/mp4"))));
        moving(0, 15_000);
        waitFor(() -> picture() != null, 5_000, "a turned video is drawn by the app");
        Bitmap b = picture();
        assertTrue("upright: " + b.getWidth() + "x" + b.getHeight(), b.getHeight() > b.getWidth());
        int top = b.getPixel(b.getWidth() / 2, b.getHeight() / 4);
        int bottom = b.getPixel(b.getWidth() / 2, b.getHeight() * 3 / 4);
        assertTrue("red on top: " + Integer.toHexString(top), Color.red(top) > 150 && Color.blue(top) < 100);
        assertTrue("blue below: " + Integer.toHexString(bottom), Color.blue(bottom) > 150 && Color.red(bottom) < 100);

        sender.send(media());
        state(m -> "Test clip".equals(MediaCast.current == null ? null : MediaCast.current.title)
                && m.optString("state").equals("playing"), "the ordinary video");
        waitFor(() -> texture() == null, 5_000, "an ordinary video is on the video layer");
    }

    /** What the player's TextureView shows, null without one or before its first picture. */
    private Bitmap picture() {
        Bitmap[] out = new Bitmap[1];
        instrumentation.runOnMainSync(() -> {
            TextureView v = texture();
            if (v != null && v.isAvailable()) out[0] = v.getBitmap();
        });
        return out[0] == null || Color.alpha(out[0].getPixel(out[0].getWidth() / 2, out[0].getHeight() / 4)) == 0
                ? null : out[0];
    }

    private static TextureView texture() {
        MediaActivity a = MediaActivity.shown;
        if (a == null) return null;
        ViewGroup root = (ViewGroup) ((ViewGroup) a.findViewById(android.R.id.content)).getChildAt(0);
        for (int i = 0; i < root.getChildCount(); i++) {
            if (root.getChildAt(i) instanceof TextureView) return (TextureView) root.getChildAt(i);
        }
        return null;
    }

    /** java.util.function only exists from Android 7: a test class naming it does not even load before that. */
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
