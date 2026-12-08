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
 * fill before the packet is taken in, Opus through InOrder (decoded at once), a track whose mixer takes a burst at a
 * time. A Wi-Fi link that stalls is played as a tone, and what the track got is listened to for clicks (Crackles).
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
        /** Each packet up to this much more on the way, evenly (ms). */
        double evenMs;
        /** Packets lost on the way, each with this chance, from {@code lossFromS} on; {@code lost} counts them. */
        double loss, lossFromS;
        int lost;
        /** The length of a frame (start.audio.frame_ms), µs. */
        long frameUs = FRAME_US;
        /** The packets carry the 997 Hz tone (Crackles), and the track keeps what it is given, left channel. */
        boolean tone;
        /** Arrival to the ear of each chunk, as the playout tells it (ms). */
        final java.util.List<Double> heard = new java.util.ArrayList<>();
        /** Shown each pass of the loop, at its true µs. */
        java.util.function.DoubleConsumer watch = t -> { };
        /** The mixer's burst (frames) and how much the loop keeps in the track. */
        int burst = CHUNK, target = 2 * CHUNK + RATE / 100;

        final ArrivalSchedule schedule = new ArrivalSchedule();
        final ArrivalPlayout playout = new ArrivalPlayout(RATE, 2);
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
            playout.frameUs(frameUs);
            playout.onHeard(heard::add);
            if (tone) out.record = new short[(int) (seconds * RATE) + RATE];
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
                        double way = evenMs > 0 ? r.nextDouble() * evenMs * 1000 : 0;
                        if (loss > 0 && nextSend >= lossFromS * 1e6 && r.nextDouble() < loss) {
                            if (nextSend < seconds * 1e6 - 100_000) lost++;
                            continue;
                        }
                        path.add(new long[]{Math.round(at + way + i * 20), seq, P0 + seq * frameUs});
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
            playout.fill(out, nowNs, target, x -> schedule.localUs(x) * 1000, schedule.delayUs(), schedule.skew());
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
            for (int back : copies ? distances() : new int[0]) {
                long c = seq - back;
                if (c >= 0 && red.wanted(c, seq, order.has(c))) {
                    red.played(c);
                    deliver(new long[]{c, full - back * frameUs, d, us});
                }
            }
            if (fresh) deliver(new long[]{seq, full, d, us});
        }

        void deliver(long[] meta) {
            if (opus) order.offer(meta[0], meta);
            else push(meta);
        }

        void push(long[] meta) {
            fingerprint = ((fingerprint * 31 + meta[0]) * 31 + meta[1]) * 31 + meta[2];
            int frames = (int) (frameUs * RATE / 1_000_000);
            playout.push(meta[0], meta[1], tone ? Crackles.packet(meta[0], frames, RATE)
                    : frameUs == FRAME_US ? SimDevice.pcmOf(meta[0]) : ArrivalSimTest.pcmOf(meta[0], frames),
                    meta[3] * 1000);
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
                            + " max %.1f, max from 10 s %.1f ms (jitter %.1f, need %.1f), %d rises;"
                            + " %d concealed (%d stretched), %d accelerated, %d faded out, %d late, %d resyncs,"
                            + " %d underruns",
                    opus ? "opus" : "pcm", framesPerSend, timerLateMs, backlogMs, firstDelayMs, maxDelayMs,
                    maxDelayLateMs, schedule.jitterMs(), schedule.needMs(), schedule.rises(), playout.concealed(),
                    playout.stretches(), playout.accelerated(), playout.underruns(), late(), playout.hardResyncs(),
                    out.underruns);
        }

        /** The {@code q}th fraction of the chunks' arrival to the ear (0.5, 0.99), ms. */
        double heardMs(double q) {
            if (heard.isEmpty()) return 0;
            Double[] v = heard.toArray(new Double[0]);
            java.util.Arrays.sort(v);
            return v[(int) Math.round((v.length - 1) * q)];
        }

        /** What the track was given, left channel, scaled to ±1. */
        double[] played() {
            int n = (int) Math.min(out.written, out.record.length);
            double[] x = new double[n];
            for (int i = 0; i < n; i++) x[i] = out.record[i] / 32768.0;
            return x;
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
        /** The left channel of what was written, when kept. */
        short[] record;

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
            if (record != null) {
                for (int i = 0; i < frames && written + i < record.length; i++) record[(int) written + i] = pcm[2 * i];
            }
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
     * The network stalls for 300 ms and then lets all it held through at once. The sound is stretched over the stall,
     * its last 60 ms fading, and fades out by 90 ms (once); the track never runs dry. Nothing of it is kept as a delay:
     * one stall in the half seconds of 30 s is in too few of them, and the quantile of 2 s is capped at 30 ms, so a few
     * seconds after it D is where it is without the stall. (Before, the stall's length was held for a minute, up to
     * 250 ms.)
     */
    @Test
    public void aStallIsStretchedOverOnceAndNotKeptAsADelay() {
        for (long seed = 1; seed <= 3; seed++) {
            Run calm = new Run(seed).run(30);
            // Read as fast as it came, and on a slow device a millisecond apart (still one burst).
            for (double readUs : new double[]{0, 1000}) {
                Run stall = new Run(seed);
                stall.stallAtS = 10;
                stall.stallMs = 300;
                stall.readUs = readUs;
                stall.run(30);
                report(stall);
                String log = stall.log() + ", read " + readUs + " µs apart / without the stall: " + calm.log();
                assertEquals(log, 1, stall.playout.underruns());
                assertTrue(log, stall.playout.stretches() >= 3);
                assertEquals(log, 0, stall.out.underruns);
                assertEquals(log, 0, stall.playout.hardResyncs());
                assertTrue(log, stall.maxDelayLateMs < calm.maxDelayLateMs + ArrivalSchedule.MAX_WAIT_US / 1000.0 + 3);
                assertTrue(log, stall.lastDelayMs < calm.lastDelayMs + 3);
            }
        }
    }

    /** A small seeded generator, luch-recv's (its tests' Wi-Fi stalls come from it). */
    static final class Rng {
        long x;

        Rng(long seed) {
            x = seed;
        }

        double next() {
            x ^= x << 13;
            x ^= x >>> 7;
            x ^= x << 17;
            return (x >>> 11) / (double) (1L << 53);
        }
    }

    /**
     * A Mac's Wi-Fi as real runs showed it (luch-recv's tests' {@code wifi}): nothing through for 40 to 80 ms every 0.3
     * to 1.2 s, for 150 to 250 ms every 10 to 20 s; {from, to} in µs.
     */
    static double[][] wifi(double secs, long seed) {
        Rng r = new Rng(seed);
        java.util.List<double[]> v = new java.util.ArrayList<>();
        double t = 0, longAt = 10e6 * r.next();
        while (t < secs * 1e6) {
            double len;
            if (t >= longAt) {
                longAt = t + 10e6 + 10e6 * r.next();
                len = 150e3 + 100e3 * r.next();
            } else {
                len = 40e3 + 40e3 * r.next();
            }
            if (t > 0) v.add(new double[]{t, t + len});
            t += len + 300e3 + 900e3 * r.next();
        }
        return v.toArray(new double[0][]);
    }

    /**
     * A Mac's Wi-Fi as real runs showed it ({@link #wifi}: 40 to 80 ms with nothing through every 0.3 to 1.2 s, 150 to
     * 250 ms every 10 to 20 s, a burst after each, 4 ms on the way otherwise), 60 s of a 997 Hz tone: PCM in 5 ms
     * packets, and through the Opus path (InOrder) in 5, 10 and 20 ms packets with copies and without. The short stalls
     * come in most half seconds, so D holds them (up to SLOW_WAIT_US); only the long ones run dry, faded. No click
     * anywhere (a sample off the tone's course by −30 dB), every gap soft, the track never dry, and the wait: arrival
     * to the ear p50 under 125 ms here, the track's 20 ms, its mixer's burst and the 10 ms behind its timestamps
     * included. (Before, each stall's length was held for a minute:
     * 250 to 300 ms of delay.)
     */
    @Test
    public void aWifiThatStallsPlaysWithoutAClickAtALowWait() {
        double secs = 60;
        StringBuilder bad = new StringBuilder();
        for (long seed : new long[]{5, 6}) {
            double[][] st = wifi(secs, seed);
            int longOnes = 0;
            for (double[] s : st) if (s[1] - s[0] > 100e3) longOnes++;
            for (long ms : new long[]{5, 10, 20}) {
                for (int kind = 0; kind < 3; kind++) {
                    if (kind == 2 && ms != 5) continue;   // raw PCM comes in 5 ms frames only
                    Run run = new Run(seed);
                    run.tone = true;
                    run.frameUs = ms * 1000;
                    run.opus = kind < 2;
                    run.copies = kind == 1;
                    run.timerLateMs = 0;
                    run.netMs = 4;
                    run.jitterMs = 0.25;
                    run.stalls = st;
                    run.run(secs);
                    Crackles c = Crackles.of(run.played(), RATE);
                    String line = String.format(Locale.US, "seed %d %s %d ms%s: %s; p50 %.1f ms, p99 %.1f ms;"
                                    + " %d stalls (%d long), %d stretched, %d accelerated, %d faded out, %d resyncs,"
                                    + " %d late, %d track underruns, D at the end %.1f ms",
                            seed, run.opus ? "opus" : "pcm", ms, run.copies ? " with copies" : "", c, run.heardMs(0.5),
                            run.heardMs(0.99), st.length, longOnes, run.playout.stretches(), run.playout.accelerated(),
                            run.playout.underruns(), run.playout.hardResyncs(), run.late(), run.out.underruns,
                            run.lastDelayMs);
                    System.out.println("wifi " + line);
                    boolean ok = c.clicks.isEmpty() && c.softGaps() == c.gaps.size() && run.heardMs(0.5) < 125
                            && run.playout.underruns() <= longOnes + 1 && run.playout.hardResyncs() == 0
                            && run.out.underruns == 0;
                    if (!ok) bad.append(line).append('\n');
                }
            }
        }
        assertTrue(bad.toString(), bad.length() == 0);
    }

    /**
     * A Mac's Wi-Fi with AWDL busy (AirDrop for everyone, Handoff, AirPlay), as a ping from one showed it: nothing
     * through for 50 to 80 ms every 460 ms. The stall is in nearly every half second, so D holds it (up to
     * SLOW_WAIT_US): 20 stretches or fewer in a minute, most while D finds its level, instead of 5 a second, each heard in
     * music (with the cap at 30 ms: about 300 stretched and 290 periods left out in 60 s, as the Horizon logged), for
     * about 40 ms more of wait (p50 116 ms against 75).
     */
    @Test
    public void aMacsAwdlStallsAreHeldNotStretchedOver() {
        double secs = 60;
        StringBuilder bad = new StringBuilder();
        for (long seed : new long[]{5, 6}) {
            Rng r = new Rng(seed);
            java.util.List<double[]> v = new java.util.ArrayList<>();
            for (double t = 400e3; t < secs * 1e6; t += 455e3 + 10e3 * r.next()) {
                v.add(new double[]{t, t + 50e3 + 30e3 * r.next()});
            }
            for (long ms : new long[]{5, 20}) {
                Run run = new Run(seed);
                run.tone = true;
                run.frameUs = ms * 1000;
                run.opus = ms != 5;
                run.timerLateMs = 0;
                run.netMs = 4;
                run.jitterMs = 0.25;
                run.stalls = v.toArray(new double[0][]);
                run.run(secs);
                Crackles c = Crackles.of(run.played(), RATE);
                String line = String.format(Locale.US, "seed %d %d ms: %s; p50 %.1f ms, %d stretched, %d accelerated,"
                                + " %d faded out, %d track underruns, D at the end %.1f ms", seed, ms, c,
                        run.heardMs(0.5), run.playout.stretches(), run.playout.accelerated(), run.playout.underruns(),
                        run.out.underruns, run.lastDelayMs);
                System.out.println("awdl " + line);
                boolean ok = c.clicks.isEmpty() && run.playout.stretches() <= 25 && run.playout.accelerated() <= 25
                        && run.out.underruns == 0 && run.heardMs(0.5) < 170;
                if (!ok) bad.append(line).append('\n');
            }
        }
        assertTrue(bad.toString(), bad.length() == 0);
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

    /**
     * A network that starts losing while the sound plays, with 4 to 5 ms of jitter (luch-recv's
     * a_copy_on_its_way_is_waited_for_when_losses_begin): the frames right behind a lost one are here before its turn,
     * its copy (two packets later) a few ms after. Each lost frame is to be played from its copy.
     */
    @Test
    public void aCopyOnItsWayIsWaitedForWhenLossesBegin() {
        for (double even : new double[]{4, 5}) {
            Run run = new Run(7);
            run.opus = true;
            run.copies = true;
            run.timerLateMs = 0;
            run.netMs = 1;
            run.evenMs = even;
            run.loss = 0.03;
            run.lossFromS = 5;
            run.run(8);
            String log = String.format(Locale.US, "jitter up to %.0f ms: %d lost, %d repaired; ", even, run.lost,
                    run.red.repaired()) + run.log() + String.format(Locale.US, ", heard p99 %.1f ms", run.heardMs(0.99));
            report(run);
            System.out.println(log);
            assertTrue(log, run.lost > 10);
            assertEquals(log, run.lost, run.red.repaired());
            assertEquals(log, 0, run.out.underruns);
        }
    }

    /**
     * Packets reordered on the way (up to 8 ms more on the way, 5 ms apart), none lost: a gap in the numbers that the
     * next packet fills is no loss, and D does not wait for copies.
     */
    @Test
    public void reorderedPacketsAreNoLossForTheCopiesWait() {
        Run plain = new Run(7), red = new Run(7);
        for (Run run : new Run[]{plain, red}) {
            run.opus = true;
            run.timerLateMs = 0;
            run.netMs = 1;
            run.evenMs = 8;
        }
        red.copies = true;
        plain.run(20);
        red.run(20);
        String log = red.log() + " / without copies: " + plain.log();
        System.out.println("reordered: " + log);
        assertEquals(log, 0, red.red.waitUs(20_000_000));
        assertEquals(log, plain.lastDelayMs, red.lastDelayMs, 0.5);
    }
}
