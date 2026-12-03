// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * When to play sound that comes without a group (D = 0 in the packets, PROTOCOL.md 4): at {@code pts + D} as for a
 * group (AudioPlayout), but with the sender's clock taken from the packets' arrival instead of clock exchanges, and D
 * chosen here, from the jitter this receiver sees.
 *
 * <p>The arrival of a packet is its pts on the sender's clock, plus the way, plus how late this one is. The floor of
 * {@code arrival − pts} (the fastest packets of each second) is the way; its slope is the sender's clock against this
 * one (20 to 100 ppm on real crystals), which a fit over the last half minute follows. A packet's lateness is how far
 * it came above that line; packets that come together are one arrival, as late as the latest of them. D is then what
 * 95 % of the last ten seconds' arrivals need to be in time (or more, for a minute, after a packet later than that, up
 * to 5 ms more after one run of them; or after a stall of the network, its length), plus the output's own path (the
 * track's buffer and what is behind it) and a margin: the same rule as a group's {@code need_ms} (PROTOCOL.md 4k).
 *
 * <p>D rises at once when more is needed, and half as far again as it had to rise, since jitter that grows tends to
 * grow on: one jump, which the playout takes as whole pitch periods of the sound (Stretch). It falls slowly by itself:
 * once it has been well over what is needed for ten seconds, the schedule glides back by 0.5 ms a second, which the
 * playout follows with single dropped frames (inaudible), so a calmer network gives its latency back without a sound.
 * More than 100 ms over the need (after a stall of the network or of the device) it goes down in one step instead, a
 * fade, rather than minutes of glide. D never covers more than 100 ms of
 * jitter (250 ms for a stall), nor more than 50 ms for redundant copies and the decoder: later than that, a lost moment
 * of sound is better than the sound that far behind the picture. Pure code:
 * the simulator runs it against a drifting sender.
 */
public final class ArrivalSchedule {
    static final long BUCKET_US = 1_000_000;
    static final int BUCKETS = 30;
    static final long WINDOW_US = 10_000_000, RECENT_US = 500_000;
    static final double QUANTILE = 0.95;
    /**
     * Packets closer together than this came at once (a sender that sends the four 5 ms frames of a 20 ms buffer
     * together, a burst after a stall or after the start): one arrival for the quantile, as late as the latest of them
     * (the first), which is the one the playout must wait for. Counted one by one, the three right behind it would push
     * it out of the quantile: PCM's first frame of each four is a quarter of the packets, and p95 over packets covered
     * only its 80th percentile. The floor is still every packet's.
     */
    static final long TOGETHER_US = 500;
    /**
     * What D covers beyond the quantile. RECENT_WORST: the worst lateness of the last half second. LATE_HOLD (as the
     * Mac and Windows receivers): a packet later than the quantile raises it to its lateness, and a stall of the
     * network to its length, held 60 s; one run of late packets at most {@link #HOLD_MAX_US} past the quantile.
     * QUANTILE_ONLY: nothing.
     */
    public static final int RECENT_WORST = 0, LATE_HOLD = 1, QUANTILE_ONLY = 2;
    static final long HOLD_US = 60_000_000;
    /**
     * The most one run of late packets is held past the quantile, and how soon another must come for more. What was
     * late once comes again (a sender's timer, its card's periods); a lateness beyond that in one run is a stall's.
     */
    static final long HOLD_MAX_US = 5_000, AGAIN_US = 1_000_000;
    /**
     * A stall of the network is held as long, up to this. Over 15 minutes of a Mac's Wi-Fi, stalls were 40 to 80 ms
     * most of the time, one in ten 150 ms or more, one in a hundred 250 ms or more (up to 420): those are rare enough
     * to run dry for, rather than to keep the sound that far behind for a minute.
     */
    static final long STALL_MAX_US = 250_000;
    private int mode = LATE_HOLD;
    /**
     * What is held, of late packets and stalls, over the last HOLD_US: {when, µs}, each later one less than the one
     * before (one no more than a later one's is of no more use); the first is what D covers.
     */
    private final ArrayDeque<long[]> holds = new ArrayDeque<>();
    private double holdUs;
    /**
     * The packets that came last, one after another with less than half a packet between them (a burst, however
     * slowly it is read): when the last came, how many, the most late of them, how far they took the pts on; how long
     * nothing came before them, and how far the arrival before had taken the pts on (the sound that quiet was covered by).
     */
    private long arrivalAt = Long.MIN_VALUE, arrivalLate, arrivalSound, arrivalQuiet, arrivalCovered;
    private int arrivalPackets;
    /** A packet's length: the least step of the pts seen (one lost doubles a step, never halves one). */
    private long packetUs = Long.MAX_VALUE;
    /** The last runs of packets later than the hold's cap: when each ended, the latest of it; whether one goes on. */
    private final long[] runAt = new long[16], runPeak = new long[16];
    private int runs;
    private boolean afterBeyond;

