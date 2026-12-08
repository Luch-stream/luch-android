// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.json.JSONObject;
import org.junit.Test;

/** What a playback really did (decoder, size, rate, drops), and when it says the criteria were too high. */
public class PlayFactsTest {
    private static PlayFacts vp9(float fps) {
        return new PlayFacts(PlayCapsTest.VP9, "c2.android.vp9.decoder", false, 3840, 2160, fps);
    }

    @Test
    public void tooShortToSayAnything() {
        PlayFacts f = vp9(30);
        f.update(10_000, 100, 200);
        assertEquals(PlayFacts.Outcome.NONE, f.outcome());
    }

    @Test
    public void aTenthDroppedIsTooMuch() {
        PlayFacts f = vp9(30);
        f.update(30_000, 720, 180);
        assertEquals(PlayFacts.Outcome.DROPS, f.outcome());
    }

    @Test
    public void aFewDropsSayNothingEitherWay() {
        PlayFacts f = vp9(30);
        f.update(30_000, 870, 30);   // 3.3 %
        assertEquals(PlayFacts.Outcome.NONE, f.outcome());
    }

    @Test
    public void aMinuteWithAlmostNoDropsIsSmooth() {
        PlayFacts f = vp9(30);
        f.update(60_000, 1795, 5);
        assertEquals(PlayFacts.Outcome.SMOOTH, f.outcome());
        f = vp9(30);
        f.update(30_000, 899, 1);    // too short to call smooth
        assertEquals(PlayFacts.Outcome.NONE, f.outcome());
    }

    @Test
    public void anUnknownRateIsCountedFromTheFrames() {
        PlayFacts f = vp9(-1);
        f.update(60_000, 1430, 10);
        assertEquals(24, f.fps(), 0.01);
        f = vp9(-1);
        f.update(30_000, 890, 10);
        assertEquals(30, f.fps(), 0.01);
        assertEquals(29.97, vp9(29.97f).fps(), 0.01);
    }

    @Test
    public void whatGoesIntoTheLogAndTheReports() throws Exception {
        PlayFacts f = vp9(30);
        f.initMs = 45;
        f.update(30_000, 720, 180);
        JSONObject j = f.toJson();
        assertEquals("c2.android.vp9.decoder", j.getString("decoder"));
        assertEquals(false, j.getBoolean("hw"));
        assertEquals(PlayCapsTest.VP9, j.getString("codec"));
        assertEquals("3840x2160", j.getString("size"));
        assertEquals(30, j.getDouble("fps"), 0.01);
        assertEquals(45, j.getLong("init_ms"));
        assertEquals(720, j.getInt("rendered"));
        assertEquals(180, j.getInt("dropped"));
        assertEquals(20.0, j.getDouble("drop_pct"), 0.01);
        assertEquals(30, j.getInt("played_s"));
        assertEquals("drops", j.getString("outcome"));
        assertEquals("VP9 2160p by c2.android.vp9.decoder (sw), 30 fps, init 45 ms: 180 of 900 dropped (20.0%) in 30 s",
                f.line());
    }
}
