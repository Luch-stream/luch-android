// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One Cast Streaming stream on its way out (luchd's cast_stream/sender.rs and the Mac's CastSender; Open Screen's
 * {@code SenderImpl}, cut to what a mirroring sender needs): each frame gets the next frame id, is encrypted and sent
 * at once, and stays in a bounded ring until the receiver ACKs it. What the receiver NACKs is sent again (not before a
 * round trip since its last send: the NACK may predate it); when it seems not to know of the newest frame, its last
 * packet is sent again (a "kickstart"). A frame that would put too much in flight (more than 120 frame ids, or more
 * media than the playout delay can wait for) is dropped, and the picture then waits for a key frame, which is asked
 * for at once. Sender Reports go out every 500 ms, and the Receiver Reports' answers to them give the round trip.
 *
 * <p>The receiver plays a frame at its capture time plus the playout delay: the RTP timestamp comes from the frame's
 * pts (µs, the capture clock), and the Sender Report ties that to the wall clock as of capture, so the delay counts
 * from the capture. Times are µs on the capture clock (System.nanoTime / 1000), passed in so the tests drive them.
 * Plain Java.
 */
final class CastStream {
    /** The most frame ids between the receiver's checkpoint and the newest frame ({@code kMaxUnackedFrames}). */
    static final long MAX_UNACKED = 120;
    /** The least media in flight before frames are dropped ({@code kMinSenderInFlight}, 4.9 frames at 60 fps). */
    static final long MIN_IN_FLIGHT_US = 81_667;
    /** A frame counts at most this long in flight: a still screen sends no frames for seconds. */
    static final long MAX_FRAME_US = 100_000;
    static final long REPORT_EVERY_US = 500_000;
    /** PLIs keep coming until a key frame arrives; one in flight answers them unless it is this old. */
    static final long KEY_IN_FLIGHT_US = 500_000;

    /** Where the packets go: the session's socket. */
    interface Wire {
        void send(List<byte[]> packets);
    }

    /** The wall clock, µs since 1970, for the Sender Reports' NTP time. */
    interface Wall {
        long unixUs();
    }

    /** How one stream is set up, from the OFFER. */
    static final class Config {
        final int ssrc, payloadType, clock;
        /** Video frames depend on the one before; sound frames are each a key frame. */
        final boolean video;
        final byte[] key, mask;
        final int delayMs;

        Config(CastOffer.Stream s, int delayMs) {
            this(s.ssrc, s.payloadType(), s.clock(), s.video(), s.key, s.mask, delayMs);
        }

        Config(long ssrc, int payloadType, int clock, boolean video, byte[] key, byte[] mask, int delayMs) {
            this.ssrc = (int) ssrc;
            this.payloadType = payloadType;
            this.clock = clock;
            this.video = video;
            this.key = key;
            this.mask = mask;
            this.delayMs = delayMs;
        }
    }

    private static final class Slot {
        CastRtp.Frame frame;
        long id;
        /** Capture time. */
        long at;
        /** When each packet was last sent. */
        long[] sent;
        long firstSent;
        /** How long it plays until the next frame (clamped): its share of the media in flight. */
        long duration;
    }

    /** Running numbers. */
    static final class Counts {
        long frames, retransmits, kickstarts, dropped, plis;
        /** From a frame's first send to its ACK, smoothed (ms). */
        double ackLagMs;
    }

    final Config cfg;
    private final Wire wire;
    private final Wall wall;
    private final Runnable keyframe;
    private final CastCrypt cipher;
    /** Held from a step's decision until its packets are out: a step's packets go on the wire before another's. */
    private final ReentrantLock sending = new ReentrantLock();

