// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import java.util.Map;
import java.util.TreeMap;

/**
 * Plays sound that comes without a group (D = 0 in the packets, PROTOCOL.md 4) at {@code pts + D}, D the
 * ArrivalSchedule's: the same algorithm as luch-recv's playout (playout.rs) and the web receiver's, see docs/audio.md.
 * A group's sound is AudioPlayout's.
 *
 * <ul>
 * <li><b>Keeping to D.</b> Before each chunk is played the time its first frame will be heard is compared with
 * {@code pts + D}. A PI controller turns the error into a rate of single frames to drop or repeat, at most 0.1 %
 * (inaudible), with the drift already known fed forward; each one is spread over 20 ms by reading the sound a quarter
 * frame faster or slower, so even a pure tone keeps its phase. Later than D by a whole period of the sound and 1 ms,
 * one period (10 to 15 ms) is left out, cross-faded, at most every 100 ms (every 30 ms beyond 50 ms late): NetEq's
 * "accelerate". Beyond 120 ms late it skips at once, cross-faded; too soon by 20 ms, it fades out and waits in
 * silence.</li>
 * <li><b>A chunk not there in time.</b> With nothing at all here (a stall, or a loss with nothing after it yet), the
 * sound is stretched a whole period at a time from the sound before it (NetEq's "expand"), and the chunk still to come
 * is held: what comes is played, not dropped, and what the stretch added is caught up by leaving periods out. With
 * chunks after it here, it is concealed for its own length and skipped. The concealment repeats a stretch 10 to 15 ms
 * back that matches the last 5 ms, at full level for 30 ms, then fading out by 90 ms, when the sound stops (an
 * underrun) to start again at D. The sound that goes into a continuation is blended into it over 2 ms, and the
 * continuation into the next real chunk. Within 40 ms (or a chunk) of a start a stall fades out instead: the history
 * is then the decoder's first milliseconds and the fade in, and a stretch of it repeats a step every period.</li>
 * <li><b>No step.</b> The gain moves by 1/240 a frame at most: every start, stop, skip and concealment's fade takes
 * 5 ms or more, every jump is a cross-fade.</li>
 * </ul>
 *
 * <p>The output is fed 5 ms at a time up to the frames the caller keeps in it. Pure code on 16-bit interleaved PCM;
 * the simulator runs exactly this against fake outputs.
 */
public final class ArrivalPlayout {
    static final double KP = 0.1, KI = 0.005;   // s⁻¹, s⁻²
    /** The most frames dropped or repeated: 0.1 %. */
    static final double MAX_RATE = 0.001;
    /** Below this error the proportional term rests (ns): the measurement's own noise. */
    static final long DEAD_NS = 200_000;
    /** Too soon by more than this, the playout fades out and waits in silence (ns). */
    static final long EARLY_NS = 20_000_000;
    /** Later than this, it skips at once, cross-faded (ns), rather than leaving out periods. */
    static final long HARD_LATE_NS = 120_000_000;
    /**
     * At most one period left out this often (ns) while the sound is late by less than FAST_NS; beyond it, every
     * ACCEL_FAST_NS. A period is left out when the sound is late by more than one and ACCEL_MARGIN_NS.
     */
    static final long ACCEL_EVERY_NS = 100_000_000, ACCEL_FAST_NS = 30_000_000, FAST_NS = 50_000_000,
            ACCEL_MARGIN_NS = 1_000_000;
    /** A dropped or repeated frame is spread over this many 5 ms frames (20 ms). */
    static final int SLIDE = 4;
    /** A sequence this far off the last is a new stream (the sender started again). */
    static final long NEW_STREAM = 2_000;

    /** Told, for each chunk as it starts to play, how long after its arrival it is heard (ms). */
    public interface Heard {
        void heard(double ms);
    }

    private static final class Chunk {
        final long pts, arrivalNs;
        final short[] pcm;

