// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Random;

import org.junit.Test;

/**
 * Sound without a group as a sound check on real hardware met it: a sender whose timer is late by up to 9 ms on each
 * send, raw PCM cut from 20 ms buffers into four 5 ms frames sent at once, packets that queued while the receiver set
 * its track up, a stall of the network, Opus with redundant copies on a network that loses nothing. The receiver is
 * MirrorSession's audio loop as it runs: a wake-up on each packet or every 2 ms, the schedule's tick and the playout's
 * fill before the packet is taken in, Opus through InOrder, a track whose mixer takes a burst at a time.
 */
public class SoundCheckSimTest {
    static final int RATE = 48000, CHUNK = 240;
    static final long P0 = 7_000_000, FRAME_US = 5000;
    /** The output's path: the track kept at 20 ms, a burst taken ahead, 10 ms behind the timestamps. */
    static final double PATH_MS = 20 + 5 + 10;

    static final class Run {
        final Random r;
        /** Frames per send (4: PCM cut from 20 ms buffers), how late the sender's timer is at most, the way. */
        int framesPerSend = 1;
        double timerLateMs = 9, netMs = 0.3;
        /** Opus: through InOrder, as MirrorSession hands packets to the decoder (one with no lag). False: raw PCM. */
        boolean opus;
        /** Each packet also carries frames n−2 and n−4 (AudioRed with 5 ms frames). */
        boolean copies;
        /** The reader is busy after the first packet for this long (setting the track up): what comes queues. */
        double backlogMs;
        /** How long a pass of the loop takes with a packet (µs): a slow device reads what queued that far apart. */
        double readUs;
        /** Nothing gets through from {@code stallAtS} for {@code stallMs}; then all that was held comes at once. */
        double stallAtS = -1, stallMs;
        /** The mixer's burst (frames) and how much the loop keeps in the track. */
        int burst = CHUNK, target = 2 * CHUNK + RATE / 100;

        final ArrivalSchedule schedule = new ArrivalSchedule();
        final AudioPlayout playout = new AudioPlayout(RATE, 2);
        final Out out = new Out();
        final InOrder<long[]> order = new InOrder<>();
        final Copies red = new Copies(FRAME_US);
        /** Every D and every frame the playout was handed, folded together: runs that did the same match. */
        long fingerprint = 17;
        /** D when it was first set, the most it was, the most from 10 s on, the last. */
        double firstDelayMs = Double.NaN, maxDelayMs, maxDelayLateMs, lastDelayMs;

        Run(long seed) {
            r = new Random(seed);
        }