    // ---- the state, under "this" ----
    private int seq, packets, octets;
    private long nextId, checkpoint = -1, known = -1;
    private final ArrayDeque<Slot> inFlight = new ArrayDeque<>();
    private long lastKeyId = -1, lastKeyAt;
    private boolean wantKey;
    private final int rtpBase;
    private boolean hasOrigin;
    private long originAt, originPts;
    private boolean hasLastRtp;
    private int lastRtp;
    private long lastRtpAt;
    private long lastPts = -1;
    private int delayMs, announce, receiverDelayMs;
    /** Our recent Sender Reports: their ids (middle NTP bits) and when they went. */
    private final ArrayDeque<long[]> reports = new ArrayDeque<>();
    /** Smoothed round trip (µs), -1 before the first. */
    private long rtt = -1;
    final Counts counts = new Counts();

    CastStream(Config cfg, Wire wire, Wall wall, int rtpBase, Runnable keyframe) {
        this.cfg = cfg;
        this.wire = wire;
        this.wall = wall;
        this.keyframe = keyframe;
        this.rtpBase = rtpBase;
        cipher = new CastCrypt(cfg.key, cfg.mask);
        seq = rtpBase & 0xffff;
        wantKey = cfg.video;
        delayMs = cfg.delayMs;
    }

    /** What a step decided to put on the wire (sent once the state is let go). */
    private static final class Out {
        final List<byte[]> packets = new ArrayList<>();
        boolean askKey;
    }

    private interface Step {
        Out decide();
    }

    /**
     * Sends one encoded frame captured at {@code ptsUs} (the capture clock), decided at {@code nowUs}; {@code key} for
     * an IDR (sound frames always are).
     */
    void sendFrame(byte[] data, boolean key, long ptsUs, long nowUs) {
        boolean k = key || !cfg.video;
        step(() -> enqueue(data, k, ptsUs, nowUs));
    }

    /** Plays from the next frame on {@code ms} after capture (the adaptive-latency extension). */
    synchronized void setDelay(int ms) {
        delayMs = ms;
        announce = Math.max(1, ms);
    }

    synchronized int delayMs() {
        return delayMs;
    }

    synchronized long rttUs() {
        return rtt;
    }

    synchronized int receiverDelayMs() {
        return receiverDelayMs;
    }

    synchronized int inFlight() {
        return inFlight.size();
    }

    /** The receiver's RTCP, arrived at {@code nowUs}. */
    void onRtcp(List<CastRtcp.Item> items, long nowUs) {
        step(() -> feedback(items, nowUs));
    }

    /** Due Sender Reports and kickstarts; called every few ms. Skipped while a step's packets are going out. */
    void tick(long nowUs) {
        if (!sending.tryLock()) return;
        put(() -> tickState(nowUs));
    }

    private void step(Step s) {
        sending.lock();
        put(s);
    }

    /** With {@link #sending} held: decides under the state's lock, sends, lets go. */
    private void put(Step s) {
        Out out;
        try {
            synchronized (this) {
                out = s.decide();
            }
            if (!out.packets.isEmpty()) wire.send(out.packets);
        } finally {
            sending.unlock();
        }
        if (out.askKey) keyframe.run();
    }