        Chunk(long pts, long arrivalNs, short[] pcm) {
            this.pts = pts;
            this.arrivalNs = arrivalNs;
            this.pcm = pcm;
        }
    }

    private final int rate, ch;
    /**
     * Frames: of one 5 ms frame for the output (also the gain's fastest fade, and the match), of the history kept for
     * the concealment (20 ms), of its lags (10 to 15 ms: some whole number of pitch periods of any voice or note), of
     * a continuation's splice (2 ms), of concealment before the sound stops (90 ms), of real sound since a start
     * before a stall is stretched over (40 ms).
     */
    private final int frame, history, minLag, maxLag, splice, starve, heardMin;
    private final TreeMap<Long, Chunk> queue = new TreeMap<>();
    /** The next chunk to play; -1 until started, and after an underrun. */
    private long next = -1;
    private long lastSeq = Long.MIN_VALUE;
    /** Sound decided and not yet in the output, interleaved, from fifo[fHead], fLen samples. */
    private short[] fifo = new short[0];
    private int fHead, fLen;
    /** The frame put out just before the fifo's first. */
    private final short[] prev;
    /** The sound as decoded or concealed, before any gain: the last {@link #history} frames, hLen samples. */
    private final short[] hist;
    private int hLen;
    /** Frames concealed in a row; frames of real sound since the start; the concealment's continuation. */
    private int concealedRun, heardRun;
    /** The lag the concealment run goes on with. */
    private double runLag = Double.NaN;
    private short[] tail = new short[0];
    /** The gain the sound goes into the fifo with; frames left out of the next chunk's start. */
    private double gain;
    private int trim;
    private double integral, s, acc, frac, dir;
    private int slide;
    private long lastCtlNs = Long.MIN_VALUE, lastAccelNs = Long.MIN_VALUE;
    /** The last chunk's frames: how long a chunk that never came is. */
    private int packet;
    /** A 5 ms frame made for the output and not taken by it yet. */
    private final short[] pending;
    /** lag()'s: the match's weights, the history summed to one channel, the score of each lag. */
    private final double[] weights, monoBuf, scores;
    private int pendingFrames;
    private double framesPerSecond, skew;
    private long delayUs;
    private int skipK, skipN, silenceN;
    private int plc, stretched, accelerated, underruns, resyncs, late, overflow, dropped, repeated;
    private long lastHardSeq = -1, lastHardErrorNs;
    private double lastErrorNs;
    private Heard onHeard;

    public ArrivalPlayout(int rate, int channels) {
        this.rate = rate;
        this.ch = Math.max(1, channels);
        frame = rate / 200;
        history = 4 * frame;
        minLag = 2 * frame;
        maxLag = 3 * frame;
        splice = rate / 500;
        starve = 18 * frame;
        heardMin = 8 * frame;
        packet = frame;
        prev = new short[ch];
        hist = new short[history * ch];
        pending = new short[frame * ch];
        weights = new double[frame];
        for (int j = 0; j < frame; j++) {
            double w = (j + 1) / (double) frame;
            weights[j] = w * w;
        }
        monoBuf = new double[history];
        scores = new double[maxLag - minLag + 1];
    }

    /** The sender's frame length (start.audio.frame_ms), µs: how long a lost chunk is before any came. */
    public ArrivalPlayout frameUs(long us) {
        if (us > 0) packet = (int) Math.max(1, Math.min(rate * 0.12, us * rate / 1_000_000L));
        return this;
    }

    /** Whom to tell how long each chunk waited from its arrival to the ear. */
    public void onHeard(Heard h) {
        onHeard = h;
    }