    public ArrivalSchedule() {
        Arrays.fill(runAt, Long.MIN_VALUE / 2);
    }
    /** The quantile in use: QUANTILE, or another for measuring (a debug build's files/audio_quantile). */
    private double quantile = QUANTILE;
    /** Beyond the quantile and the output path: the loop's 2 ms wake-ups and a decoder's own time. */
    static final long MARGIN_US = 3_000;
    /** Put on top when D rises, so that the next small rise is no jump. */
    static final long HEADROOM_US = 2_000;
    /** D falls once it is this much over the need, for {@link #FALL_AFTER_US}, by {@link #GLIDE} a second. */
    static final long FALL_SLACK_US = 4_000, FALL_AFTER_US = 10_000_000;
    static final double GLIDE = 5e-4;
    static final long STEP_DOWN_US = 100_000, MAX_JITTER_US = 100_000;
    /** The most of the wait for copies and a decoder's lag that D covers. */
    static final long MAX_EXTRA_US = 50_000;
    /** Half a second of packets before the first D: what the session's start drops anyway. */
    static final long READY_US = 500_000;
    static final double MAX_SLOPE = 1e-3;
    /** A packet this far off the line is from another timeline (a sender restarted): start again. */
    static final long JUMP_US = 1_000_000;

    private long lastPts = Long.MIN_VALUE;
    private long firstArrival = -1;
    // The line: arrival floor = pts + c + k·(pts − ref).
    private double c = Double.MAX_VALUE, k;
    private long ref;
    private boolean haveLine;
    private final long[] minRel = new long[BUCKETS], minPts = new long[BUCKETS];
    private int buckets, head;
    private long bucketStart = -1, curMinRel = Long.MAX_VALUE, curMinPts;
    // Lateness of the last WINDOW_US of packets.
    private long[] lateAt = new long[4096];
    private int[] lateUs = new int[4096];
    private int lateHead, lateCount;
    private int[] sorted = new int[0];
    private long delayUs = -1;
    private double glideUs;
    private long fallSince = -1, lastTick = -1;
    private int rises, resets, steps;
    private double quantileUs, medianUs, recentMaxUs;
    private long needUs, pathUs, extraUs;
    /** The output's path at its recent peak, forgetting 1 ms a second: a path that wobbles moves D once, not each time. */
    private double pathHoldUs = -1;
    static final double PATH_DECAY = 1e-3;

