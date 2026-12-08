// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import java.util.Arrays;

/**
 * When to play sound that comes without a group (D = 0 in the packets, PROTOCOL.md 4): at {@code pts + D} as for a
 * group, but with the sender's clock taken from the packets' arrival instead of clock exchanges, and D chosen here, from
 * the jitter this receiver sees. The same target as luch-recv's playout (playout.rs) and the web receiver's
 * (docs/audio.md); ArrivalPlayout keeps to it.
 *
 * <p>The arrival of a packet is its pts on the sender's clock, plus the way, plus how late this one is. The floor of
 * {@code arrival − pts} (the fastest packets of each second) is the way; its slope is the sender's clock against this
 * one (20 to 100 ppm on real crystals), which a fit over the last half minute follows. A packet's lateness is how far
 * it came above that line; packets that come together are one arrival, as late as the latest of them. A floor that no
 * packet comes within 2 ms of for half a second (a longer way for good) goes up to the least of them.
 *
 * <p>D covers the larger of the 95th percentile of the last 2 s's lateness and, as WebRTC's NetEq keeps it, the 95th
 * percentile of the latest arrival of each half second over the last 30 s (the fourth latest of 60), the first never
 * more than 30 ms, the second never more than 80 (150 for sound alone, SLOW_WAIT_US); then the output's own path (the track's buffer and what is behind it), the wait for redundant copies and the
 * decoder (at most 50 ms) and a margin. A Wi-Fi link that stalls for 40 to 80 ms every second or so (a Mac's AWDL:
 * every 460 ms) has a stall in most half seconds, so D covers them; one late packet or one long stall a minute is in too few, and is
 * stretched over and caught up instead of kept as a delay (the minute-long holds of late packets and stalls before
 * kept the sound 250 to 300 ms behind on a Mac's Wi-Fi). D rises at once and falls by at most 1 % of the time passed
 * (10 ms a second), which the playout follows by leaving out periods of the sound. Pure code: the simulator runs it
 * against a drifting sender.
 */
public final class ArrivalSchedule {
    static final long BUCKET_US = 1_000_000;
    static final int BUCKETS = 30;
    /** The lateness quantile's window (µs). */
    static final long WINDOW_US = 2_000_000;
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
     * The network's lateness over a longer memory, as NetEq keeps it: the latest arrival of each SLOT_US, the last
     * SLOTS of them (30 s), and their 95th percentile: the fourth latest (none while there are fewer than four).
     */
    static final long SLOT_US = 500_000;
    static final int SLOTS = 60;
    /** The floor goes up when no packet has come within this of it for SLOT_US (µs). */
    static final long REBASE_US = 2_000;
    /**
     * The network's part of D is never more than this: what a longer stall leaves is stretched over, then caught up.
     * ITU-R BT.1359 allows sound up to about 100 ms behind the picture before it is noticed; the output's path comes on
     * top.
     */
    static final long MAX_WAIT_US = 30_000;
    /**
     * The half seconds' percentile may hold more: it rises only when a stall is in nearly every half second, as a
     * Mac's AWDL (AirDrop, Handoff, AirPlay) takes its Wi-Fi away for 50 to 80 ms every 460 ms, and there every stall
     * stretched over and caught up again is heard in music, 5 to 7 times a second (a tone hides it). With a picture,
     * up to 80 ms, the sound then up to about 130 ms behind it, within what BT.1359 finds acceptable; sound alone,
     * up to 150 ms. One stall in a minute is in too few half seconds to raise it.
     */
    public static final long SLOW_WAIT_US = 80_000, ALONE_WAIT_US = 150_000;
    /** How fast D falls, a share of the time passed (1 %: 10 ms a second). */
    static final double SHRINK = 0.01;
    /** A rise of D by more than this is counted ({@link #rises}). */
    static final long RISE_US = 2_000;
    /** The quantile in use: QUANTILE, or another for measuring (a debug build's files/audio_quantile). */
    private double quantile = QUANTILE;
    /** Beyond the jitter and the output path: the loop's 2 ms wake-ups and a decoder's own time. */
    static final long MARGIN_US = 3_000;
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
    private long[] lateAt = new long[1024];
    private int[] lateUs = new int[1024];
    private int lateHead, lateCount;
    private int[] sorted = new int[0];
    /**
     * Whether the lateness window or the slots changed since they were last sorted: the loop ticks every turn (up to
     * every 2 ms), packets come every 5 ms, and sorting 2 s of them each tick was a tenth of the audio thread.
     */
    private boolean changed = true;
    private int sorts;
    /** The latest arrival of each of the last SLOTS slots: when the slot began, how late (µs); slotCount of them. */
    private final long[] slotAt = new long[SLOTS], slotLate = new long[SLOTS];
    private int slotHead, slotCount;
    /** Since when no packet has come within REBASE_US of the floor (-1: one has), and the least late of them. */
    private long rebaseSince = -1, rebaseLeast;
    /**
     * How far the floor went up above the line (µs): the fit's seconds are left as they are (their slope is the
     * clocks' drift), and the floor comes down at once to any packet that comes below it.
     */
    private double liftUs;
    private double delayUs = -1;
    private long lastTick = -1;
    private int rises, resets, rebases;
    private double quantileUs, slowUs;
    /** The most the half seconds' percentile holds: SLOW_WAIT_US, or ALONE_WAIT_US for sound alone. */
    private final long slowCapUs;