    /**
     * A decoded chunk: its frame sequence (unwrapped), its pts on the sender's clock (µs), its PCM, and when its packet
     * came (local ns).
     */
    public void push(long seq, long ptsUs, short[] pcm, long arrivalNs) {
        if (pcm == null || pcm.length < ch) return;
        if (lastSeq != Long.MIN_VALUE && Math.abs(seq - lastSeq) > NEW_STREAM) restart();
        lastSeq = lastSeq == Long.MIN_VALUE ? seq : Math.max(lastSeq, seq);
        if (next >= 0 && seq < next) {
            late++;   // its time went by: concealed, or skipped
            return;
        }
        queue.put(seq, new Chunk(ptsUs, arrivalNs, pcm));
        while (queue.size() > 400) {
            queue.pollFirstEntry();
            overflow++;
        }
    }

    /** A new stream: what is waiting plays out, fading to silence, and the next chunks start over. */
    private void restart() {
        fadeOut();
        queue.clear();
        next = -1;
        lastSeq = Long.MIN_VALUE;
        resyncs++;
    }

    /**
     * Fills the output up to {@code targetFrames} buffered (or a 5 ms frame past it). {@code want} maps a time on the
     * sender's clock (µs: pts + D) to the local ns at which it must be heard, {@code delayUs} is D now (each chunk is
     * measured against the D of the moment it plays, as luch-recv's against its target: one that waited is not held
     * to the D of when it came); {@code skew} is the sender's clock against this one, for the feed-forward. Until the
     * output is ready and a chunk's time has come, silence keeps the track running.
     */
    public void fill(AudioPlayout.Output out, long nowNs, int targetFrames, AudioPlayout.PtsToLocal want, long delayUs,
                     double skew) {
        this.skew = skew;
        this.delayUs = delayUs;
        framesPerSecond = out.framesPerSecond();
        for (int guard = 0; guard < 64; guard++) {
            if (pendingFrames > 0) {
                int took = Math.max(0, out.write(pending, pendingFrames));
                if (took < pendingFrames) {
                    System.arraycopy(pending, took * ch, pending, 0, (pendingFrames - took) * ch);
                    pendingFrames -= took;
                    return;
                }
                pendingFrames = 0;
            }
            if (out.buffered() >= targetFrames) return;
            if (next < 0 && (fLen > 0 || !start(out, want))) {
                drain();
                continue;
            }
            while (fLen < (frame + 3) * ch && next >= 0) feed(out, want);
            if (fLen < (frame + 2) * ch) {
                drain();
                continue;
            }
            render();
        }
    }

    /** Local ns at which the next sound put in the fifo will be heard. */
    private long hearAt(AudioPlayout.Output out) {
        return out.hearNs() + Math.round((pendingFrames + fLen / (double) ch) * 1e9 / rate);
    }

    /**
     * Starts when the first chunk waiting is due, to the frame: chunks that are a whole chunk late go, and what the
     * first is late by is left out of its start, which fades in.
     */
    private boolean start(AudioPlayout.Output out, AudioPlayout.PtsToLocal want) {
        if (!out.ready()) return false;
        while (!queue.isEmpty()) {
            Map.Entry<Long, Chunk> first = queue.firstEntry();
            Chunk c = first.getValue();
            double e = hearAt(out) - want.at(c.pts + delayUs);
            if (e >= c.pcm.length / ch * 1e9 / rate) {
                queue.pollFirstEntry();
                overflow++;
                continue;
            }
            if (e < 0) return false;
            next = first.getKey();
            // From silence: the history before it is no sound to go on from.
            hLen = 0;
            trim = (int) (e * rate / 1e9);
            integral = s = 0;
            lastCtlNs = Long.MIN_VALUE;
            concealedRun = heardRun = 0;
            tail = new short[0];
            return true;
        }
        return false;
    }

    private static final int PLAY = 0, SKIP = 1, SILENCE = 2;

