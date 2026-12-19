// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A transport stream taken apart as a strict sink takes it, every violation noted: luchd's fake_sink.rs `Ts`. PIDs,
 * PSI version and CRC, continuity counters, PCR and PAT spacing, one PES per access unit, LPCM framing.
 */
final class TsCheck {
    static final class Pes {
        int streamId;
        long pts;
        int declaredLen;
        byte[] payload = new byte[0];
        java.io.ByteArrayOutputStream raw = new java.io.ByteArrayOutputStream();
        Long pcr;

        /** NAL unit types of a video PES (H.264). */
        List<Integer> nals() {
            List<Integer> out = new ArrayList<>();
            byte[] p = payload;
            for (int i = 0; i + 3 < p.length; i++) {
                if (p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1) out.add(p[i + 3] & 0x1f);
            }
            return out;
        }
    }

    final List<String> errors = new ArrayList<>();
    /** The PMT's streams: type, PID, descriptors. */
    List<Object[]> pmt;
    final List<Integer> psiVersions = new ArrayList<>();
    Integer pcrPid;
    final List<Long> pcrs = new ArrayList<>();
    final List<Long> pats = new ArrayList<>();
    final List<Pes> video = new ArrayList<>(), audio = new ArrayList<>();
    int nulls;
    final List<Integer> rtpSeqs = new ArrayList<>();
    final List<Integer> ssrcs = new ArrayList<>();
    long bytes;
    private final Map<Integer, Integer> cc = new HashMap<>();
    private final Map<Integer, Pes> open = new HashMap<>();

    /** An RTP packet: PT 33, whole TS packets. */
    synchronized void rtp(byte[] p, int len) {
        if (len < 12 || (p[0] & 0xff) >> 6 != 2 || (p[1] & 0x7f) != MpegTs.PT_MP2T) {
            errors.add("not RTP/MP2T");
            return;
        }
        bytes += len - 12;
        rtpSeqs.add(((p[2] & 0xff) << 8) | (p[3] & 0xff));
        int ssrc = ((p[8] & 0xff) << 24) | ((p[9] & 0xff) << 16) | ((p[10] & 0xff) << 8) | (p[11] & 0xff);
        if (!ssrcs.contains(ssrc)) ssrcs.add(ssrc);
        int body = len - 12;
        if (body % MpegTs.TS != 0 || body > MpegTs.TS * MpegTs.TS_PER_RTP) errors.add("RTP payload of " + body + " bytes");
        for (int at = 12; at + MpegTs.TS <= len; at += MpegTs.TS) packet(p, at);
    }

    /** A run of whole TS packets (an HTTP stream's). */
    synchronized void ts(byte[] b, int off, int len) {
        for (int at = off; at + MpegTs.TS <= off + len; at += MpegTs.TS) packet(b, at);
    }

    private void packet(byte[] b, int o) {
        if ((b[o] & 0xff) != 0x47) {
            errors.add("lost TS sync");
            return;
        }
        int pid = ((b[o + 1] & 0x1f) << 8) | (b[o + 2] & 0xff);
        boolean pusi = (b[o + 1] & 0x40) != 0;
        int afc = (b[o + 3] >> 4) & 3;
        int c = b[o + 3] & 0x0f;
        if (pid == MpegTs.NULL_PID) {
            nulls++;
            return;
        }
        boolean hasPayload = (afc & 1) != 0;
        Integer last = cc.get(pid);
        if (last != null && hasPayload && c != ((last + 1) & 0x0f)) errors.add("PID " + pid + ": continuity " + last + " -> " + c);
        if (last != null && !hasPayload && c != last) errors.add("PID " + pid + ": CC moved without payload");
        cc.put(pid, c);
        int at = 4;
        if ((afc & 2) != 0) {
            int len = b[o + 4] & 0xff;
            if (len > 0 && (b[o + 5] & 0x10) != 0) {
                int q = o + 6;
                long base = ((long) (b[q] & 0xff) << 25) | ((long) (b[q + 1] & 0xff) << 17) | ((long) (b[q + 2] & 0xff) << 9)
                        | ((long) (b[q + 3] & 0xff) << 1) | ((b[q + 4] & 0xff) >> 7);
                long ext = ((long) (b[q + 4] & 1) << 8) | (b[q + 5] & 0xff);
                if ((pcrPid == null || pid != pcrPid) && pmt != null) errors.add("a PCR on PID " + pid);
                pcrs.add(base * 300 + ext);
            }
            at = 5 + len;
        }
        if (!hasPayload || at >= MpegTs.TS) return;
        if (pid == MpegTs.PAT_PID || pid == MpegTs.PMT_PID) {
            psi(pid, b, o + at, MpegTs.TS - at);
            return;
        }
        if (pusi) {
            Pes done = open.remove(pid);
            if (done != null) pesDone(pid, done);
            Pes n = new Pes();
            n.pcr = pcrs.isEmpty() ? null : pcrs.get(pcrs.size() - 1);
            open.put(pid, n);
        }
        Pes pes = open.get(pid);
        if (pes == null) errors.add("PID " + pid + ": payload before a PES start");
        else pes.raw.write(b, o + at, MpegTs.TS - at);
    }