    /**
     * A packet of sound came: its pts (the header's 32 bits) and when it came (local µs). Returns its pts unwrapped
     * to 64 bits, on the sender's clock.
     */
    public long onPacket(int pts32, long arrivalUs) {
        long pts = lastPts == Long.MIN_VALUE ? pts32 & 0xffffffffL : lastPts + (int) (pts32 - (int) lastPts);
        long rel = arrivalUs - pts;
        if (haveLine && Math.abs(rel - lineUs(pts)) > JUMP_US) {
            reset();
            resets++;
            pts = pts32 & 0xffffffffL;
            rel = arrivalUs - pts;
        }
        long step = lastPts == Long.MIN_VALUE ? 0 : Math.max(0, pts - lastPts);
        if (step > 0) packetUs = Math.min(packetUs, step);
        if (lastPts == Long.MIN_VALUE || pts > lastPts) lastPts = pts;
        if (firstArrival < 0) firstArrival = arrivalUs;
        if (bucketStart < 0) bucketStart = arrivalUs;
        if (arrivalUs - bucketStart >= BUCKET_US) {
            closeBucket();
            bucketStart = arrivalUs;
        }
        if (rel < curMinRel) {
            curMinRel = rel;
            curMinPts = pts;
        }
        if (!haveLine && rel < c) c = rel;   // until the first second is in: the floor so far, no slope
        long lateness = Math.round(rel - lineUs(pts));
        arrived(arrivalUs, lateness, step);
        addLateness(arrivalUs, lateness);
        return pts;
    }

    /** Forgets everything (a new timeline): the next packets start over. */
    public void reset() {
        lastPts = Long.MIN_VALUE;
        firstArrival = -1;
        haveLine = false;
        c = Double.MAX_VALUE;
        k = 0;
        buckets = head = 0;
        bucketStart = -1;
        curMinRel = Long.MAX_VALUE;
        lateHead = lateCount = 0;
        holds.clear();
        holdUs = 0;
        arrivalAt = Long.MIN_VALUE;
        packetUs = Long.MAX_VALUE;
        Arrays.fill(runAt, Long.MIN_VALUE / 2);
        afterBeyond = false;
        delayUs = -1;
        glideUs = 0;
        fallSince = lastTick = -1;
        pathHoldUs = -1;
    }

    /** Whether the first half second is in: D and the line can be used. */
    public boolean ready() {
        return firstArrival >= 0 && lastTick >= 0 && delayUs >= 0;
    }

    /**
     * Once per loop: works out the need from the lateness of the last seconds, {@code pathUs} (what the output adds:
     * hearNs − now) and {@code extraUs} (a wait for redundant copies, when they repair losses), and moves D.
     */
    public void tick(long nowUs, long pathUs, long extraUs) {
        if (firstArrival < 0 || nowUs - firstArrival < READY_US) return;
        double dt = lastTick < 0 ? 0 : Math.min(1.0, (nowUs - lastTick) / 1e6);
        lastTick = nowUs;
        quantiles(nowUs);
        pathHoldUs = Math.max(pathUs, pathHoldUs - PATH_DECAY * dt * 1e6);
        pathUs = Math.round(pathHoldUs);
        this.pathUs = pathUs;
        this.extraUs = extraUs;
        // A hold is let go a minute after it came, even while lesser ones come: then D falls as it does.
        while (!holds.isEmpty() && nowUs - holds.peekFirst()[0] > HOLD_US) holds.pollFirst();
        holdUs = holds.isEmpty() ? 0 : holds.peekFirst()[1];
        needUs = coverUs() + Math.max(0, pathUs) + MARGIN_US
                + Math.min(MAX_EXTRA_US, Math.max(0, extraUs));
        long effective = Math.round(delayUs - glideUs);
        if (delayUs < 0 || needUs > effective) {
            delayUs = needUs + HEADROOM_US + (delayUs < 0 ? 0 : Math.min((needUs - effective) / 2, 10_000));
            glideUs = 0;
            fallSince = -1;
            if (effective >= 0) rises++;
            return;
        }
        if (needUs + FALL_SLACK_US < effective) {
            if (fallSince < 0) fallSince = nowUs;
            if (nowUs - fallSince >= FALL_AFTER_US && effective - needUs > STEP_DOWN_US) {
                delayUs = needUs + HEADROOM_US;
                glideUs = 0;
                fallSince = -1;
                steps++;
            } else if (nowUs - fallSince >= FALL_AFTER_US) {
                glideUs = Math.min(delayUs - needUs - HEADROOM_US, glideUs + GLIDE * dt * 1e6);
            }
        } else {
            fallSince = -1;
        }
    }