    /** Decodes (or conceals) the next chunk into the fifo. */
    private void feed(AudioPlayout.Output out, AudioPlayout.PtsToLocal want) {
        long seq = next;
        while (!queue.isEmpty() && queue.firstKey() < seq) queue.pollFirstEntry();
        Chunk c = queue.remove(seq);
        short[] fr;
        boolean hold = false;
        // Concealed: the frames concealed before these (their gain follows the concealment's); -1 for real sound.
        int plcAt = -1;
        if (c != null) {
            long at = hearAt(out);
            int len = c.pcm.length / ch;
            long trimmedUs = (long) trim * 1_000_000L / rate;
            int act = regulate(seq, c.pts + trimmedUs + delayUs, at, len, want);
            if (act == SKIP) {
                // A cross-fade: the sound before goes on (extrapolated) into the first of the chunk played next.
                tail = continuation(tailLen());
                if (skipK > 0) {
                    trim = skipN;
                    for (long k = seq + 1; k < seq + skipK; k++) queue.remove(k);
                    overflow += skipK;
                    next = seq + skipK;
                    return;
                }
                trim += skipN;
            } else if (act == SILENCE) {
                // Faded out (the sound before goes on as it fades), the rest silent, and the gain rises again.
                int m = fadeOut();
                hLen = 0;
                appendZeros(Math.max(0, silenceN - m));
            }
            fr = c.pcm;
            packet = len;
            concealedRun = 0;
            if (onHeard != null) onHeard.heard((at - c.arrivalNs) / 1e6);
        } else if (queue.isEmpty() && (concealedRun >= Math.max(starve, 2 * packet)
                || heardRun < Math.min(heardMin, packet))) {
            // Nothing for 90 ms (two chunks, if longer), or nothing here this soon after a start: the sound fades out
            // the rest of the way and starts again at D when chunks come.
            underruns++;
            next = -1;
            fadeOut();
            return;
        } else {
            plc++;
            // Nothing at all here: the chunk is late (a stall), or lost with nothing after it yet. It is waited for,
            // the sound stretched by a whole period at a time, so that whatever comes is played, not thrown away as
            // late. With chunks after it here, it was lost (or comes later than they): concealed for its length.
            boolean expand = queue.isEmpty();
            plcAt = concealedRun;
            // In a run of concealment the history since its start is the sound one lag before, so that lag is still
            // the best: it is searched for once a run, not each period (a search took 10 ms of a slow TV's CPU).
            double lag = concealedRun > 0 && !Double.isNaN(runLag) ? runLag : lag();
            runLag = lag;
            boolean stretch = expand && !Double.isNaN(lag);
            fr = conceal(lag, stretch ? (int) Math.round(lag) : packet);
            concealedRun += fr.length / ch;
            if (stretch) {
                stretched++;
                hold = true;
            }
        }
        if (!hold) next = seq + 1;
        int len = fr.length / ch;
        // What a start or a skip leaves out is of the chunk's own sound: a concealment goes on from the sound before.
        int t = trim;
        trim = 0;
        int from = plcAt >= 0 ? 0 : Math.min(t, len - 1);
        if (plcAt < 0) mend(fr, from);
        histAppend(fr, from);
        if (plcAt < 0) heardRun += len;
        put(fr, from, plcAt);
    }

