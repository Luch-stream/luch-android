// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Random;

import org.junit.Test;

/**
 * Sound without a group (PROTOCOL.md 4): the real ArrivalSchedule and ArrivalPlayout against a sender whose clock
 * drifts, a DAC on a crystal of its own, and a path that delays, reorders and loses packets. Before them a full track
 * dropped what did not fit and a late packet was a click; here nothing but the lost frames may be concealed (a late one
 * is stretched over, then caught up), the track never runs dry, and the delay stays bounded.
 */
public class ArrivalSimTest {
    static final int RATE = 48000, CHUNK = 240, TARGET = 2 * CHUNK + RATE / 100;
    static final long P0 = 7_000_000;
    /** The output's path: the track kept at TARGET frames (20 ms), and 10 ms behind the timestamps. */
    static final double PATH_MS = TARGET * 1000.0 / RATE + 10;

    /** One run: a sender, a path, this receiver. Times are true µs; the receiver's clock is the true one. */
    static final class Run {
        final Random r;
        final double senderPpm, dacPpm;
        double jitterMs, baseMs = 3, loss;
        /** From this true µs on, the jitter is {@code laterJitterMs} (a calm or a busy network). */
        double changeAt = Double.MAX_VALUE, laterJitterMs;
        final ArrivalSchedule schedule = new ArrivalSchedule();
        final ArrivalPlayout playout = new ArrivalPlayout(RATE, 2);
        final Out out;
        int fills, atCap;
        int lost, sent, resyncsAfterWarmup = -1, concealedAfterWarmup, lostAfterWarmup, lateAfterWarmup,
                stretchedAfterWarmup, fadedAfterWarmup;
        /** Frames a packet (start.audio.frame_ms): 240 for luchd's 5 ms, 960 for a Mac's 20 ms Opus. */
        int chunk = CHUNK;
        double maxDelayMs, minDelayMs = Double.MAX_VALUE;

        Run(long seed, double senderPpm, double dacPpm, double jitterMs, double loss) {
            r = new Random(seed);
            this.senderPpm = senderPpm;
            this.dacPpm = dacPpm;
            this.jitterMs = jitterMs;
            this.loss = loss;
            out = new Out(RATE * (1 + dacPpm * 1e-6), schedule);
        }

        void run(double seconds, double warmupS) {
            PriorityQueue<long[]> path = new PriorityQueue<>((a, b) -> Long.compare(a[0], b[0]));
            double rate = 1 + senderPpm * 1e-6;
            long seq = 0, chunkUs = chunk * 1_000_000L / RATE;
            playout.frameUs(chunkUs);
            for (double t = 0; t < seconds * 1e6; t += 500) {
                // The sender: chunk seq has pts P0 + seq·5 ms on its clock, sent when its clock reads that + 5 ms.
                while ((P0 + (seq + 1) * chunkUs) / rate - P0 / rate <= t) {
                    long pts = P0 + seq * chunkUs;
                    double j = t >= changeAt ? laterJitterMs : jitterMs;
                    if (r.nextDouble() < loss) {
                        lost++;
                        if (t > warmupS * 1e6) lostAfterWarmup++;
                    } else {
                        double at = t + baseMs * 1000 + r.nextDouble() * j * 1000 + 300;   // + 0.3 ms to decode
                        path.add(new long[]{Math.round(at), seq, pts});
                    }
                    sent++;
                    seq++;
                }
                while (!path.isEmpty() && path.peek()[0] <= t) {
                    long[] a = path.poll();
                    long full = schedule.onPacket((int) a[2], a[0]);
                    if (!schedule.ready()) continue;   // the first half second is only measured
                    playout.push(a[1], full, chunk == CHUNK ? pcmOf(a[1]) : pcmOf(a[1], chunk), a[0] * 1000);
                }
                out.step(t);
                long now = Math.round(t) * 1000;
                schedule.tick(Math.round(t), Math.max(0, out.hearNs() - now) / 1000, 0);
                playout.fill(out, now, TARGET, x -> schedule.localUs(x) * 1000, schedule.delayUs(), schedule.skew());
                if (t >= warmupS * 1e6) {
                    fills++;
                    if (Math.abs(playout.rate()) >= ArrivalPlayout.MAX_RATE * 0.999) atCap++;
                }
                if (t >= warmupS * 1e6) {
                    if (resyncsAfterWarmup < 0) {
                        resyncsAfterWarmup = playout.hardResyncs();
                        concealedAfterWarmup = playout.concealed() - playout.stretches();
                        stretchedAfterWarmup = playout.stretches();
                        fadedAfterWarmup = playout.underruns();
                        lateAfterWarmup = playout.late();
                        out.underruns = 0;
                    }
                    maxDelayMs = Math.max(maxDelayMs, schedule.delayMs());
                    minDelayMs = Math.min(minDelayMs, schedule.delayMs());
                }
            }
            resyncsAfterWarmup = playout.hardResyncs() - resyncsAfterWarmup;
            concealedAfterWarmup = playout.concealed() - playout.stretches() - concealedAfterWarmup;
            stretchedAfterWarmup = playout.stretches() - stretchedAfterWarmup;
            fadedAfterWarmup = playout.underruns() - fadedAfterWarmup;
            lateAfterWarmup = playout.late() - lateAfterWarmup;
        }