    /** The D of the packets now (µs): steps up only; what it glides down by is in {@link #localUs}. */
    public long delayUs() {
        return Math.max(0, delayUs);
    }

    /** Local µs at which a packet of sender time {@code senderUs} arrives at the earliest (the floor, no glide). */
    public long floorUs(long senderUs) {
        return senderUs + Math.round(lineUs(senderUs));
    }

    /** Local µs at which sender time {@code senderUs} arrives at the floor, less the glide: where pts + D is heard. */
    public long localUs(long senderUs) {
        return senderUs + Math.round(lineUs(senderUs) - glideUs);
    }

    /** The sender's clock against this one, for the playout's feed-forward (as ClockEstimator.skewPpm / 1e6). */
    public double skew() {
        return 1 / (1 + k) - 1;
    }

    private double lineUs(long pts) {
        return c + k * (pts - ref);
    }

    private void closeBucket() {
        if (curMinRel == Long.MAX_VALUE) return;
        minRel[head] = curMinRel;
        minPts[head] = curMinPts;
        head = (head + 1) % BUCKETS;
        buckets = Math.min(BUCKETS, buckets + 1);
        curMinRel = Long.MAX_VALUE;
        fit();
    }

    /**
     * The line through the seconds' floors: least squares, then again without the seconds that sat more than a
     * millisecond above it (a second without one fast packet: congestion, not the way).
     */
    private void fit() {
        boolean[] use = new boolean[buckets];
        Arrays.fill(use, true);
        for (int pass = 0; pass < 2; pass++) {
            double n = 0, sx = 0, sy = 0, sxx = 0, sxy = 0;
            long x0 = minPts[(head - 1 + BUCKETS) % BUCKETS];
            for (int i = 0; i < buckets; i++) {
                if (!use[i]) continue;
                double x = minPts[i] - x0, y = minRel[i];
                n++;
                sx += x;
                sy += y;
                sxx += x * x;
                sxy += x * y;
            }
            if (n == 0) return;
            double slope = 0;
            double var = sxx - sx * sx / n;
            // A slope only from five seconds on (their pts spread by over a second either way of their mean).
            if (n >= 5 && var / n > 1e12) {
                slope = Math.max(-MAX_SLOPE, Math.min(MAX_SLOPE, (sxy - sx * sy / n) / var));
            }
            double mean = sy / n - slope * sx / n;
            k = slope;
            ref = x0;
            c = mean;
            haveLine = true;
            if (pass == 0) {
                for (int i = 0; i < buckets; i++) use[i] = minRel[i] - lineUs(minPts[i]) <= 1000;
            }
        }
        // The floor, not the middle of the floors: lowered to the lowest second's floor.
        double lowest = Double.MAX_VALUE;
        for (int i = 0; i < buckets; i++) lowest = Math.min(lowest, minRel[i] - lineUs(minPts[i]));
        c += Math.min(0, lowest);
    }

    /** Notes a packet {@code lateness} late, which took the pts on by {@code step}, in its arrival. */
    private void arrived(long at, long lateness, long step) {
        long apart = packetUs == Long.MAX_VALUE ? TOGETHER_US : Math.max(TOGETHER_US, packetUs / 2);
        if (arrivalAt != Long.MIN_VALUE && at - arrivalAt < apart) {
            arrivalPackets++;
            arrivalLate = Math.max(arrivalLate, lateness);
            arrivalSound += step;
        } else {
            arrivalQuiet = arrivalAt == Long.MIN_VALUE ? 0 : at - arrivalAt;
            arrivalCovered = arrivalAt == Long.MIN_VALUE ? 0 : arrivalSound;
            arrivalPackets = 1;
            arrivalLate = lateness;
            arrivalSound = step;
        }
        arrivalAt = at;
    }