    /**
     * The error of the chunk {@code seq} whose first frame heard is {@code wantPts} (pts + D), heard at {@code atNs}:
     * the rate of drops or repeats from it, or a jump (whole chunks skipped, or a part of one).
     */
    private int regulate(long seq, long wantPts, long atNs, int lenFrames, AudioPlayout.PtsToLocal want) {
        double e = atNs - want.at(wantPts);
        lastErrorNs = e;
        if (e > HARD_LATE_NS || e < -EARLY_NS) {
            resyncs++;
            lastHardSeq = seq;
            lastHardErrorNs = Math.round(e);
            integral = s = 0;
            lastCtlNs = Long.MIN_VALUE;
            if (e > 0) {
                // Whole chunks, and the rest from the start of the next, to the frame.
                double lenNs = lenFrames * 1e9 / rate;
                long k = (long) Math.floor(e / lenNs);
                skipK = (int) k;
                skipN = (int) ((e - k * lenNs) * rate / 1e9);
                return SKIP;
            }
            silenceN = (int) (-e * rate / 1e9);
            return SILENCE;
        }
        // Late by a whole period of the sound or more: one period is left out, the sound before going on
        // (extrapolated) into the sound a period later, which for any steady pitch is the same.
        long every = e > FAST_NS ? ACCEL_FAST_NS : ACCEL_EVERY_NS;
        if ((lastAccelNs == Long.MIN_VALUE || atNs - lastAccelNs >= every)
                && e > minLag * 1e9 / rate + ACCEL_MARGIN_NS) {
            double lag = lag();
            if (!Double.isNaN(lag)) {
                int l = (int) Math.round(lag);
                if (e > l * 1e9 / rate + ACCEL_MARGIN_NS) {
                    lastAccelNs = atNs;
                    accelerated++;
                    integral = s = 0;
                    lastCtlNs = Long.MIN_VALUE;
                    int cut = trim + l;
                    if (cut < lenFrames) {
                        skipK = 0;
                        skipN = l;
                    } else {
                        skipK = cut / lenFrames;
                        skipN = cut % lenFrames;
                    }
                    return SKIP;
                }
            }
        }
        double dt = lastCtlNs == Long.MIN_VALUE ? 0 : Math.max(0, Math.min(1.0, (atNs - lastCtlNs) / 1e9));
        lastCtlNs = atNs;
        double es = e / 1e9;
        double iMax = MAX_RATE / KI;
        integral = Math.max(-iMax, Math.min(iMax, integral + es * dt));
        double ff = framesPerSecond > 0 ? 1 - (framesPerSecond / (1 + skew)) / rate : 0;
        double p = Math.abs(e) < DEAD_NS ? 0 : KP * es;
        s = Math.max(-MAX_RATE, Math.min(MAX_RATE, ff + p + KI * integral));
        return PLAY;
    }

    /** The concealment's level after {@code k} frames concealed in a row: whole for 30 ms, silent by 90 ms. */
    private double plcGain(int k) {
        return Math.max(0, 1 - Math.max(0, k - 6 * frame) / (double) (12 * frame));
    }

    /** The gain a frame on from {@code g}, heading for {@code want}: never more than 1/frame (1/240) a frame. */
    private double stepGain(double g, double want) {
        double d = 1.0 / frame;
        return want > g ? Math.min(g + d, want) : Math.max(g - d, want);
    }

    /** Frames into the fifo from {@code from}, the gain heading for the concealment's level or for 1. */
    private void put(short[] fr, int from, int plcAt) {
        int len = fr.length / ch;
        ensure(fLen + (len - from) * ch);
        for (int i = from; i < len; i++) {
            double w = plcAt < 0 ? 1 : plcGain(plcAt + i - from);
            gain = stepGain(gain, w);
            for (int c = 0; c < ch; c++) fifo[fHead + fLen++] = clamp(fr[i * ch + c] * gain);
        }
    }

    /** The sound goes on (extrapolated) as the gain falls to 0: the frames it took (one 5 ms frame at most). */
    private int fadeOut() {
        int n = (int) Math.ceil(gain * frame);
        short[] more = continuation(n);
        ensure(fLen + n * ch);
        for (int i = 0; i < n; i++) {
            gain = stepGain(gain, 0);
            for (int c = 0; c < ch; c++) fifo[fHead + fLen++] = clamp(more[i * ch + c] * gain);
        }
        gain = 0;
        tail = new short[0];
        return n;
    }

    private void appendZeros(int frames) {
        ensure(fLen + frames * ch);
        java.util.Arrays.fill(fifo, fHead + fLen, fHead + fLen + frames * ch, (short) 0);
        fLen += frames * ch;
    }