    private void psi(int pid, byte[] b, int off, int len) {
        int s = off + 1 + (b[off] & 0xff);
        int l = (((b[s + 1] & 0x0f) << 8) | (b[s + 2] & 0xff)) + 3;
        if (MpegTs.crc32(b, s, l) != 0) errors.add("PSI on " + pid + ": bad CRC");
        psiVersions.add(((b[s + 5] & 0xff) >> 1) & 0x1f);
        if (pid == MpegTs.PAT_PID) {
            pats.add(pcrs.isEmpty() ? 0 : pcrs.get(pcrs.size() - 1));
            int pmtPid = ((b[s + 10] & 0x1f) << 8) | (b[s + 11] & 0xff);
            if (pmtPid != MpegTs.PMT_PID) errors.add("PMT on " + pmtPid);
            return;
        }
        pcrPid = ((b[s + 8] & 0x1f) << 8) | (b[s + 9] & 0xff);
        int info = ((b[s + 10] & 0x0f) << 8) | (b[s + 11] & 0xff);
        int at = 12 + info;
        List<Object[]> streams = new ArrayList<>();
        while (at + 5 <= l - 4) {
            int st = b[s + at] & 0xff;
            int epid = ((b[s + at + 1] & 0x1f) << 8) | (b[s + at + 2] & 0xff);
            int es = ((b[s + at + 3] & 0x0f) << 8) | (b[s + at + 4] & 0xff);
            byte[] d = java.util.Arrays.copyOfRange(b, s + at + 5, s + at + 5 + es);
            streams.add(new Object[] {st, epid, d});
            at += 5 + es;
        }
        pmt = streams;
    }

    private void pesDone(int pid, Pes pes) {
        byte[] p = pes.raw.toByteArray();
        if (p.length < 9 || p[0] != 0 || p[1] != 0 || p[2] != 1) {
            errors.add("PID " + pid + ": no PES start code");
            return;
        }
        pes.streamId = p[3] & 0xff;
        pes.declaredLen = ((p[4] & 0xff) << 8) | (p[5] & 0xff);
        if ((p[7] & 0x80) == 0) {
            errors.add("PID " + pid + ": a PES without PTS");
            return;
        }
        pes.pts = ((long) ((p[9] & 0xff) >> 1) & 7) << 30 | (long) (p[10] & 0xff) << 22 | (long) ((p[11] & 0xff) >> 1) << 15
                | (long) (p[12] & 0xff) << 7 | (p[13] & 0xff) >> 1;
        int head = 9 + (p[8] & 0xff);
        if (pes.declaredLen != 0 && pes.declaredLen + 6 != p.length) {
            errors.add("PID " + pid + ": PES length " + pes.declaredLen + " for " + (p.length - 6) + " bytes");
        }
        pes.payload = java.util.Arrays.copyOfRange(p, head, p.length);
        if (pid == MpegTs.VIDEO_PID) video.add(pes);
        else if (pid == MpegTs.AUDIO_PID) audio.add(pes);
        else errors.add("a PES on PID " + pid);
    }

    /** The PES still open at the end of a capture, closed. */
    synchronized void finish() {
        for (Map.Entry<Integer, Pes> e : new HashMap<>(open).entrySet()) pesDone(e.getKey(), e.getValue());
        open.clear();
    }

    double maxPcrGapMs() {
        double m = 0;
        for (int i = 1; i < pcrs.size(); i++) m = Math.max(m, Math.max(0, pcrs.get(i) - pcrs.get(i - 1)) / 27_000.0);
        return m;
    }

    double maxPatGapMs() {
        double m = 0;
        for (int i = 1; i < pats.size(); i++) m = Math.max(m, Math.max(0, pats.get(i) - pats.get(i - 1)) / 27_000.0);
        return m;
    }
}