    private void addLateness(long at, long lateness) {
        int last = (lateHead - 1 + lateAt.length) % lateAt.length;
        boolean together = lateCount > 0 && at - lateAt[last] < TOGETHER_US;
        if (mode == LATE_HOLD && lastTick >= 0) {
            hold(at, lateness);
            stall(at);
        }
        if (together) {
            // Came with the one before: one arrival, as late as the latest of them.
            lateAt[last] = at;
            lateUs[last] = Math.max(lateUs[last], clamp(lateness));
            return;
        }
        if (lateCount == lateAt.length) {
            // Full: older than the window goes; if it is all in the window, the ring grows.
            int oldest = (lateHead - lateCount + lateAt.length) % lateAt.length;
            if (at - lateAt[oldest] < WINDOW_US) grow();
            else lateCount--;
        }
        lateAt[lateHead] = at;
        lateUs[lateHead] = clamp(lateness);
        lateHead = (lateHead + 1) % lateAt.length;
        lateCount++;
    }

    /**
     * A packet later than the quantile is held, up to {@link #HOLD_MAX_US} past it. Beyond that only a lateness that
     * came twice within {@link #AGAIN_US}, in two runs of such packets (the second highest run's peak): what a stall
     * held comes in one run, however slowly it is read, while jitter that grew brings many, and D must follow it at
     * once, not as the quantile does over seconds.
     */
    private void hold(long at, long lateness) {
        double cap = quantileUs + HOLD_MAX_US, held = Math.min(lateness, cap);
        boolean beyond = lateness > cap;
        if (beyond) {
            if (!afterBeyond) runs = (runs + 1) % runAt.length;   // a new run
            if (!afterBeyond || lateness > runPeak[runs]) runPeak[runs] = lateness;
            runAt[runs] = at;
            long top = 0, second = 0;
            for (int i = 0; i < runAt.length; i++) {
                if (at - runAt[i] > AGAIN_US) continue;
                if (runPeak[i] > top) {
                    second = top;
                    top = runPeak[i];
                } else {
                    second = Math.max(second, runPeak[i]);
                }
            }
            held = Math.max(held, second);
        }
        afterBeyond = beyond;
        if (lateness > quantileUs) keep(at, Math.round(Math.min(held, MAX_JITTER_US)));
    }

    /**
     * A stall: a Wi-Fi link that stops sending for a while, then sends all it kept at once. The sound runs dry, and
     * those of the burst are one run of late packets, held only {@link #HOLD_MAX_US} past the quantile; but a stall
     * comes again, as long or less. So its length is held as a late packet's lateness is, and the stalls after it are
     * played through. It lasted no longer than the quiet before the burst, nor than the burst's lateness and a packet
     * (the first one held up may have been sent up to a packet after it began), and the next as long may begin just as
     * one is sent: that much is held. It is a stall when several packets come at once after nothing came for longer
     * than the sound the last arrival brought, a late packet's hold and a packet: a shorter one cannot be told from a
     * packet late on its own, which the next follows closely.
     */
    private void stall(long at) {
        if (arrivalPackets < 2 || packetUs == Long.MAX_VALUE) return;
        if (arrivalQuiet - arrivalCovered <= quantileUs + HOLD_MAX_US + packetUs) return;
        keep(at, Math.min(STALL_MAX_US, Math.min(arrivalQuiet, arrivalLate + packetUs)));
    }

    /** Holds {@code us} from {@code at} on, for HOLD_US. */
    private void keep(long at, long us) {
        while (!holds.isEmpty() && holds.peekLast()[1] <= us) holds.pollLast();
        holds.addLast(new long[]{at, us});
        holdUs = holds.peekFirst()[1];
    }