    /** Room in the fifo for {@code samples} from fHead. */
    private void ensure(int samples) {
        if (fHead + samples <= fifo.length) return;
        if (samples <= fifo.length && fHead > 0) {
            System.arraycopy(fifo, fHead, fifo, 0, fLen);
            fHead = 0;
            return;
        }
        short[] b = new short[Math.max(samples, 2 * fifo.length + 64 * ch)];
        System.arraycopy(fifo, fHead, b, 0, fLen);
        fifo = b;
        fHead = 0;
    }

    private void consume(int samples) {
        fHead += samples;
        fLen -= samples;
        if (fLen == 0) fHead = 0;
    }

    /** How much of the sound before a real chunk fades into it: 5 ms, 10 ms before chunks of 20 ms or more. */
    private int tailLen() {
        return Math.max(frame, Math.min(2 * frame, packet / 2));
    }

    /** A real chunk after a concealment or a skip: the sound before goes on over its first half, then fades into it. */
    private void mend(short[] fr, int from) {
        if (tail.length == 0 || fr.length / ch <= from) {
            tail = new short[0];
            return;
        }
        int n = Math.min(tail.length / ch, fr.length / ch - from);
        int hold = n / 2;
        for (int i = 0; i < n; i++) {
            double g = Math.max(0, i + 1 - hold) / (double) (n - hold + 1);
            for (int c = 0; c < ch; c++) {
                int at = (from + i) * ch + c;
                fr[at] = (short) (tail[i * ch + c] * (1 - g) + fr[at] * g);
            }
        }
        tail = new short[0];
    }

    /**
     * {@code n} frames for a chunk that never came (or a stretch of one lag), from the sound before it: the stretch one
     * lag back, the lag whose past best matches the last 5 ms. Its continuation is kept to fade into the next real chunk.
     */
    private short[] conceal(double lag, int n) {
        splice(lag);
        short[] ext = extrapolate(lag, n + tailLen());
        short[] fr = java.util.Arrays.copyOfRange(ext, 0, n * ch);
        tail = java.util.Arrays.copyOfRange(ext, n * ch, ext.length);
        return fr;
    }

    private void histAppend(short[] fr, int from) {
        int add = fr.length - from * ch, cap = hist.length;
        if (add >= cap) {
            System.arraycopy(fr, fr.length - cap, hist, 0, cap);
            hLen = cap;
            return;
        }
        int keep = Math.min(hLen, cap - add);
        System.arraycopy(hist, hLen - keep, hist, 0, keep);
        System.arraycopy(fr, from * ch, hist, keep, add);
        hLen = keep + add;
    }

    /** The history's channels summed, a frame each (in a buffer reused). */
    private double[] mono() {
        int len = hLen / ch;
        double[] m = monoBuf;
        for (int i = 0; i < len; i++) {
            double v = 0;
            for (int c = 0; c < ch; c++) v += hist[i * ch + c];
            m[i] = v;
        }
        return m;
    }

    private static double cr(double p0, double p1, double p2, double p3, double t) {
        return p1 + 0.5 * t * (p2 - p0 + t * (2 * p0 - 5 * p1 + 4 * p2 - p3 + t * (3 * (p1 - p2) + p3 - p0)));
    }

