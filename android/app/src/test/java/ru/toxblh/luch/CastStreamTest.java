// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** One stream's sender rules (luchd's cast_stream/sender.rs), on a clock the test drives. */
public class CastStreamTest {
    private final List<byte[]> sent = new ArrayList<>();
    private int keys;

    private CastStream stream(boolean video, int delayMs) {
        CastStream.Config c = new CastStream.Config(1, video ? 96 : 127, video ? 90_000 : 48_000, video,
                new byte[16], new byte[16], delayMs);
        return new CastStream(c, p -> {
            synchronized (sent) {
                sent.addAll(p);
            }
        }, () -> 1_700_000_000_000_000L, 0, () -> keys++);
    }

    private List<CastRtp.Packet> rtp() {
        List<CastRtp.Packet> out = new ArrayList<>();
        for (byte[] b : sent) {
            CastRtp.Packet p = CastRtp.parse(b, b.length);
            if (p != null) out.add(p);
        }
        return out;
    }

    /**
     * luchd's sound_frames_are_their_samples_apart_wherever_the_start_falls: AAC frames of 1024 samples whose pts,
     * in whole µs, start half a sample off the 48 kHz grid are still exactly 1024 apart.
     */
    @Test
    public void soundFramesAreTheirSamplesApartWhereverTheStartFalls() {
        for (long start : new long[]{1_000_000_011L, 1_000_000_073L, 1_000_000_010L}) {
            sent.clear();
            CastStream s = stream(false, 10_000);
            for (long k = 0; k < 100; k++) {
                long pts = start + k * 1024 * 1_000_000 / 48_000;
                s.sendFrame(new byte[8], true, pts, pts);
            }
            List<CastRtp.Packet> p = rtp();
            assertEquals(100, p.size());
            for (int i = 1; i < p.size(); i++) assertEquals("from " + start, 1024, p.get(i).rtpTimestamp - p.get(i - 1).rtpTimestamp);
        }
    }

    @Test
    public void thePictureWaitsForAKeyFrameAndAReportGoesFirst() {
        CastStream s = stream(true, 100);
        s.sendFrame(new byte[10], false, 1000, 1000);
        assertEquals("a delta before any key frame is dropped", 0, sent.size());
        s.sendFrame(new byte[10], true, 2000, 2000);
        assertTrue("a Sender Report before the first frame", CastRtcp.parseSenderReport(sent.get(0), sent.get(0).length) != null);
        CastRtp.Packet k = rtp().get(0);
        assertTrue(k.key);
        assertEquals(0, k.frame);
        assertEquals(0, k.referenced);
        s.sendFrame(new byte[10], false, 18_000, 18_000);
        CastRtp.Packet d = rtp().get(1);
        assertEquals(1, d.frame);
        assertEquals(0, d.referenced);
        // 16 ms at 90 kHz
        assertEquals(1440, d.rtpTimestamp - k.rtpTimestamp);
    }

    @Test
    public void tooMuchInFlightDropsAndAsksForAKeyFrame() {
        CastStream s = stream(true, 100);
        long t = 0;
        s.sendFrame(new byte[10], true, t, t);
        // no ACK ever: past 81.7 ms of media in flight (the least window) frames are dropped
        for (int i = 1; i <= 10; i++) s.sendFrame(new byte[10], false, t + i * 16_667, t + i * 16_667);
        assertTrue(s.counts.dropped > 0);
        assertTrue(keys > 0);
        long before = s.counts.frames;
        s.sendFrame(new byte[10], false, t + 200_000, t + 200_000);
        assertEquals("deltas wait for the key frame", before, s.counts.frames);
    }