    public ArrivalSchedule() {
        this(SLOW_WAIT_US);
    }

    /** {@code slowCapUs}: SLOW_WAIT_US with a picture, ALONE_WAIT_US for sound alone. */
    public ArrivalSchedule(long slowCapUs) {
        this.slowCapUs = slowCapUs;
    }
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
        long lateness = Math.round(rel - lineUs(pts) - liftUs);
        if (lateness < 0 && liftUs > 0) {
            double down = Math.min(liftUs, -lateness);
            liftUs -= down;
            lateness += Math.round(down);
        }
        lateness -= rebase(arrivalUs, lateness);
        addLateness(arrivalUs, lateness);
        return pts;
    }

    /**
     * A network slower for good (a longer way, a sender that paused and went on with its pts): no packet has come
     * within REBASE_US of the floor for SLOT_US. The floor goes up to the least of them, and what was measured above
     * the old one comes down with it; else, with D capped, every packet would be later than it. Returns how far it
     * went up (µs).
     */
    private long rebase(long at, long lateness) {
        if (lateness <= REBASE_US) {
            rebaseSince = -1;
            return 0;
        }
        if (rebaseSince < 0) {
            rebaseSince = at;
            rebaseLeast = lateness;
            return 0;
        }
        rebaseLeast = Math.min(rebaseLeast, lateness);
        if (at - rebaseSince < SLOT_US) return 0;
        long up = rebaseLeast;
        rebaseSince = -1;
        rebases++;
        liftUs += up;
        int n = lateAt.length;
        for (int i = 0; i < lateCount; i++) {
            int j = (lateHead - lateCount + i + n) % n;
            lateUs[j] = (int) Math.max(0, lateUs[j] - up);
        }
        for (int i = 0; i < slotCount; i++) slotLate[i] = Math.max(0, slotLate[i] - up);
        changed = true;
        return up;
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
        slotHead = slotCount = 0;
        changed = true;
        rebaseSince = -1;
        liftUs = 0;
        delayUs = -1;
        lastTick = -1;
        pathHoldUs = -1;
    }

    /** Whether the first half second is in: D and the line can be used. */
    public boolean ready() {
        return firstArrival >= 0 && lastTick >= 0 && delayUs >= 0;
    }

    /**
     * Once per loop: works out the need from the lateness of the last seconds, {@code pathUs} (what the output adds:
     * hearNs − now) and {@code extraUs} (a wait for redundant copies, when they repair losses, and the decoder's lag),
     * and moves D: up at once, down by at most SHRINK of the time passed.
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
        needUs = coverUs() + Math.max(0, pathUs) + MARGIN_US + Math.min(MAX_EXTRA_US, Math.max(0, extraUs));
        if (delayUs < 0) {
            delayUs = needUs;
            return;
        }
        double shrunk = delayUs - SHRINK * dt * 1e6;
        if (needUs > delayUs + RISE_US) rises++;
        delayUs = Math.max(needUs, shrunk);
    }

    /** D now (µs). */
    public long delayUs() {
        return Math.max(0, Math.round(delayUs));
    }

    /** Local µs at which a packet of sender time {@code senderUs} arrives at the earliest (the floor). */
    public long floorUs(long senderUs) {
        return senderUs + Math.round(lineUs(senderUs) + liftUs);
    }

    /** Local µs at which sender time {@code senderUs} arrives at the floor: where pts + D is heard is localUs(pts + D). */
    public long localUs(long senderUs) {
        return floorUs(senderUs);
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

    private void addLateness(long at, long lateness) {
        changed = true;
        // The slot's latest arrival.
        int lastSlot = (slotHead - 1 + SLOTS) % SLOTS;
        if (slotCount > 0 && at - slotAt[lastSlot] < SLOT_US) {
            slotLate[lastSlot] = Math.max(slotLate[lastSlot], lateness);
        } else {
            slotAt[slotHead] = at;
            slotLate[slotHead] = lateness;
            slotHead = (slotHead + 1) % SLOTS;
            slotCount = Math.min(SLOTS, slotCount + 1);
        }
        int last = (lateHead - 1 + lateAt.length) % lateAt.length;
        if (lateCount > 0 && at - lateAt[last] < TOGETHER_US) {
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
        while (lateCount > 0 && nowUs - lateAt[(lateHead - lateCount + n) % n] > WINDOW_US) {
            lateCount--;
            changed = true;
        }
        if (!changed) return;   // the same window: the same answers
        changed = false;
        if (lateCount > 0) {
            if (sorted.length < lateCount) sorted = new int[lateAt.length];
            for (int i = 0; i < lateCount; i++) sorted[i] = lateUs[(lateHead - lateCount + i + n) % n];
            Arrays.sort(sorted, 0, lateCount);
            sorts++;
            quantileUs = sorted[Math.min(lateCount - 1, (int) Math.ceil(quantile * lateCount) - 1)];
        }
        // The 95th percentile of the slots' latest: of 60, the fourth latest.
        int rank = SLOTS - 1 - (int) Math.round((SLOTS - 1) * QUANTILE);
        if (slotCount > rank) {
            long[] w = Arrays.copyOf(slotLate, slotCount);
            Arrays.sort(w);
            slowUs = w[slotCount - 1 - rank];
        } else {
            slowUs = 0;
        }
    }

    /** The lateness D covers (the larger of the quantile and the slots'), ms. */
    public double jitterMs() {
        return Math.max(quantileUs, slowUs) / 1000.0;
    }

    /** Measures with another quantile of the last 2 s's lateness than QUANTILE (0.5 to 1). */
    public void setQuantile(double q) {
        if (q >= 0.5 && q <= 1) {
            quantile = q;
            changed = true;
        }
    }

    /** How many times the window's lateness was sorted (for a test of what a tick costs). */
    int sorts() {
        return sorts;
    }

    public double quantile() {
        return quantile;
    }

    /** The output's path D covers now (its recent peak), ms. */
    public double pathMs() {
        return pathUs / 1000.0;
    }

    /**
     * The lateness D covers now: the larger of the 2 s quantile, at most {@link #MAX_WAIT_US}, and the slots' 95th
     * percentile, at most the slow cap, µs.
     */
    public long coverUs() {
        return Math.round(Math.max(0, Math.max(Math.min(MAX_WAIT_US, quantileUs), Math.min(slowCapUs, slowUs))));
    }

    /** D now, ms. */
    public double delayMs() {
        return Math.max(0, delayUs) / 1000.0;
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
        return String.format(java.util.Locale.US, "D %.1f ms: jitter p%s of 2 s %.1f, of the half seconds' latest"
                        + " over 30 s %.1f (at most %.0f and %.0f), output %.1f, copies and decoder %.1f, margin %.1f",
                delayMs(), new java.text.DecimalFormat("0.##",
                        java.text.DecimalFormatSymbols.getInstance(java.util.Locale.US)).format(quantile * 100),
                quantileUs / 1000, slowUs / 1000, MAX_WAIT_US / 1000.0, slowCapUs / 1000.0, pathUs / 1000.0, extraUs / 1000.0,
                MARGIN_US / 1000.0);
    }

    /** How often D rose by more than 2 ms after the start (each taken as a stretch of the sound). */
    public int rises() {
        return rises;
    }

    /** How often the floor went up: a network slower for good. */
    public int rebases() {
        return rebases;
    }

    /** Timelines started over: packets suddenly a second or more off the line. */
    public int resets() {
        return resets;
    }
}
