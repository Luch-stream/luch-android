// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * Raw PCM sound (PROTOCOL.md 4, audio/pcm) on a device: listed in the welcome, played straight into the track in a
 * mirroring session and in sound only, a lost frame stood in for; a format the receiver does not play is refused.
 * Silent: the sound is digital silence. Groups and calibration sweeps in PCM: SyncTest, ProbeTest.
 */
@RunWith(AndroidJUnit4.class)
public class PcmAudioTest {
    private Context context;
    private TestSender sender;

    @Before
    public void setUp() throws Exception {
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        LuchService.start(context);
        sender = TestSender.connect(10_000);
        // The clip sent is the bench's best: before it is done a cold 5.0 emulator gets H.264 High, which it cannot
        // decode, and a session without pictures sends no stats.
        long until = SystemClock.uptimeMillis() + 60_000;
        while ((Bench.cached(context) == null || Bench.running()) && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
    }

    @After
    public void tearDown() {
        Caps.setPcmFirst(context, false);
        sender.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MirrorSession.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
    }

    private static JSONObject pcm() throws Exception {
        return new JSONObject().put("codec", "audio/pcm").put("rate", 48000).put("channels", 2).put("frame_ms", 5);
    }

    @Test
    public void theWelcomeListsPcmAfterOpusOrFirstWhenChosen() throws Exception {
        JSONArray audio = sender.hello("mirror").getJSONObject("hw").getJSONArray("audio");
        Log.i("LuchTest", "hw.audio " + audio);
        assertEquals(audio.toString(), "audio/opus", audio.getString(0));
        assertEquals(audio.toString(), "audio/pcm", audio.getString(1));
        sender.close();
        Caps.setPcmFirst(context, true);
        sender = TestSender.connect(10_000);
        audio = sender.hello("mirror").getJSONObject("hw").getJSONArray("audio");
        assertEquals(audio.toString(), "audio/pcm", audio.getString(0));
        assertEquals(audio.toString(), "audio/opus", audio.getString(1));
    }

    /** Four seconds of 5 ms frames: all but the first half second (dropped, as for Opus) reach the track. */
    @Test
    public void aMirroringSessionPlaysPcmStraightIntoTheTrack() throws Exception {
        sender.hello("mirror");
        JSONObject ready = sender.start(pcm());
        Thread a = sender.streamSound(ready.getInt("audio_port"), 4_000, TestSender.silentPcm(), 0);
        sender.stream(ready.getInt("video_port"), 4_000);
        a.join();
        MirrorSession s = MirrorSession.current;
        assertNotNull(s);
        assertTrue(s.audioPcm());
        long chunks = s.audioChunks();
        Log.i("LuchTest", "pcm chunks " + chunks);
        assertTrue("chunks " + chunks, chunks > (4_000 - 500) / 5 * 9 / 10);
        JSONObject last = lastStatsWithSound();
        Log.i("LuchTest", "pcm stats " + last);
        JSONObject out = last.getJSONObject("out");
        // From arrival to the ear: the track's 20 ms and the emulator's mixer, never less than nothing.
        double ms = out.getDouble("audio_ms");
        assertTrue(last.toString(), ms > 0 && ms < 250);
        assertTrue(last.toString(), out.getString("audio_src").matches("timestamp|head"));
        // Nothing lost; a frame the busy emulator let in after its time is stood in for too, but counted as late.
        JSONObject audio = last.getJSONObject("audio");
        assertEquals(last.toString(), 0, audio.getInt("plc") - audio.getInt("late"));
        assertTrue(last.toString(), audio.getInt("late") <= 3);
        assertEquals(last.toString(), 0, last.getInt("video_hold_ms"));
        TestSender.assumeSteadySoundClock();
    }

    /** One frame in 25 lost on the way: each is stood in for (a fade), counted in the stats. */
    @Test
    public void aLostPcmFrameIsStoodInFor() throws Exception {
        sender.hello("mirror");
        JSONObject ready = sender.start(pcm());
        Thread a = sender.streamSound(ready.getInt("audio_port"), 4_000, TestSender.silentPcm(), 25);
        sender.stream(ready.getInt("video_port"), 4_000);
        a.join();
        JSONObject last = lastStatsWithSound();
        int lostFrames = lost(last);
        Log.i("LuchTest", "pcm with losses " + last);
        // About 3.5 s / 125 ms = 28 after the first half second; the last stats line may be a second old.
        // A run of hundreds late is the 7.0 emulator's sound clock jumping under the playout: skipped there, as the
        // timing tests are; from Android 8.0 it fails.
        if (lostFrames < 15 || lostFrames > 30) TestSender.assumeSteadySoundClock();
        assertTrue(last.toString(), lostFrames >= 15 && lostFrames <= 30);
    }

    /** Opus, lost the same way: the decoded sound is stood in for too. */
    @Test
    public void aLostOpusFrameIsStoodInForToo() throws Exception {
        sender.hello("mirror");
        JSONObject ready = sender.start(new JSONObject().put("codec", "audio/opus").put("rate", 48000)
                .put("channels", 2).put("frame_ms", 5));
        sender.sendOpusHead(ready.getInt("audio_port"));
        Thread a = sender.streamSound(ready.getInt("audio_port"), 4_000, TestSender.silentOpus(), 25);
        sender.stream(ready.getInt("video_port"), 4_000);
        a.join();
        JSONObject last = lastStatsWithSound();
        assertFalse(MirrorSession.current.audioPcm());
        int lostFrames = lost(last);
        // A run of hundreds late is the 7.0 emulator's sound clock jumping under the playout: skipped there, as the
        // timing tests are; from Android 8.0 it fails.
        if (lostFrames < 15 || lostFrames > 30) TestSender.assumeSteadySoundClock();
        assertTrue(last.toString(), lostFrames >= 15 && lostFrames <= 30);
    }

    /** Sound only (PROTOCOL.md 4d) in PCM: no picture, the frames still reach the track. */
    @Test
    public void soundOnlyPlaysPcm() throws Exception {
        sender.hello("mirror", "audio");
        sender.mode = "audio";
        JSONObject ready = sender.start(pcm());
        sender.streamSound(ready.getInt("audio_port"), 3_000, TestSender.silentPcm(), 0).join();
        MirrorSession s = MirrorSession.current;
        assertNotNull(s);
        assertTrue(s.audioPcm());
        assertTrue("chunks " + s.audioChunks(), s.audioChunks() > (3_000 - 500) / 5 * 9 / 10);
    }

    /** A format the receiver does not play is refused as such, so that the sender can go on without the sound. */
    @Test
    public void aSoundFormatItDoesNotPlayIsRefused() throws Exception {
        sender.hello("mirror");
        sender.send(new JSONObject().put("t", "start").put("mode", "mirror")
                .put("video", new JSONObject().put("codec", "video/avc").put("width", 1280).put("height", 720)
                        .put("fps", 30))
                .put("audio", new JSONObject().put("codec", "audio/aac").put("rate", 48000).put("channels", 2)));
        JSONObject m = sender.next(5_000);
        assertEquals(m.toString(), "error", m.getString("t"));
        assertEquals(m.toString(), "codec", m.getString("code"));
        assertEquals(m.toString(), "audio/aac", m.getString("detail"));
        assertEquals(m.toString(), "start", m.getString("for"));
        assertEquals(null, MirrorSession.current);
    }

    /**
     * The frames lost on the way and stood in for: all stood in for (plc) less those that came after their time
     * (late), which the 7.0 emulator's jumping sound clock adds a few of, run to run.
     */
    private static int lost(JSONObject stats) throws Exception {
        JSONObject audio = stats.getJSONObject("audio");
        return audio.getInt("plc") - audio.getInt("late");
    }

    private JSONObject lastStatsWithSound() throws Exception {
        JSONObject last = null;
        for (JSONObject m : sender.drain()) {
            if ("stats".equals(m.optString("t")) && m.optJSONObject("out") != null
                    && m.getJSONObject("out").has("audio_ms")) last = m;
        }
        assertNotNull("no stats with the sound", last);
        return last;
    }
}