        Run run(double seconds) {
            PriorityQueue<long[]> path = new PriorityQueue<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0])
                    : Long.compare(a[1], b[1]));
            long seq = 0;
            double nextSend = framesPerSend * FRAME_US, wake = 0, readerFreeAt = -1, lastAt = 0;
            while (wake < seconds * 1e6) {
                // The sender: each send carries the frames captured since the last, its timer late by up to 9 ms.
                while (nextSend <= wake + 2000) {
                    // In order: a late timer sends late, never one frame before the one before it.
                    double at = Math.max(lastAt, nextSend + r.nextDouble() * timerLateMs * 1000 + netMs * 1000);
                    if (stallAtS >= 0 && at >= stallAtS * 1e6 && at < stallAtS * 1e6 + stallMs * 1000) {
                        at = stallAtS * 1e6 + stallMs * 1000;
                    }
                    lastAt = at + framesPerSend * 20;
                    for (int i = 0; i < framesPerSend; i++, seq++) {
                        path.add(new long[]{Math.round(at + i * 20), seq, P0 + seq * FRAME_US});
                    }
                    nextSend += framesPerSend * FRAME_US;
                }
                // The loop wakes for the next packet, or after 2 ms without one.
                double t = wake + 2000;
                long[] got = null;
                if (!path.isEmpty()) {
                    double a = readerFreeAt > 0 ? Math.max(path.peek()[0], readerFreeAt) : path.peek()[0];
                    if (a <= t) {
                        t = Math.max(wake, a);
                        got = path.poll();
                        if (readerFreeAt < 0 && backlogMs > 0) readerFreeAt = t + backlogMs * 1000;
                        else if (readUs > 0) readerFreeAt = t + readUs;
                    }
                }
                wake = t;
                loop(t, got);
            }
            return this;
        }

        /** One pass of MirrorSession.audioLoop at true (= local) µs {@code t}, with the packet that came or null. */
        void loop(double t, long[] got) {
            long us = Math.round(t), nowNs = us * 1000;
            out.step(t);
            schedule.tick(us, Math.max(0, out.hearNs() - nowNs) / 1000, red.waitUs(us));
            playout.fill(out, nowNs, target, x -> schedule.localUs(x) * 1000, schedule.skew());
            if (schedule.ready()) {
                fingerprint = fingerprint * 31 + schedule.delayUs();
                if (Double.isNaN(firstDelayMs)) firstDelayMs = schedule.delayMs();
                maxDelayMs = Math.max(maxDelayMs, schedule.delayMs());
                if (t >= 10e6) maxDelayLateMs = Math.max(maxDelayLateMs, schedule.delayMs());
                lastDelayMs = schedule.delayMs();
            }
            if (opus) {
                long[] next;
                while ((next = order.poll(nowNs, (m, at, held) -> deadlineNs(m, at, held, nowNs))) != null) {
                    push(next);
                }
            }
            if (got == null) return;
            long seq = got[1], full = schedule.onPacket((int) got[2], us);
            if (!schedule.ready()) return;   // the first half second is only measured
            long d = schedule.delayUs();
            // As MirrorSession: the frame is noted, its copies go in where their frame is not here, then the frame.
            boolean fresh = red.frame(seq, us);
            for (int back = 2; copies && back <= 4; back += 2) {
                long c = seq - back;
                if (c >= 0 && red.wanted(c, seq, order.has(c))) {
                    red.played(c);
                    deliver(new long[]{c, full - back * FRAME_US, d});
                }
            }
            if (fresh) deliver(new long[]{seq, full, d});
        }

        void deliver(long[] meta) {
            if (opus) order.offer(meta[0], meta);
            else push(meta);
        }

        void push(long[] meta) {
            fingerprint = ((fingerprint * 31 + meta[0]) * 31 + meta[1]) * 31 + meta[2];
            playout.push(meta[0], meta[1], meta[2], SimDevice.pcmOf(meta[0]));
        }

        /** MirrorSession.deadlineNs without a group. */
        private long deadlineNs(long missing, long heldSeq, long[] held, long nowNs) {
            long pts = held[1] - (heldSeq - missing) * FRAME_US;
            long wantNs = schedule.localUs(pts + held[2]) * 1000;
            long comesBy = (schedule.floorUs(pts) + schedule.coverUs() + red.backUs() + 5000) * 1000;
            return Math.min(comesBy, wantNs - Math.max(0, out.hearNs() - nowNs) - 2_000_000);
        }

        int late() {
            return playout.late() + order.late();
        }

        String log() {
            return String.format(Locale.US, "%s, %d a send, timer late ≤ %.0f ms, backlog %.0f ms: D first %.1f,"
                            + " max %.1f, max from 10 s %.1f ms (jitter p95 %.1f, need %.1f), %d rises, %d steps;"
                            + " %d concealed, %d late, %d resyncs, %d underruns",
                    opus ? "opus" : "pcm", framesPerSend, timerLateMs, backlogMs, firstDelayMs, maxDelayMs,
                    maxDelayLateMs, schedule.jitterMs(), schedule.needMs(), schedule.rises(), schedule.steps(),
                    playout.concealed(), late(), playout.hardResyncs(), out.underruns);
        }
    }

    /**
     * A track whose mixer takes a burst of 240 frames at a time, as it starts to play it (the playback head moves in
     * bursts); its timestamps say when each frame is heard, 10 ms on.
     */
    static final class Out implements AudioPlayout.Output {
        static final int BURST = CHUNK;
        final AudioClock clock = new AudioClock(RATE);
        double now, start = -1;
        long written;
        int underruns;

        double pos(double t) {
            return start < 0 ? 0 : (t - start) * RATE / 1e6;
        }

        long taken(double t) {
            return start < 0 ? 0 : ((long) pos(t) / BURST + 1) * BURST;
        }

        void step(double t) {
            now = t;
            if (start >= 0 && taken(t) > written) {
                // Ran dry: the mixer plays silence and takes the next burst once there is one.
                underruns++;
                start = t - Math.max(0, written - BURST) * 1e6 / RATE;
            }
            long local = Math.round(t * 1000);
            if (start >= 0 && local >= clock.nextPollNs()) {
                long f = (long) Math.max(0, pos(t) - RATE * 0.005);
                clock.onTimestamp(t - start > 50_000, f, Math.round((start + f * 1e6 / RATE + 10_000) * 1000), local);
            }
        }

        @Override
        public long hearNs() {
            return clock.hearNs(written, buffered(), Math.round(now * 1000));
        }

        @Override
        public int buffered() {
            return (int) Math.max(0, written - taken(now));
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
            return clock.valid();
        }
    }

    private static void report(Run run) {
        System.out.println("sound check " + run.log());
    }

    /**
     * PCM from a capture that hands over 20 ms at a time: four 5 ms frames at once, every 20 ms, the timer late by up to
     * 9 ms. The first of each four is 15 ms later than the last; counted packet by packet the quantile covered only
     * its 80th percentile (22.2 ms of the 24 it reaches), as one arrival it covers its 95th.
     */
    @Test
    public void pcmInFoursFromALateTimerIsNeverConcealed() {
        for (long seed = 1; seed <= 5; seed++) {
            Run run = new Run(seed);
            run.framesPerSend = 4;
            run.run(30);
            report(run);
            String log = run.log();
            assertEquals(log, 0, run.playout.concealed());
            assertEquals(log, 0, run.late());
            assertEquals(log, 0, run.out.underruns);
            assertEquals(log, 0, run.playout.hardResyncs());
            assertTrue(log, run.schedule.jitterMs() > 15 + 0.9 * 9);
            // D: the 24 ms of lateness, the output's path, the margin and headroom, and no more.
            assertTrue(log, run.maxDelayMs < 24 + PATH_MS + ArrivalSchedule.MARGIN_US / 1000.0 + 8);
        }
    }

    /**
     * The receiver sets its track and decoder up on the first packet and reads what queued meanwhile at once: that
     * came in time, it only looks up to 100 ms late. As one arrival it does not set D, which stays where the same
     * sender without the wait puts it.
     */
    @Test
    public void packetsQueuedWhileTheTrackIsSetUpDoNotRaiseD() {
        for (long seed = 1; seed <= 3; seed++) {
            Run plain = new Run(seed);
            plain.opus = true;
            plain.run(20);
            Run queued = new Run(seed);
            queued.opus = true;
            queued.backlogMs = 100;
            queued.run(20);
            report(plain);
            report(queued);
            String log = queued.log() + " / without the wait: " + plain.log();
            assertTrue(log, queued.firstDelayMs < plain.firstDelayMs + 3);
            assertTrue(log, queued.maxDelayLateMs < plain.maxDelayLateMs + 3);
            assertEquals(log, 0, queued.playout.concealed());
            assertEquals(log, 0, queued.out.underruns);
        }
    }

    /**
     * The network stalls for 300 ms and then lets all it held through at once. The first of them is 300 ms late: held,
     * that lateness put D up by the 100 ms it may cover for a minute and more (148 ms instead of 48). Held only up to
     * 5 ms past the quantile, as one run of late packets, the stall is concealed and D stays within a few ms.
     */
    @Test
    public void aStallIsConcealedNotHeldForAMinute() {
        for (long seed = 1; seed <= 3; seed++) {
            Run calm = new Run(seed).run(40);
            // Read as fast as it came, and on a slow device a millisecond apart (not together, still one run).
            for (double readUs : new double[]{0, 1000}) {
                Run stall = new Run(seed);
                stall.stallAtS = 10;
                stall.stallMs = 300;
                stall.readUs = readUs;
                stall.run(40);
                report(stall);
                String log = stall.log() + ", read " + readUs + " µs apart / without the stall: " + calm.log();
                assertTrue(log, stall.playout.concealed() >= 50);
                // Read slowly, the queue drains for a while after the run, and its tail is jitter of a few ms more.
                double held = ArrivalSchedule.HOLD_MAX_US / 1000.0 + (readUs == 0 ? 3 : 10);
                assertTrue(log, stall.maxDelayLateMs < calm.maxDelayLateMs + held);
                assertTrue(log, stall.lastDelayMs < calm.lastDelayMs + held);
                assertEquals(log, 0, stall.out.underruns);
            }
        }
    }

    /**
     * Opus with copies of frames n−2 and n−4 in every packet, on a network that loses nothing: every frame comes before
     * its copies, so the sound is exactly what it is without them. No copy is played, none is measured, and D does not
     * wait for them.
     */
    @Test
    public void copiesOnALosslessNetworkChangeNothing() {
        for (long seed = 1; seed <= 3; seed++) {
            Run plain = new Run(seed);
            plain.opus = true;
            plain.run(30);
            Run red = new Run(seed);
            red.opus = true;
            red.copies = true;
            red.run(30);
            report(red);
            String log = red.log() + " / without copies: " + plain.log();
            assertEquals(log, 0, red.red.repaired());
            assertEquals(log, 0, red.red.waitUs(30_000_000));
            assertEquals(log, plain.fingerprint, red.fingerprint);
            assertEquals(log, 0, red.playout.concealed());
        }
    }
}
