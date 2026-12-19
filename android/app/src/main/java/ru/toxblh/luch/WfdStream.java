// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * The stream to a Miracast sink: encoded pictures and PCM muxed into MPEG-TS (MpegTs) and sent as RTP the moment
 * they come, on the thread that made them (no queue). luchd's wfd/send.rs.
 *
 * One clock times everything: the PCR is this stream's monotonic clock, and each frame's capture time is put on it
 * once, at the first frame, so the PTS of picture and sound and the PCR move together. The stream lives as long as the
 * RTSP session: a capture started again behind it keeps the SSRC, the sequence numbers and the continuity counters,
 * so the sink sees one stream (Samsung ends a session whose stream starts over). Plain Java.
 */
final class WfdStream {
    /** At most this long between two PCRs (WFD sinks lose their clock beyond 40 ms), and between two PAT/PMT (D.4.2). */
    static final long PCR_EVERY_US = 30_000, PSI_EVERY_US = 80_000;
    /** A frame this far off the stream's clock means the capture started again: the clock is put on it anew. */
    private static final long JUMP_US = 2_000_000;
    /** Sound whose time drifts this far from its sample count is put back on its capture time. */
    private static final long AUDIO_SLIP_US = 40_000;
    /** RTP packets sent back to back before a short pause, so that a key frame does not overflow the Wi-Fi queue. */
    private static final int BURST = 16;
    private static final int BURST_GAP_NS = 250_000;

    /** The stream's clock in µs (the PCR's). */
    interface Clock {
        long nowUs();
    }

    /** The system's monotonic clock from now on. */
    static Clock since() {
        final long t0 = System.nanoTime();
        return () -> (System.nanoTime() - t0) / 1000;
    }

    private final MpegTs.Rtp.Send to;
    private final MpegTs.Mux mux;
    private final MpegTs.Rtp rtp;
    private final boolean sound;
    private final long leadUs;
    private final int floorKbps;
    private final Clock clock;
    private final boolean pace;
    private final MpegTs.Out out = new MpegTs.Out();

    private Long offset, lastPsi, lastPcr;
    private long sinceVideoAt, sinceVideoSent;
    /** PCM waiting to make a whole 10 ms PES, big-endian already. */
    private byte[] pcm = new byte[MpegTs.LPCM_BYTES * 4];
    private int pcmLen;
    /** The sound's start on our clock (µs) and the samples sent since; audioStart null: none yet. */
    private Long audioStart;
    private long audioSamples;
    private volatile boolean paused, needIdr;

    long frames, idr, bytes, nulls, audioPes, resyncs;

    /**
     * {@code hevc}, {@code profile}, {@code level}: the video as agreed; {@code lpcm}: 48 kHz LPCM goes too;
     * {@code leadUs}: how far each PTS is ahead of the PCR; {@code floorKbps}: a still screen is padded with null packets
     * up to it; {@code pace}: a short pause after every 16 packets (off in tests).
     */
    WfdStream(MpegTs.Rtp.Send to, boolean hevc, int profile, int level, boolean lpcm, long leadUs, int floorKbps,
              Clock clock, int ssrc, int seq, boolean pace) {
        this.to = to;
        this.mux = new MpegTs.Mux(hevc, profile, level, lpcm, false);
        this.rtp = new MpegTs.Rtp(ssrc, seq);
        this.sound = lpcm;
        this.leadUs = leadUs;
        this.floorKbps = floorKbps;
        this.clock = clock;
        this.pace = pace;
    }

    /** The sink's PAUSE: nothing goes out until its PLAY. */
    void pause() {
        paused = true;
    }

    /** The sink's PLAY after a PAUSE: the stream goes on from the next key frame (the caller asks for one). */
    void resume() {
        needIdr = true;
        paused = false;
    }

    boolean paused() {
        return paused;
    }

    /** The capture time on our clock; the clock is set at the first frame and again after a jump. */
    private long onClock(long pts, long now) {
        if (offset != null) {
            long at = pts + offset;
            if (Math.abs(at - now) < JUMP_US) return Math.max(0, at);
            resyncs++;
            audioStart = null;
        }
        offset = now - pts;
        return now;
    }

