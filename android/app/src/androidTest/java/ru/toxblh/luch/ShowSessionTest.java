// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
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
 * Each show's media session (TvSession) as the system's controls, Google TV's "Now playing" and Assistant see it:
 * what it says, and its commands reaching the sender as the remote's would. The commands go through a
 * MediaController, as the system's media controls send them, and through {@code cmd media_session dispatch}, the
 * media key routed by the system to the session in front of the others.
 */
@RunWith(AndroidJUnit4.class)
public class ShowSessionTest {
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
        sender.hello("media");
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
        while ((MediaCast.current != null || PhotoSession.current != null || DocActivity.current != null)
                && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(100);
        }
        shell("input keyevent KEYCODE_HOME");
    }

    interface Check {
        boolean test(JSONObject m) throws Exception;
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

    /** The controller of the session up now, once its title is {@code title}. */
    private MediaController controller(String title) {
        MediaController[] c = new MediaController[1];
        waitFor(() -> {
            TvSession s = TvSession.last;
            if (s == null) return false;
            c[0] = new MediaController(context, s.token());
            MediaMetadata m = c[0].getMetadata();
            return m != null && title.equals(m.getString(MediaMetadata.METADATA_KEY_TITLE));
        }, 10_000, "a session titled " + title);
        return c[0];
    }

    private static Holds state(MediaController c, int state) {
        return () -> c.getPlaybackState() != null && c.getPlaybackState().getState() == state;
    }

    @Test
    public void aVideosSessionPlaysPausesSeeksAndAsksForTheNextEpisode() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip")
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4")).put("mime", "video/mp4")
                        .put("w", 480).put("h", 270).put("codec", "avc1.4d401e")))
                .put("nav", new JSONObject().put("show", "Show").put("season", 1).put("episode", 1)
                        .put("next", new JSONObject().put("season", 1).put("episode", 2))));
        until(m -> "media_state".equals(m.optString("t")) && "playing".equals(m.optString("state")), 15_000, "playing");
        MediaController c = controller("Test clip");
        waitFor(state(c, PlaybackState.STATE_PLAYING), 5_000, "playing in the session");
        MediaMetadata meta = c.getMetadata();
        assertEquals("Show · S1 E1", meta.getString(MediaMetadata.METADATA_KEY_ARTIST));
        assertTrue("the clip's length: " + meta.getLong(MediaMetadata.METADATA_KEY_DURATION),
                meta.getLong(MediaMetadata.METADATA_KEY_DURATION) > 10_000);
        long actions = c.getPlaybackState().getActions();
        assertTrue((actions & PlaybackState.ACTION_SEEK_TO) != 0);
        assertTrue((actions & PlaybackState.ACTION_SKIP_TO_NEXT) != 0);
        assertEquals(0, actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS);

        c.getTransportControls().pause();
        JSONObject paused = until(m -> "media_state".equals(m.optString("t")) && "paused".equals(m.optString("state")),
                5_000, "paused");
        assertEquals("the TV's own controls: by the receiver", "receiver", paused.getString("by"));
        waitFor(state(c, PlaybackState.STATE_PAUSED), 3_000, "paused in the session");

        // a media key the system routes to the session in front (as from a remote while another app is up)
        shell("cmd media_session dispatch play-pause");   // a toggle (onMediaButtonEvent)
        until(m -> "media_state".equals(m.optString("t")) && "playing".equals(m.optString("state")), 5_000,
                "playing again by the dispatched key");

        c.getTransportControls().seekTo(6_000);   // "rewind 30 seconds" is a seek to where it was less 30
        JSONObject sought = until(m -> "media_state".equals(m.optString("t")) && Math.abs(m.optDouble("pos") - 6) < 1.5,
                5_000, "at 6 s");
        assertNotNull(sought);

        c.getTransportControls().skipToNext();
        JSONObject go = until(m -> "media_go".equals(m.optString("t")), 5_000, "media_go");
        assertEquals("next", go.getString("to"));
        sender.send(new JSONObject().put("t", "error").put("code", "nav_failed").put("for", "media_go"));

        c.getTransportControls().stop();
        JSONObject stop = until(m -> "stop".equals(m.optString("t")), 5_000, "stop");
        assertEquals("receiver", stop.getString("by"));
        waitFor(() -> MediaCast.current == null, 3_000, "the show ended");
    }

    /** Assistant's "play", "skip forward", "rewind" and "previous" (Google TV sends them as the session's commands). */
    @Test
    public void aVideosSessionPlaysSkipsBothWaysAndAsksForThePreviousEpisode() throws Exception {
        sender.send(new JSONObject().put("t", "media").put("via", "sender").put("title", "Test clip").put("paused", true)
                .put("start", 7)
                .put("src", new JSONArray().put(new JSONObject().put("url", http.url("clip.mp4")).put("mime", "video/mp4")
                        .put("w", 480).put("h", 270).put("codec", "avc1.4d401e")))
                .put("nav", new JSONObject().put("season", 1).put("episode", 2)
                        .put("prev", new JSONObject().put("season", 1).put("episode", 1))));
        until(m -> "media_state".equals(m.optString("t")) && "paused".equals(m.optString("state")), 15_000, "paused");
        MediaController c = controller("Test clip");
        waitFor(state(c, PlaybackState.STATE_PAUSED), 5_000, "paused in the session");
        long actions = c.getPlaybackState().getActions();
        for (long a : new long[]{PlaybackState.ACTION_PLAY, PlaybackState.ACTION_PAUSE, PlaybackState.ACTION_STOP,
                PlaybackState.ACTION_FAST_FORWARD, PlaybackState.ACTION_REWIND, PlaybackState.ACTION_SKIP_TO_PREVIOUS}) {
            assertTrue("action " + a + " in " + actions, (actions & a) != 0);
        }
        assertEquals("no next episode", 0, actions & PlaybackState.ACTION_SKIP_TO_NEXT);

        c.getTransportControls().play();
        until(m -> "media_state".equals(m.optString("t")) && "playing".equals(m.optString("state")), 5_000,
                "playing by the session's play");
        c.getTransportControls().pause();
        JSONObject at = until(m -> "media_state".equals(m.optString("t")) && "paused".equals(m.optString("state")),
                5_000, "paused again");
        double pos = at.getDouble("pos");
        c.getTransportControls().rewind();
        final double back = pos;
        JSONObject rewound = until(m -> "media_state".equals(m.optString("t")) && m.optDouble("pos") < back - 4,
                5_000, "rewound");
        final double from = rewound.getDouble("pos");
        c.getTransportControls().fastForward();
        until(m -> "media_state".equals(m.optString("t")) && m.optDouble("pos") > from + 5, 5_000, "skipped forward");

        c.getTransportControls().skipToPrevious();
        JSONObject go = until(m -> "media_go".equals(m.optString("t")), 5_000, "media_go");
        assertEquals("prev", go.getString("to"));
        sender.send(new JSONObject().put("t", "error").put("code", "nav_failed").put("for", "media_go"));
        c.getTransportControls().stop();
        until(m -> "stop".equals(m.optString("t")), 5_000, "stop");
    }

    @Test
    public void photosTurnByTheSession() throws Exception {
        JSONArray items = new JSONArray();
        for (int i = 0; i < 3; i++) {
            items.put(new JSONObject().put("url", http.url("photo50.jpg")).put("mime", "image/jpeg")
                    .put("name", "IMG_" + i + ".jpg"));
        }
        sender.send(new JSONObject().put("t", "photo").put("index", 0).put("items", items));
        until(m -> "photo_ready".equals(m.optString("t")), 10_000, "photo_ready");
        MediaController c = controller("IMG_0.jpg");
        long actions = c.getPlaybackState().getActions();
        assertEquals(0, actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS);
        assertTrue((actions & PlaybackState.ACTION_SKIP_TO_NEXT) != 0);
        c.getTransportControls().skipToNext();
        until(m -> "photo_index".equals(m.optString("t")) && m.optInt("index") == 1, 5_000, "photo 2");
        controller("IMG_1.jpg");
        assertTrue((c.getPlaybackState().getActions() & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0);
        c.getTransportControls().skipToPrevious();
        until(m -> "photo_index".equals(m.optString("t")) && m.optInt("index") == 0, 5_000, "photo 1 again");
        c.getTransportControls().stop();
        JSONObject stop = until(m -> "stop".equals(m.optString("t")), 5_000, "stop");
        assertEquals("receiver", stop.getString("by"));
    }

    @Test
    public void pagesTurnByTheSession() throws Exception {
        sender.send(new JSONObject().put("t", "doc").put("url", http.url("three.pdf")).put("mime", "application/pdf")
                .put("name", "Three.pdf").put("page", 0));
        until(m -> "doc_ready".equals(m.optString("t")), 10_000, "doc_ready");
        MediaController c = controller("Three.pdf");
        waitFor(() -> {
            String a = c.getMetadata() == null ? null : c.getMetadata().getString(MediaMetadata.METADATA_KEY_ARTIST);
            return a != null && a.contains("1") && a.contains("3");   // "Page 1 of 3" in the app's language
        }, 5_000, "page 1 of 3");
        c.getTransportControls().skipToNext();
        until(m -> "doc_page".equals(m.optString("t")) && m.optInt("page") == 1, 5_000, "page 2");
        c.getTransportControls().stop();
        until(m -> "stop".equals(m.optString("t")), 5_000, "stop");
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