    @Test
    public void aNackIsSentAgainButNotWithinARoundTripAndAnAckFreesTheFrame() {
        CastStream s = stream(true, 1000);
        byte[] big = new byte[CastRtp.MAX_PAYLOAD * 3];
        for (int i = 0; i < big.length; i++) big[i] = (byte) i;
        s.sendFrame(big, true, 0, 0);
        assertEquals(3, rtp().size());
        // the receiver's report gives a round trip of 20 ms
        long[] sr = CastRtcp.parseSenderReport(sent.get(0), sent.get(0).length);
        int id = CastRtcp.reportId(sr[1]);
        byte[] rr = CastRtcp.receiverReport(9, 1, id, 0);
        s.onRtcp(CastRtcp.parse(rr, rr.length), 20_000);
        assertEquals(20_000, s.rttUs());
        sent.clear();
        byte[] nack = CastRtcp.feedback(9, 1, 0xff, 100, Collections.singletonList(new CastRtcp.Nack(0, 1, 0)),
                Collections.<Integer>emptyList());
        s.onRtcp(CastRtcp.parse(nack, nack.length), 30_000);
        List<CastRtp.Packet> again = rtp();
        assertEquals(1, again.size());
        assertEquals(1, again.get(0).packetId);
        assertArrayEquals(Arrays.copyOfRange(new CastCrypt(new byte[16], new byte[16]).apply(0, big), CastRtp.MAX_PAYLOAD,
                CastRtp.MAX_PAYLOAD * 2), again.get(0).payload);
        // the same NACK 10 ms later crossed the resend: not again
        sent.clear();
        s.onRtcp(CastRtcp.parse(nack, nack.length), 40_000);
        assertEquals(0, rtp().size());
        assertEquals(1, s.counts.retransmits);
        assertEquals(1, s.inFlight());
        byte[] ack = CastRtcp.feedback(9, 1, 0, 100, Collections.<CastRtcp.Nack>emptyList(), Collections.<Integer>emptyList());
        s.onRtcp(CastRtcp.parse(ack, ack.length), 50_000);
        assertEquals(0, s.inFlight());
        assertEquals(100, s.receiverDelayMs());
    }

    @Test
    public void aPictureLossAsksForAKeyFrameUnlessOneIsOnItsWay() {
        CastStream s = stream(true, 1000);
        s.sendFrame(new byte[10], true, 0, 0);
        byte[] pli = CastRtcp.pictureLoss(9, 1);
        s.onRtcp(CastRtcp.parse(pli, pli.length), 100_000);
        assertEquals("the key frame sent 100 ms ago is still coming", 0, keys);
        s.onRtcp(CastRtcp.parse(pli, pli.length), 600_000);
        assertEquals(1, keys);
        byte[] other = CastRtcp.pictureLoss(9, 2);
        s.onRtcp(CastRtcp.parse(other, other.length), 700_000);
        assertEquals("another stream's", 1, keys);
    }

    @Test
    public void aFrameTheReceiverDoesNotKnowOfIsKickstartedAndReportsGoOut() {
        CastStream s = stream(true, 100);
        s.sendFrame(new byte[10], true, 0, 0);
        sent.clear();
        s.tick(4_000);
        assertEquals("before a twentieth of the delay", 0, rtp().size());
        s.tick(6_000);
        assertEquals(1, rtp().size());
        assertEquals(1, s.counts.kickstarts);
        sent.clear();
        s.tick(600_000);
        boolean report = false;
        for (byte[] b : sent) report |= CastRtcp.parseSenderReport(b, b.length) != null;
        assertTrue("a Sender Report every 500 ms", report);
    }

    @Test
    public void aReceiverWhoseAcksComeLateIsNotKickstartedForEveryFrame() {
        CastStream s = stream(false, 100);
        // ten frames, each ACKed 20 ms after it went (a phone's Wi-Fi holding the answers back)
        for (int i = 0; i < 10; i++) {
            long t = i * 20_000L;
            s.sendFrame(new byte[10], true, t, t);
            byte[] ack = CastRtcp.feedback(9, 1, i, 100, Collections.<CastRtcp.Nack>emptyList(), Collections.<Integer>emptyList());
            s.onRtcp(CastRtcp.parse(ack, ack.length), t + 20_000);
        }
        sent.clear();
        s.sendFrame(new byte[10], true, 200_000, 200_000);
        sent.clear();
        s.tick(215_000);
        assertEquals("its ACK usually takes 20 ms: not sent again at 15", 0, rtp().size());
        s.tick(241_000);
        assertEquals("twice that and nothing: the receiver may not know of it", 1, rtp().size());
        assertEquals(1, s.counts.kickstarts);
    }

    @Test
    public void aNewDelayGoesWithTheNextFrame() {
        CastStream s = stream(true, 100);
        s.sendFrame(new byte[10], true, 0, 0);
        s.setDelay(250);
        s.sendFrame(new byte[10], false, 16_000, 16_000);
        s.sendFrame(new byte[10], false, 32_000, 32_000);
        List<CastRtp.Packet> p = rtp();
        assertEquals(0, p.get(0).newDelayMs);
        assertEquals(250, p.get(1).newDelayMs);
        assertEquals(0, p.get(2).newDelayMs);
    }
}