    private Out enqueue(byte[] data, boolean key, long ptsUs, long nowUs) {
        Out out = new Out();
        if (wantKey && !key) {
            counts.dropped++;
            return out;
        }
        if (!hasOrigin) {
            hasOrigin = true;
            originAt = ptsUs;
            originPts = ptsUs;
        }
        long at = originAt + Math.max(0, ptsUs - originPts);
        // Rounded: a sound frame's pts in whole µs still lands on its exact sample.
        long ticks = (ptsUs * cfg.clock + 500_000) / 1_000_000;
        int rtpTs = rtpBase + (int) ticks;
        // Sound steps from the frame before it (sender.rs: rounded from the start, AAC's 1024 became 1023 or 1025).
        if (!cfg.video && hasLastRtp && lastPts >= 0 && ptsUs > lastPts && ptsUs - lastPts < 1_000_000) {
            long step = ((ptsUs - lastPts) * cfg.clock + 500_000) / 1_000_000;
            rtpTs = lastRtp + (int) step;
        }
        if (hasLastRtp && rtpTs - lastRtp <= 0) rtpTs = lastRtp + 1;
        // Too much in flight: the receiver could not play it in time anyway.
        Slot back = inFlight.peekLast();
        long gap = back == null ? 0 : Math.max(0, at - back.at);
        long queued = Math.min(gap, MAX_FRAME_US);
        for (Slot s : inFlight) queued += s.duration;
        if (nextId - checkpoint > MAX_UNACKED || queued > maxInFlightUs()) {
            counts.dropped++;
            if (cfg.video) {
                wantKey = true;
                out.askKey = true;
            }
            return out;
        }
        if (back != null) back.duration = Math.min(gap, MAX_FRAME_US);
        long id = nextId++;
        CastRtp.Frame frame = new CastRtp.Frame((int) id, (int) (key ? id : id - 1), key, rtpTs, announce,
                cipher.apply((int) id, data));
        announce = 0;
        if (frame.packets() > CastRtp.MAX_PACKETS) {
            counts.dropped++;
            return out;
        }
        if (key) {
            wantKey = false;
            lastKeyId = id;
            lastKeyAt = nowUs;
        }
        hasLastRtp = true;
        lastRtp = rtpTs;
        lastRtpAt = at;
        lastPts = ptsUs;
        counts.frames++;
        // Before the first answer the receiver needs a report to place frames in time: send one right away.
        long[] lastReport = reports.peekLast();
        if (rtt < 0 && (lastReport == null || nowUs - lastReport[1] > 100_000)) out.packets.add(report(nowUs));
        int n = frame.packets();
        for (int p = 0; p < n; p++) out.packets.add(packet(frame, p));
        Slot s = new Slot();
        s.frame = frame;
        s.id = id;
        s.at = at;
        s.sent = new long[n];
        java.util.Arrays.fill(s.sent, nowUs);
        s.firstSent = nowUs;
        inFlight.addLast(s);
        return out;
    }

    private byte[] packet(CastRtp.Frame f, int packetId) {
        byte[] p = f.packet(packetId, cfg.payloadType, cfg.ssrc, seq);
        seq = (seq + 1) & 0xffff;
        packets++;
        // RFC 3550 counts payload octets only; the header is 19 bytes but for the rare delay extension.
        octets += Math.max(0, p.length - 19);
        return p;
    }

    /**
     * Open Screen's window: twice the round trip, at least MIN_IN_FLIGHT, at most two thirds of the playout delay (a
     * retransmission then still has a third). Sound decodes frame by frame and may keep the whole delay in flight.
     */
    private long maxInFlightUs() {
        long delay = delayMs * 1000L;
        if (!cfg.video) return Math.max(delay, MIN_IN_FLIGHT_US);
        long cap = Math.max(delay * 2 / 3, MIN_IN_FLIGHT_US);
        return Math.min(Math.max(Math.max(rtt, 0) * 2, MIN_IN_FLIGHT_US), cap);
    }

    /** A Sender Report for now: the newest frame's timestamp moved on to now along the capture clock. */
    private byte[] report(long nowUs) {
        int rtpNow = hasLastRtp ? lastRtp + (int) (Math.max(0, nowUs - lastRtpAt) * cfg.clock / 1_000_000) : rtpBase;
        long ntp = CastRtcp.ntp(wall.unixUs());
        reports.addLast(new long[]{CastRtcp.reportId(ntp) & 0xffffffffL, nowUs});
        if (reports.size() > 8) reports.removeFirst();
        return CastRtcp.senderReport(cfg.ssrc, ntp, rtpNow, packets, octets);
    }

    private void acked(long id, long nowUs) {
        for (Iterator<Slot> it = inFlight.iterator(); it.hasNext(); ) {
            Slot s = it.next();
            if (s.id != id) continue;
            it.remove();
            double lag = Math.max(0, nowUs - s.firstSent) / 1000.0;
            counts.ackLagMs = counts.ackLagMs == 0 ? lag : counts.ackLagMs * 0.9 + lag * 0.1;
            return;
        }
    }