    /** The lag (10 to 15 ms) whose past best matches the last 5 ms of the history, to a twentieth of a frame; NaN while the history is shorter. */
    double lag() {
        int len = hLen / ch;
        if (len < maxLag + frame) return Double.NaN;
        double[] m = mono();
        int last = Math.min(maxLag, len - frame);
        double[] scores = this.scores;
        int k = 0;
        double[] wt = weights;
        int from = len - frame;
        for (int l = minLag; l <= last; l++) {
            double xy = 0, yy = 0;
            // The latest frames count most: the continuation starts from them.
            for (int i = from, j = 0; i < len; i++, j++) {
                double w = wt[j];
                double y = m[i - l];
                xy += w * m[i] * y;
                yy += w * y * y;
            }
            scores[l - minLag] = yy > 0 ? xy / Math.sqrt(yy) : 0;
            if (scores[l - minLag] >= scores[k]) k = l - minLag;
        }
        double fracLag = 0;
        if (k > 0 && k + 1 < scores.length) {
            double a = scores[k - 1], b = scores[k], c = scores[k + 1], d = a - 2 * b + c;
            if (d < 0) fracLag = Math.max(-0.5, Math.min(0.5, 0.5 * (a - c) / d));
        }
        double rough = minLag + k + fracLag, best = rough, bestScore = Double.NEGATIVE_INFINITY;
        for (int d = -10; d <= 10; d++) {
            double l = Math.max(minLag, Math.min(last - 2.0, rough + d * 0.05));
            double xy = 0, yy = 0;
            for (int i = from, n = 0; i < len; i++, n++) {
                double w = wt[n];
                double x = i - l;
                int j = (int) Math.floor(x);
                double y = cr(m[j - 1], m[j], m[j + 1], m[Math.min(j + 2, len - 1)], x - j);
                xy += w * m[i] * y;
                yy += w * y * y;
            }
            double sc = yy > 0 ? xy / Math.sqrt(yy) : 0;
            if (sc >= bestScore) {
                bestScore = sc;
                best = l;
            }
        }
        return best;
    }

    /** {@code n} frames that go on from the history (its sound waiting spliced into them). */
    private short[] continuation(int n) {
        double lag = lag();
        splice(lag);
        return extrapolate(lag, n);
    }

    /**
     * Readies the sound waiting for a continuation one {@code lag} back: its last 2 ms (not heard yet) blend into the
     * sound one lag before them, which the continuation goes on from.
     */
    private void splice(double lag) {
        if (Double.isNaN(lag)) return;
        int len = hLen / ch;
        int k = Math.min(splice, Math.min(fLen / ch, Math.max(0, len - ((int) lag + 3))));
        int fifoFrames = fLen / ch;
        for (int i = 0; i < k; i++) {
            double w = (i + 1) / (double) (k + 1);
            double x = (len - k + i) - lag;
            int j = (int) Math.floor(x);
            double t = x - j;
            for (int c = 0; c < ch; c++) {
                double v = cr(hist[(j - 1) * ch + c], hist[j * ch + c], hist[(j + 1) * ch + c], hist[(j + 2) * ch + c], t);
                int h = (len - k + i) * ch + c;
                hist[h] = clamp(hist[h] * (1 - w) + v * w);
                int f = fHead + (fifoFrames - k + i) * ch + c;
                fifo[f] = clamp(fifo[f] * (1 - w) + v * gain * w);
            }
        }
    }

    /** {@code n} frames on from the history: each the one a lag before it; with no lag, the history back and forth. */
    private short[] extrapolate(double lag, int n) {
        int len = hLen / ch;
        short[] v = new short[n * ch];
        if (Double.isNaN(lag)) {
            if (len == 0) return v;
            for (int i = 0; i < n; i++) {
                int k = i % (2 * len);
                int at = k < len ? len - 1 - k : k - len;
                System.arraycopy(hist, at * ch, v, i * ch, ch);
            }
            return v;
        }
        double[] sig = new double[(len + n) * ch];
        for (int i = 0; i < len * ch; i++) sig[i] = hist[i];
        for (int i = 0; i < n; i++) {
            double x = (len + i) - lag;
            int j = (int) Math.floor(x);
            double t = x - j;
            int lim = len + i - 1;
            for (int c = 0; c < ch; c++) {
                double val = cr(sig[Math.min(j - 1, lim) * ch + c], sig[Math.min(j, lim) * ch + c],
                        sig[Math.min(j + 1, lim) * ch + c], sig[Math.min(j + 2, lim) * ch + c], t);
                sig[(len + i) * ch + c] = val;
                v[i * ch + c] = clamp(val);
            }
        }
        return v;
    }

