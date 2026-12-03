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
        /**
         * Stalls of a Wi-Fi link: nothing gets through from each {from, to} (µs) on, and what was held back comes at
         * its end, in order, 50 µs apart. Between them each packet is {@code netMs} on the way and up to
         * {@code jitterMs} more (most much less).
         */
        double[][] stalls = {};
        double jitterMs;
        /** The length of a frame (start.audio.frame_ms), µs. */
        long frameUs = FRAME_US;
        /**
         * What was heard as a fault, when ({t µs, kind}): a frame stood in for (0), one that came after its time (1), a
         * resync (2), the track run dry (3). D's falls in one step (ArrivalSchedule.steps) are a resync each too, and
         * deliberate: when each came.
         */
        final java.util.List<Double> steps = new java.util.ArrayList<>();
        final java.util.List<double[]> faults = new java.util.ArrayList<>();
        private final int[] counted = new int[4];
        /** Shown each pass of the loop, at its true µs. */
        java.util.function.DoubleConsumer watch = t -> { };
        /** The mixer's burst (frames) and how much the loop keeps in the track. */
        int burst = CHUNK, target = 2 * CHUNK + RATE / 100;

        final ArrivalSchedule schedule = new ArrivalSchedule();
        final AudioPlayout playout = new AudioPlayout(RATE, 2);
        final Out out = new Out();
        final InOrder<long[]> order = new InOrder<>();
        Copies red;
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
            red = new Copies(frameUs);
            long seq = 0;
            double nextSend = framesPerSend * frameUs, wake = 0, readerFreeAt = -1, lastAt = 0;
            while (wake < seconds * 1e6) {
                // The sender: each send carries the frames captured since the last, its timer late by up to 9 ms.
                while (nextSend <= wake + 2000) {
                    // In order: a late timer sends late, never one frame before the one before it.
                    double at = Math.max(lastAt, nextSend + r.nextDouble() * timerLateMs * 1000 + netMs * 1000);
                    if (stallAtS >= 0 && at >= stallAtS * 1e6 && at < stallAtS * 1e6 + stallMs * 1000) {
                        at = stallAtS * 1e6 + stallMs * 1000;
                    }
                    lastAt = at + framesPerSend * 20;
                    if (jitterMs > 0) {
                        double j = r.nextDouble();
                        at += j * j * j * jitterMs * 1000;
                        lastAt = at + framesPerSend * 20;
                    }
                    for (double[] s : stalls) {
                        // Held back by a stall its way crosses: out at its end, behind those before it.
                        if (at > s[0] && nextSend < s[1]) {
                            at = Math.max(lastAt, s[1] + netMs * 1000);
                            lastAt = at + 50;
                        }
                    }
                    for (int i = 0; i < framesPerSend; i++, seq++) {
                        path.add(new long[]{Math.round(at + i * 20), seq, P0 + seq * frameUs});
                    }
                    nextSend += framesPerSend * frameUs;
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
                watch.accept(t);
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
            if (schedule.steps() > steps.size()) steps.add(t);
            int[] now = {playout.concealed(), late(), playout.hardResyncs(), out.underruns};
            for (int k = 0; k < now.length; k++) {
                for (; counted[k] < now[k]; counted[k]++) faults.add(new double[]{t, k});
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
            for (int back : copies ? distances() : new int[0]) {
                long c = seq - back;
                if (c >= 0 && red.wanted(c, seq, order.has(c))) {
                    red.played(c);
                    deliver(new long[]{c, full - back * frameUs, d});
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
            playout.push(meta[0], meta[1], meta[2], frameUs == FRAME_US ? SimDevice.pcmOf(meta[0])
                    : ArrivalSimTest.pcmOf(meta[0], (int) (frameUs * RATE / 1_000_000)));
        }

        /** The frames back a sender copies for this frame length (AudioRed.distances). */
        int[] distances() {
            return frameUs <= 5000 ? new int[]{2, 4} : frameUs <= 10_000 ? new int[]{1, 2} : new int[]{1};
        }

        /** MirrorSession.deadlineNs without a group. */
        private long deadlineNs(long missing, long heldSeq, long[] held, long nowNs) {
            long pts = held[1] - (heldSeq - missing) * frameUs;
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
     * The network stalls for 300 ms and then lets all it held through at once. The sound runs dry: nothing was there to
     * play. The stall's length is then held for a minute (up to 250 ms, STALL_MAX_US), so that the next as long is
     * played through, however slowly the burst is read; a minute after it D comes back down to where it was.
     */
    @Test
    public void aStallIsConcealedOnceAndItsLengthHeldForAMinute() {
        for (long seed = 1; seed <= 3; seed++) {
            Run calm = new Run(seed).run(100);
            // Read as fast as it came, and on a slow device a millisecond apart (still one burst).
            for (double readUs : new double[]{0, 1000}) {
                Run stall = new Run(seed);
                stall.stallAtS = 10;
                stall.stallMs = 300;
                stall.readUs = readUs;
                double[] held = {0};
                stall.watch = t -> {
                    if (Math.abs(t - 60e6) < 1000) held[0] = stall.schedule.delayMs();
                };
                stall.run(100);
                report(stall);
                String log = stall.log() + ", read " + readUs + " µs apart, D " + held[0] + " ms at 60 s / without the"
                        + " stall: " + calm.log();
                assertTrue(log, stall.playout.concealed() >= 50);
                double cap = ArrivalSchedule.STALL_MAX_US / 1000.0;
                assertTrue(log, held[0] > calm.maxDelayLateMs + cap - 10);
                assertTrue(log, stall.maxDelayLateMs < calm.maxDelayLateMs + cap + 15);
                assertTrue(log, stall.lastDelayMs < calm.lastDelayMs + 3);
                assertEquals(log, 0, stall.out.underruns);
            }
        }
    }

    /** Stalls of a Wi-Fi link: every 5 to 20 s for {@code secs}, each 80 to 250 ms long (seeded), {from, to} in µs. */
    static double[][] stalls(double secs, long seed) {
        Random r = new Random(seed);
        java.util.List<double[]> v = new java.util.ArrayList<>();
        for (double t = 5e6 + 15e6 * r.nextDouble(); t < secs * 1e6; t += 5e6 + 15e6 * r.nextDouble()) {
            v.add(new double[]{t, t + 80e3 + 170e3 * r.nextDouble()});
        }
        return v.toArray(new double[0][]);
    }

    /**
     * Wi-Fi that stalls, as a Mac's did on real runs: nothing through for 40 to 420 ms every few seconds, then all of
     * it at once, 4 ms on the way otherwise. Here 80 to 250 ms every 5 to 20 s for 90 s, then 150 s without one; Opus of
     * 5, 10 and 20 ms with copies and without, and PCM.
     *
     * <p>The first stall runs the sound dry: nothing was there to play. Its length is then held as a late packet's
     * lateness is, so the stalls after it that are no longer are played through: nothing stood in for, nothing late,
     * no resync. D covers the longest stall of the last minute and not much more, and a minute after it comes down.
     */
    @Test
    public void stallsNoLongerThanTheMinutesLongestArePlayedThrough() {
        StringBuilder bad = new StringBuilder();
        // Seed 11: eight stalls, three the longest of their minute (one once the first's minute is over); 33: eight,
        // two (222 and 245 ms), six from 138 to 217 ms between.
        for (long seed : new long[]{11, 33}) stallsPlayedThrough(stalls(90, seed), 240, bad);
        assertTrue(bad.toString(), bad.length() == 0);
    }

    private static void stallsPlayedThrough(double[][] st, double secs, StringBuilder bad) {
        // The stalls longer than any in the minute before: only these may be heard.
        java.util.List<Integer> records = new java.util.ArrayList<>();
        for (int i = 0; i < st.length; i++) {
            double longest = 0;
            for (int k = 0; k < i; k++) if (st[i][1] - st[k][1] < 60e6) longest = Math.max(longest, st[k][1] - st[k][0]);
            if (st[i][1] - st[i][0] > longest) records.add(i);
        }
        double[] last = st[st.length - 1];
        double heldUs = 0;
        for (double[] s : st) if (last[1] - s[1] < 60e6) heldUs = Math.max(heldUs, s[1] - s[0]);
        for (long ms : new long[]{5, 10, 20}) {
            for (int kind = 0; kind < 3; kind++) {
                if (kind == 2 && ms != 5) continue;   // raw PCM comes in 5 ms frames only
                Run run = new Run(1);
                run.frameUs = ms * 1000;
                run.opus = kind < 2;
                run.copies = kind == 1;
                run.timerLateMs = 0;
                run.netMs = 4;
                run.jitterMs = 0.25;
                run.stalls = st;
                // D after the last stall, less what it holds besides the lateness; and at the end.
                double[] at = new double[3];
                run.watch = t -> {
                    if (Math.abs(t - (last[1] + 1e6)) < 1000) {
                        at[0] = run.schedule.delayMs();
                        at[1] = run.schedule.delayMs() - run.schedule.pathMs()
                                - (ArrivalSchedule.MARGIN_US + run.red.waitUs(Math.round(t))) / 1000.0;
                    }
                };
                run.run(secs);
                at[2] = run.lastDelayMs;
                int stray = 0, heard = 0;
                int[] kinds = new int[4];
                for (double[] s : st) {
                    boolean any = false;
                    for (double[] f : run.faults) any |= f[0] > s[0] && f[0] < s[1] + 300e3;
                    if (any) heard++;
                }
                for (double[] f : run.faults) {
                    if (f[0] < 2e6) continue;   // the start
                    kinds[(int) f[1]]++;
                    boolean inRecord = false;
                    for (int i : records) inRecord |= f[0] > st[i][0] && f[0] < st[i][1] + 300e3;
                    // D's fall in one step, past 100 ms over the need, as a held stall is let go: a fade, on purpose,
                    // once the frames queued at the old D have played.
                    for (double s : run.steps) {
                        inRecord |= f[1] == 2 && f[0] >= s && f[0] < s + 2 * ArrivalSchedule.STALL_MAX_US;
                    }
                    if (!inRecord) stray++;
                }
                String line = String.format(Locale.US, "%s %d ms%s: %d stalls, %d the longest of their minute, %d"
                                + " heard; %d steps down; %d faults beyond those (%d concealed, %d late, %d resyncs, %d dry); D %.1f ms after"
                                + " the last stall (%.1f of lateness for a %.1f ms stall), %.1f at the end",
                        run.opus ? "opus" : "pcm", ms, run.copies ? " with copies" : "", st.length, records.size(),
                        heard, run.steps.size(), stray, kinds[0], kinds[1], kinds[2], kinds[3], at[0], at[1], heldUs / 1000, at[2]);
                System.out.println("stalls " + line);
                boolean ok = stray == 0
                        // It covers the longest stall of the minute, and not much more: a packet (the stall may
                        // have begun just after one was sent) and the rise's headroom.
                        && at[1] >= heldUs / 1000 && at[1] <= heldUs / 1000 + ms + 15
                        // And comes down after.
                        && at[2] <= at[0] - 50;
                if (!ok) bad.append(line).append('\n');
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