    private static int clamp(long v) {
        return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, v));
    }

    private void grow() {
        int n = lateAt.length;
        long[] a = new long[2 * n];
        int[] b = new int[2 * n];
        for (int i = 0; i < lateCount; i++) {
            int from = (lateHead - lateCount + i + n) % n;
            a[i] = lateAt[from];
            b[i] = lateUs[from];
        }
        lateAt = a;
        lateUs = b;
        lateHead = lateCount % (2 * n);
    }

    private void quantiles(long nowUs) {
        int n = lateAt.length;
        while (lateCount > 0 && nowUs - lateAt[(lateHead - lateCount + n) % n] > WINDOW_US) lateCount--;
        if (lateCount == 0) return;
        if (sorted.length < lateCount) sorted = new int[lateAt.length];
        for (int i = 0; i < lateCount; i++) sorted[i] = lateUs[(lateHead - lateCount + i + n) % n];
        Arrays.sort(sorted, 0, lateCount);
        quantileUs = sorted[Math.min(lateCount - 1, (int) Math.ceil(quantile * lateCount) - 1)];
        medianUs = sorted[lateCount / 2];
        recentMaxUs = Integer.MIN_VALUE;
        for (int i = lateCount - 1; i >= 0; i--) {
            int at = (lateHead - lateCount + i + n) % n;
            if (nowUs - lateAt[at] > RECENT_US) break;
            recentMaxUs = Math.max(recentMaxUs, lateUs[at]);
        }
    }

    /** The quantile of lateness above the floor (QUANTILE, or the one set), ms. */
    public double jitterMs() {
        return quantileUs / 1000.0;
    }

    /** Measures with another quantile of lateness than QUANTILE (0.5 to 1). */
    public void setQuantile(double q) {
        if (q >= 0.5 && q <= 1) quantile = q;
    }

    public double quantile() {
        return quantile;
    }

    /** The output's path D covers now (its recent peak), ms. */
    public double pathMs() {
        return pathUs / 1000.0;
    }

    /**
     * The lateness D covers now (the quantile, or beyond it by {@link #mode}; capped at {@link #MAX_JITTER_US}, a
     * stall's at {@link #STALL_MAX_US}), µs.
     */
    public long coverUs() {
        return Math.round(Math.max(0, Math.max(Math.min(MAX_JITTER_US, quantileUs), beyondUs())));
    }

    /** What D covers beyond the quantile, by {@link #mode}, µs. */
    private double beyondUs() {
        return mode == RECENT_WORST ? Math.min(MAX_JITTER_US, recentMaxUs) : mode == LATE_HOLD ? holdUs : 0;
    }

    /** Measures with another rule beyond the quantile ({@link #RECENT_WORST}, {@link #LATE_HOLD}, {@link #QUANTILE_ONLY}). */
    public void setMode(int mode) {
        if (mode >= RECENT_WORST && mode <= QUANTILE_ONLY) this.mode = mode;
    }

    public int mode() {
        return mode;
    }

    /** The playout delay in use now (D less the glide), ms. */
    public double delayMs() {
        return (delayUs - glideUs) / 1000.0;
    }

    /** What D must at least be now, ms. */
    public double needMs() {
        return needUs / 1000.0;
    }

    /** The sender's clock against this one from the arrivals' slope, ppm (positive: the sender's runs fast). */
    public double driftPpm() {
        return skew() * 1e6;
    }

    /** What the need is made of, for the log. */
    public String explain() {
        return String.format(java.util.Locale.US, "D %.1f ms: jitter p%s %.1f, beyond it (%s) %.1f, output %.1f,"
                + " copies and decoder %.1f, margin %.1f", delayMs(),
                new java.text.DecimalFormat("0.##", java.text.DecimalFormatSymbols.getInstance(java.util.Locale.US))
                        .format(quantile * 100), quantileUs / 1000,
                mode == RECENT_WORST ? "worst of 0.5 s" : mode == LATE_HOLD ? "late or stall held 60 s" : "none", beyondUs() / 1000, pathUs / 1000.0,
                extraUs / 1000.0, MARGIN_US / 1000.0);
    }

    /** How often D had to rise after the start (each a fade in the sound). */
    public int rises() {
        return rises;
    }

    /** How often D went down in one step (each a fade). */
    public int steps() {
        return steps;
    }

    /** Timelines started over: packets suddenly a second or more off the line. */
    public int resets() {
        return resets;
    }
}
