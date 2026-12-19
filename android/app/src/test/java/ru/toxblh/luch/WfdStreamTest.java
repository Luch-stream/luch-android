// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

/**
 * The stream's timing on a clock of the test's own, as luchd's wfd/tests.rs checks its Sender: every rule of a second
 * of a session (PCR, PAT/PMT, PTS against PCR, 10 ms sound PES 900 apart, the null padding), and a capture started
 * again that does not start the stream over.
 */
public class WfdStreamTest {
    private final long[] clock = {0};
    private final TsCheck t = new TsCheck();
    private final WfdStream s = new WfdStream(t::rtp, false, MpegTs.CBP, 42, true, 100_000, 4_000, () -> clock[0],
            7, 65530, false);

    /** {@code secs} of a session: 60 pictures a second (the first a key frame) and PCM in 5 ms pieces. */
    private void play(double secs, long t0) {
        long start = clock[0], frame = 0, pcmAt = 0, now = 0;
        byte[] fiveMs = new byte[48 * 5 * 4];
        Arrays.fill(fiveMs, (byte) 0x34);
        while (now < (long) (secs * 1e6)) {
            clock[0] = start + now;
            while (pcmAt <= now) {
                s.audio(fiveMs, 0, fiveMs.length, t0 + pcmAt);
                pcmAt += 5_000;
            }
            if (frame * 16_667 <= now) {
                byte[] au = MpegTsTest.au(frame == 0, frame % 20 == 0 ? 30_000 : 400);
                s.video(au, 0, au.length, frame == 0, t0 + frame * 16_667);
                frame++;
            }
            now += 1_000;
        }
        clock[0] = start + now;
    }

    @Test
    public void aSecondOfASessionKeepsEveryTimingRule() {
        play(1.0, 5_000_000);
        t.finish();
        assertTrue(t.errors.toString(), t.errors.isEmpty());
        assertEquals(1, t.ssrcs.size());
        for (int i = 1; i < t.rtpSeqs.size(); i++) assertEquals((t.rtpSeqs.get(i - 1) + 1) & 0xffff, (int) t.rtpSeqs.get(i));
        assertTrue("PCR every " + t.maxPcrGapMs(), t.maxPcrGapMs() <= 40);
        assertTrue("PAT every " + t.maxPatGapMs(), t.maxPatGapMs() <= 100);
        for (int v : t.psiVersions) assertEquals(1, v);
        assertTrue(s.frames >= 55);
        assertTrue(t.video.size() >= s.frames);
        assertEquals(Arrays.asList(9, 7, 8, 5), t.video.get(0).nals());
        for (TsCheck.Pes v : t.video) {
            long pcr90 = v.pcr / 300;
            assertTrue("PTS " + v.pts + " for PCR " + pcr90, v.pts > pcr90 && v.pts - pcr90 <= 9_000 + 900);
        }
        assertTrue(t.audio.size() >= 95);
        for (int i = 1; i < t.audio.size(); i++) assertEquals(900, t.audio.get(i).pts - t.audio.get(i - 1).pts);
        for (TsCheck.Pes a : t.audio) {
            assertEquals(4 + MpegTs.LPCM_BYTES, a.payload.length);
            assertArrayEquals(new byte[] {0x34, 0x34}, Arrays.copyOfRange(a.payload, 4, 6));
        }
        assertTrue("small pictures padded up to the floor", t.nulls > 0);
    }

    @Test
    public void aCaptureStartedAgainDoesNotStartTheStreamOver() {
        play(0.3, 50_000_000);
        play(0.3, 0);   // the capture's running time starts at zero again
        t.finish();
        assertTrue(t.errors.toString(), t.errors.isEmpty());
        assertEquals(1, t.ssrcs.size());
        assertTrue(s.resyncs >= 1);
        for (int i = 1; i < t.video.size(); i++) assertTrue("a PTS went back", t.video.get(i).pts + 9_000 > t.video.get(i - 1).pts);
        assertTrue(t.maxPcrGapMs() <= 40);
    }

    @Test
    public void aPausedStreamSendsNothingAndComesBackFromAKeyFrame() {
        play(0.1, 0);
        int before = t.rtpSeqs.size();
        s.pause();
        play(0.1, 100_000);
        assertEquals(before, t.rtpSeqs.size());
        s.resume();
        byte[] p = MpegTsTest.au(false, 100);
        s.video(p, 0, p.length, false, 300_000);
        assertEquals("a P frame waits for the key frame", before, t.rtpSeqs.size());
        byte[] k = MpegTsTest.au(true, 100);
        s.video(k, 0, k.length, true, 316_667);
        assertTrue(t.rtpSeqs.size() > before);
    }
}