        String log() {
            return String.format(Locale.US, "sender %+.0f ppm (seen %+.1f), dac %+.0f ppm, jitter %.0f ms, loss %.1f %%: "
                            + "D %.1f..%.1f ms (need %.1f, jitter %.1f), %d rises; after warm-up %d resyncs, "
                            + "%d concealed of %d lost, %d stretched, %d accelerated, %d faded out, %d late, %d underruns,"
                            + " %d dropped/%d repeated frames",
                    senderPpm, schedule.driftPpm(), dacPpm, jitterMs, loss * 100, minDelayMs, maxDelayMs,
                    schedule.needMs(), schedule.jitterMs(), schedule.rises(), resyncsAfterWarmup, concealedAfterWarmup,
                    lostAfterWarmup, stretchedAfterWarmup, playout.accelerated(), fadedAfterWarmup, lateAfterWarmup,
                    out.underruns, playout.dropped(), playout.repeated());
        }
    }

    /** A track: a DAC at its own rate that takes what is written, timestamps 10 ms out with a little jitter. */
    static final class Out implements AudioPlayout.Output {
        final double dacRate;
        final AudioClock clock = new AudioClock(RATE);
        final Random r = new Random(5);
        final ArrivalSchedule schedule;
        double now, start = -1;
        long written;
        int underruns;

        Out(double dacRate, ArrivalSchedule schedule) {
            this.dacRate = dacRate;
            this.schedule = schedule;
        }

        double pos(double t) {
            return start < 0 ? 0 : (t - start) * dacRate / 1e6;
        }

        void step(double t) {
            now = t;
            if (start >= 0 && pos(t) > written) {
                underruns++;
                start = t - written * 1e6 / dacRate;
            }
            long local = Math.round(t * 1000);
            if (start >= 0 && local >= clock.nextPollNs()) {
                boolean ok = t - start > 50_000;
                long f = (long) Math.max(0, pos(t) - RATE * 0.005);
                double heard = start + f * 1e6 / dacRate + 10_000;
                clock.onTimestamp(ok, f, Math.round(heard * 1000 + (r.nextDouble() * 2 - 1) * 30_000), local);
                if (!"timestamp".equals(clock.source())) clock.onHead((long) pos(t), local);
            }
        }

        @Override
        public long hearNs() {
            return clock.hearNs(written, buffered(), Math.round(now * 1000));
        }

        @Override
        public int buffered() {
            return (int) Math.max(0, written - (long) pos(now));
        }

        @Override
        public int write(short[] pcm, int frames) {
            if (start < 0) start = now;
            written += frames;
            return frames;
        }

        @Override
        public double framesPerSecond() {
            return "timestamp".equals(clock.source()) ? clock.framesPerSecond() : 0;
        }

        @Override
        public boolean ready() {
            return clock.valid() && schedule.ready();   // as AudioOut with the schedule as the sender's clock
        }
    }

    static short[] pcmOf(long seq) {
        return SimDevice.pcmOf(seq);
    }

    /** A packet of {@code frames} frames, each sample its own index (as SimDevice's 5 ms ones). */
    static short[] pcmOf(long seq, int frames) {
        short[] p = new short[2 * frames];
        for (int i = 0; i < frames; i++) {
            long idx = seq * frames + i + 1;
            p[2 * i] = (short) (idx & 0xffff);
            p[2 * i + 1] = (short) (idx >>> 16);
        }
        return p;
    }

    private static void assertClean(Run run) {
        String log = run.log();
        System.out.println("arrival " + log);
        assertEquals(log, 0, run.resyncsAfterWarmup);
        assertEquals(log, 0, run.out.underruns);
        assertEquals(log, 0, run.lateAfterWarmup);
        assertEquals(log, 0, run.fadedAfterWarmup);
        assertConcealedOnlyTheLost(run, log);
        assertTrue(log, run.playout.dropped() + run.playout.repeated() <= 0.001 * run.sent * run.chunk + 50);
    }

    /**
     * Only what was lost is concealed (a loss at the warm-up's edge may count on either side), but for a lost one in
     * the packets a catch-up left out (up to three 5 ms packets each).
     */
    private static void assertConcealedOnlyTheLost(Run run, String log) {
        assertTrue(log, run.concealedAfterWarmup <= run.lostAfterWarmup + 1);
        assertTrue(log, run.concealedAfterWarmup >= run.lostAfterWarmup - 3 * run.playout.accelerated() - 1);
    }