    /** Ran dry, or not started: up to a frame of what is left (an underrun's fade out), then silence. */
    private void drain() {
        slide = 0;
        frac = 0;
        java.util.Arrays.fill(pending, (short) 0);
        int n = Math.min(fLen, frame * ch);
        System.arraycopy(fifo, fHead, pending, 0, n);
        consume(n);
        if (fLen < 3 * ch) consume(fLen);
        System.arraycopy(pending, (Math.max(n / ch, 1) - 1) * ch, prev, 0, ch);
        pendingFrames = frame;
    }

    /** One 5 ms frame out of the fifo: as it is, or, while a dropped or repeated frame is spread, read between frames. */
    private void render() {
        acc += s * frame;
        if (slide == 0) {
            if (acc >= 1) {
                acc -= 1;
                dropped++;
                slide = SLIDE;
                dir = 1;
            } else if (acc <= -1) {
                acc += 1;
                repeated++;
                slide = SLIDE;
                dir = -1;
            }
        }
        double d = 0;
        if (slide > 0) {
            slide--;
            d = dir / SLIDE;
        }
        int used;
        if (frac == 0 && d == 0) {
            System.arraycopy(fifo, fHead, pending, 0, frame * ch);
            used = frame;
        } else {
            double span = frame + d;
            int frames = fLen / ch;
            for (int k = 0; k < frame; k++) {
                double x = frac + k * span / frame;
                int i = (int) Math.floor(x);
                double t = x - i;
                for (int c = 0; c < ch; c++) {
                    pending[k * ch + c] = clamp(cr(at(i - 1, c, frames), at(i, c, frames), at(i + 1, c, frames),
                            at(i + 2, c, frames), t));
                }
            }
            double end = frac + span;
            if (Math.abs(end - Math.rint(end)) < 1e-6) end = Math.rint(end);
            used = (int) Math.floor(end);
            frac = end - used;
        }
        System.arraycopy(fifo, fHead + (used - 1) * ch, prev, 0, ch);
        consume(used * ch);
        pendingFrames = frame;
    }

    private double at(int i, int c, int frames) {
        return i < 0 ? prev[c] : fifo[fHead + Math.min(i, frames - 1) * ch + c];
    }

    private static short clamp(double v) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, Math.round(v)));
    }

    /** Chunks stood in for (lost, or not in time), stretches included. */
    public int concealed() {
        return plc;
    }

    /** Of {@link #concealed}, periods stretched while nothing at all was here: the chunk awaited played after them. */
    public int stretches() {
        return stretched;
    }

    /** Periods of the sound left out to catch up (each 10 to 15 ms, cross-faded). */
    public int accelerated() {
        return accelerated;
    }

    /** Times the sound ran dry and faded out. */
    public int underruns() {
        return underruns;
    }

    /** Jumps: skips beyond 120 ms late, silences beyond 20 ms early, new streams. */
    public int hardResyncs() {
        return resyncs;
    }

    /** Chunks that came after their time had gone by. */
    public int late() {
        return late;
    }

    /** Chunks thrown away: too late to start with, skipped, or too many waiting. */
    public int overflowDropped() {
        return overflow;
    }

    public int dropped() {
        return dropped;
    }

    public int repeated() {
        return repeated;
    }

    /** The drop (+) or repeat (−) rate in use. */
    public double rate() {
        return s;
    }

    /** Whether the sound is playing (started, and not run dry since). */
    public boolean playing() {
        return next >= 0;
    }

    public long lastHardSeq() {
        return lastHardSeq;
    }

    public long lastHardErrorNs() {
        return lastHardErrorNs;
    }

    /** The error at the last chunk's start, ns (heard minus wanted; positive: late). */
    public double lastErrorNs() {
        return lastErrorNs;
    }
}