    private Slot slot(long id) {
        for (Slot s : inFlight) if (s.id == id) return s;
        return null;
    }

    private Out feedback(List<CastRtcp.Item> items, long nowUs) {
        Out out = new Out();
        long newest = nextId - 1;
        for (CastRtcp.Item item : items) {
            if (item.ssrc != cfg.ssrc) continue;
            switch (item.kind) {
                case CastRtcp.Item.REPORT: {
                    long[] sent = null;
                    for (long[] r : reports) if (r[0] == (item.lastReport & 0xffffffffL)) sent = r;
                    if (sent == null) continue;
                    long m = Math.min(CastRtcp.roundTripUs(sent[1], nowUs, item.since), Math.max(1, delayMs) * 1000L);
                    // Fast up, slow down, as Open Screen smooths it.
                    rtt = rtt < 0 ? m : m > rtt ? (rtt + m) / 2 : (rtt * 7 + m) / 8;
                    break;
                }
                case CastRtcp.Item.PICTURE_LOSS: {
                    counts.plis++;
                    boolean keyComing = lastKeyId > checkpoint && nowUs - lastKeyAt < KEY_IN_FLIGHT_US;
                    if (cfg.video && !keyComing) out.askKey = true;
                    break;
                }
                default: {
                    if (newest < 0) continue;
                    receiverDelayMs = item.delayMs;
                    long cp = CastRtcp.expand(item.checkpoint, newest);
                    while (checkpoint < cp) acked(++checkpoint, nowUs);
                    known = Math.max(known, cp);
                    for (int a : item.acks) {
                        long id = cp + a;
                        if (id <= newest) {
                            acked(id, nowUs);
                            known = Math.max(known, id);
                        }
                    }
                    // A NACK may have crossed the packet on its way: not again within a round trip of its last send.
                    long recent = nowUs - Math.max(rtt, 0);
                    for (CastRtcp.Nack n : item.nacks) {
                        long id = CastRtcp.after(n.frame, cp);
                        if (id < 0 || id > newest) continue;
                        known = Math.max(known, id);
                        Slot s = slot(id);
                        if (s == null) continue;
                        for (int p : n.packets(s.sent.length - 1)) {
                            if (s.sent[p] > recent) continue;
                            s.sent[p] = nowUs;
                            out.packets.add(packet(s.frame, p));
                            counts.retransmits++;
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * How long the newest frame's last packet waits for a sign that the receiver knows of it before it goes again:
     * luchd's twentieth of the delay or two round trips, and also twice the usual time from a frame's first send to its
     * ACK. A phone's Wi-Fi holds the receiver's answers back for longer than the Sender Reports' round trip says (power
     * save), and every frame was kickstarted although it had arrived: duplicates by the thousand. Not past the playout
     * delay: by then the frame is late whatever comes back.
     */
    private long kickstartWaitUs() {
        long least = Math.max(delayMs * 1000L / 20, Math.max(rtt, 0) * 2);
        long lag = (long) (counts.ackLagMs * 2000);
        return Math.max(least, Math.min(lag, delayMs * 1000L));
    }

    private Out tickState(long nowUs) {
        Out out = new Out();
        long[] last = reports.peekLast();
        if (hasLastRtp && (last == null || nowUs - last[1] >= REPORT_EVERY_US)) out.packets.add(report(nowUs));
        // The receiver may not know of the newest frame if all of it was lost: its last packet tells it.
        long newest = nextId - 1;
        if (known < newest) {
            long wait = kickstartWaitUs();
            Slot s = slot(newest);
            if (s != null) {
                int lp = s.sent.length - 1;
                if (nowUs - s.sent[lp] >= wait) {
                    s.sent[lp] = nowUs;
                    out.packets.add(packet(s.frame, lp));
                    counts.kickstarts++;
                }
            }
        }
        return out;
    }
}