    /** A PCR and PAT/PMT when they are due ({@code pcr}: a PCR now in any case); PAT/PMT always with a PCR. */
    private void timing(long now, boolean pcr) {
        boolean psi = lastPsi == null || now - lastPsi >= PSI_EVERY_US;
        if (pcr || psi || lastPcr == null || now - lastPcr >= PCR_EVERY_US) {
            mux.pcr(now * 27, out);
            lastPcr = now;
        }
        if (psi) {
            mux.tables(out);
            lastPsi = now;
        }
    }

    /** Sends what was muxed, as RTP stamped with the PCR's time. */
    private void flush(long now) {
        int ts90 = (int) (now * 9 / 100);
        final int[] i = {0};
        rtp.packets(out.b, 0, out.n, ts90, (p, len) -> {
            if (pace && i[0] > 0 && i[0] % BURST == 0) {
                try {
                    Thread.sleep(0, BURST_GAP_NS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            i[0]++;
            to.send(p, len);
        });
        bytes += out.n;
        sinceVideoSent += out.n;
        out.clear();
    }

    /** One access unit (Annex B, parameter sets in front of a key frame), captured at {@code ptsUs}. */
    synchronized void video(byte[] au, int off, int len, boolean key, long ptsUs) {
        if (paused || (!key && needIdr)) return;
        needIdr = false;
        long now = clock.nowUs();
        long t = onClock(ptsUs, now);
        // a key frame starts with fresh tables, so a sink that just joined has everything in one burst
        if (key) {
            lastPsi = null;
            idr++;
        }
        timing(now, true);
        mux.video(au, off, len, (t + leadUs) * 9 / 100, out);
        // null packets up to the floor rate for the time since the last picture (at most two frames' worth)
        long dt = Math.min(Math.max(0, now - sinceVideoAt), 33_333);
        long want = floorKbps * dt / 8_000;
        long have = sinceVideoSent + out.n;
        if (sinceVideoAt > 0 && want > have) {
            int n = (int) ((want - have) / MpegTs.TS);
            MpegTs.Mux.nulls(n, out);
            nulls += n;
        }
        flush(now);
        sinceVideoAt = now;
        sinceVideoSent = 0;
        frames++;
    }

    /**
     * PCM as the capture gives it (48 kHz stereo 16-bit little-endian, any length): cut into 10 ms PES, each stamped
     * from the samples sent so far, so the sound's PTS step exactly 900 ticks.
     */
    synchronized void audio(byte[] pcmLe, int off, int len, long ptsUs) {
        if (!sound || paused) return;
        long now = clock.nowUs();
        long waiting = (long) (pcmLen / 4) * 1_000_000 / 48_000;
        long t = Math.max(0, onClock(ptsUs, now) - waiting);
        if (audioStart != null && Math.abs(audioStart + audioSamples * 1_000 / 48 - t) < AUDIO_SLIP_US) {
            // on time
        } else {
            if (audioStart != null) resyncs++;
            audioStart = t;
            audioSamples = 0;
        }
        int even = len & ~1;
        if (pcmLen + even > pcm.length) pcm = java.util.Arrays.copyOf(pcm, Math.max(pcm.length * 2, pcmLen + even));
        for (int i = 0; i < even; i += 2) {
            pcm[pcmLen + i] = pcmLe[off + i + 1];
            pcm[pcmLen + i + 1] = pcmLe[off + i];
        }
        pcmLen += even;
        int at = 0;
        while (pcmLen - at >= MpegTs.LPCM_BYTES) {
            long pts90 = (audioStart + leadUs) * 9 / 100 + audioSamples * 15 / 8;
            timing(now, false);
            mux.lpcm(pcm, at, MpegTs.LPCM_BYTES, pts90, out);
            at += MpegTs.LPCM_BYTES;
            audioSamples += MpegTs.LPCM_SAMPLES;
            audioPes++;
        }
        if (at > 0) {
            System.arraycopy(pcm, at, pcm, 0, pcmLen - at);
            pcmLen -= at;
        }
        if (out.n > 0) flush(now);
    }
}