    /**
     * Packets of 10, 20 and 40 ms (a Mac sends 20 ms Opus; luch-recv and the web receiver once took every packet
     * for 5 ms): played at their own length from their pts, only the lost ones stood in for, never dry, D no longer
     * than with 5 ms packets on the same path but for the packet's own wait to be sent.
     */
    @Test
    public void packetsOfAnyLengthPlayEveryFrameThatCame() {
        for (int ms : new int[]{10, 20, 40}) {
            Run run = new Run(7, 200, -100, 10, 0.01);
            run.chunk = RATE * ms / 1000;
            run.run(300, 30);
            assertClean(run);
            assertTrue(run.log(), run.maxDelayMs < 10 + PATH_MS + 8);
        }
    }

    @Test
    public void aFastSenderOverAJitteryLossyPathPlaysEveryFrameThatCame() {
        Run run = new Run(1, 200, -100, 20, 0.01);
        run.run(600, 30);
        assertClean(run);
        assertEquals(run.log(), 200, run.schedule.driftPpm(), 15);
        // D covers the jitter (20 ms), the output's path (20 ms of track, 10 behind it), the margins, and no more.
        assertTrue(run.log(), run.maxDelayMs < 20 + PATH_MS + 8);
    }

    @Test
    public void aSlowSenderTooAndDOnACleanPathStaysSmall() {
        Run run = new Run(2, -200, 100, 1, 0);
        run.run(300, 30);
        assertClean(run);
        assertEquals(run.log(), -200, run.schedule.driftPpm(), 15);
        assertTrue(run.log(), run.maxDelayMs < 1 + PATH_MS + 8);
    }

    /**
     * Heavy loss on a calm path (5 % and 10 %): the lost frames are concealed (a loss with nothing after it here yet
     * is first waited for, the sound stretched, and caught up after), and nothing runs dry.
     */
    @Test
    public void heavyLossWithoutJitterNeverStalls() {
        for (double loss : new double[]{0.05, 0.10}) {
            Run run = new Run(6, 200, -100, 0, loss);
            run.run(300, 30);
            String log = run.log() + ", rate at cap " + run.atCap + " of " + run.fills + " fills";
            System.out.println("arrival loss: " + log);
            assertEquals(log, 0, run.resyncsAfterWarmup);
            assertEquals(log, 0, run.out.underruns);
            assertEquals(log, 0, run.lateAfterWarmup);
            assertEquals(log, 0, run.fadedAfterWarmup);
            assertConcealedOnlyTheLost(run, log);
        }
    }

    /**
     * A busy network: D rises at once, the sound stretched rather than faded; calm again, it comes back down within
     * seconds once the half seconds of the busy network are out of the slots' 30 s (1 % a second: 10 ms a second), the
     * playout leaving out periods, no resync. (Before, D glided down by 0.5 ms a second, minutes.)
     */
    @Test
    public void dRisesAtOnceForMoreJitterAndFallsBackWithinSeconds() {
        Run up = new Run(3, 100, 0, 2, 0);
        up.changeAt = 60e6;
        up.laterJitterMs = 25;
        up.run(180, 30);
        String log = up.log();
        System.out.println("arrival rise: " + log);
        assertTrue(log, up.schedule.rises() >= 1);
        assertEquals(log, 0, up.resyncsAfterWarmup);
        assertEquals(log, 0, up.fadedAfterWarmup);
        assertEquals(log, 0, up.out.underruns);
        assertTrue(log, up.maxDelayMs > 25);

        Run down = new Run(4, 100, 0, 25, 0);
        down.changeAt = 60e6;
        down.laterJitterMs = 2;
        down.run(100, 30);
        log = down.log();
        System.out.println("arrival fall: " + log + ", accelerated " + down.playout.accelerated());
        assertEquals(log, 0, down.resyncsAfterWarmup);
        assertEquals(log, 0, down.out.underruns);
        // 40 s after the calm: the slots have forgotten the busy network, and D is at its need.
        assertEquals(log, down.schedule.needMs(), down.schedule.delayMs(), 0.5);
        assertTrue(log, down.schedule.delayMs() < 2 + PATH_MS + 8);
        assertTrue(log, down.playout.accelerated() > 0);
    }

    /** A sender that started over (its pts jump by minutes): the schedule starts again on the new timeline. */
    @Test
    public void aNewTimelineStartsTheScheduleOver() {
        ArrivalSchedule s = new ArrivalSchedule();
        for (int i = 0; i < 400; i++) {
            s.onPacket((int) (P0 + i * 5000L), 1_000_000 + i * 5000L);
            s.tick(1_000_000 + i * 5000L, 20_000, 0);
        }
        assertTrue(s.ready());
        long full = s.onPacket((int) (900_000_000L), 3_000_000);
        assertEquals(1, s.resets());
        assertEquals(900_000_000L, full);
        assertEquals(3_000_000, s.localUs(900_000_000L));   // on the new line from its first packet
    }
}
