// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * A Matroska file of one picture subtitle track (PGS, DVD's VobSub, DVB), as a sender serves it beside a converted film
 * to a receiver that lists its format in {@code sub_types} (PROTOCOL.md 4b, {@code p<k>.mks}): the track's packets as
 * they are, their times from the film's start, its language, name and the file's default and forced marks; Cues before
 * the clusters, so that a player seeks in it. Plain Java, for JVM tests; {@code ConvertJob} reads the packets.
 */
final class Mks {
    /** Matroska's codec IDs by the MIME types Media3 names the formats with. */
    static String codecId(String mime) {
        switch (mime) {
            case "application/pgs": return "S_HDMV/PGS";
            case "application/vobsub": return "S_VOBSUB";
            case "application/dvbsubs": return "S_DVBSUB";
            default: return null;
        }
    }

    private final String codec, lang, name;
    private final byte[] codecPrivate;
    private final boolean isDefault, forced;
    private final List<long[]> times = new ArrayList<>();
    private final List<byte[]> packets = new ArrayList<>();
    private long last = Long.MIN_VALUE;

    /**
     * A file of a track of {@code mime} ({@link #codecId}); {@code codecPrivate} its configuration as the film's
     * (VobSub's index, DVB's page ids; null: none), {@code lang} its ISO 639-2 language ("" none), {@code name} its
     * title ("" none).
     */
    Mks(String mime, byte[] codecPrivate, String lang, String name, boolean isDefault, boolean forced) {
        this.codec = codecId(mime);
        if (codec == null) throw new IllegalArgumentException("not a picture subtitle format: " + mime);
        this.codecPrivate = codecPrivate;
        this.lang = lang == null || lang.isEmpty() ? "und" : lang;
        this.name = name == null ? "" : name;
        this.isDefault = isDefault;
        this.forced = forced;
    }

    /**
     * One packet at {@code us} from the film's start; one before it, or going back in time (a wrap, a jump in the
     * film), is left out, as luchd's muxer does. False when left out.
     */
    boolean add(long us, byte[] data) {
        if (us < 0 || us < last || data == null || data.length == 0) return false;
        last = us;
        times.add(new long[]{us});
        packets.add(data);
        return true;
    }

    /** Packets in it. */
    int size() {
        return packets.size();
    }

    // ---- EBML ----

    private static final int EBML = 0x1A45DFA3, SEGMENT = 0x18538067, INFO = 0x1549A966, TRACKS = 0x1654AE6B,
            TRACK_ENTRY = 0xAE, CUES = 0x1C53BB6B, CUE_POINT = 0xBB, CUE_TRACK_POSITIONS = 0xB7, CLUSTER = 0x1F43B675,
            SIMPLE_BLOCK = 0xA3;

    /** A cluster spans at most this long, so that its blocks' 16-bit times (in ms) fit. */
    private static final long CLUSTER_MS = 30_000;

    private static byte[] id(int id) {
        int n = id > 0xFFFFFF ? 4 : id > 0xFFFF ? 3 : id > 0xFF ? 2 : 1;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (id >>> (8 * (n - 1 - i)));
        return b;
    }

    /** An element's size as an EBML variable-length integer. */
    private static byte[] size(long v) {
        int n = 1;
        while (n < 8 && v >= (1L << (7 * n)) - 1) n++;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (v >>> (8 * (n - 1 - i)));
        b[0] |= (byte) (1 << (8 - n));
        return b;
    }

    private static byte[] element(int id, byte[]... parts) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p, 0, p.length);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] i = id(id), s = size(body.size());
        o.write(i, 0, i.length);
        o.write(s, 0, s.length);
        byte[] b = body.toByteArray();
        o.write(b, 0, b.length);
        return o.toByteArray();
    }

    private static byte[] uint(int id, long v) {
        int n = 1;
        while (n < 8 && (v >>> (8 * n)) != 0) n++;
        return fixed(id, v, n);
    }

    /** An unsigned integer in {@code n} bytes, so that its element's length does not hang on its value. */
    private static byte[] fixed(int id, long v, int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (v >>> (8 * (n - 1 - i)));
        return element(id, b);
    }

    private static byte[] string(int id, String s) {
        return element(id, s.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] dbl(int id, double v) {
        return fixed(id, Double.doubleToLongBits(v), 8);
    }

    /** The whole file; {@code durUs} the film's length (a player's seek map needs it). */
    byte[] bytes(long durUs) {
        byte[] head = element(EBML, uint(0x4286, 1), uint(0x42F7, 1), uint(0x42F2, 4), uint(0x42F3, 8),
                string(0x4282, "matroska"), uint(0x4287, 4), uint(0x4285, 2));
        long endUs = Math.max(durUs, times.isEmpty() ? 0 : times.get(times.size() - 1)[0] + 1000);
        byte[] info = element(INFO, uint(0x2AD7B1, 1_000_000), string(0x4D80, "Luch"), string(0x5741, "Luch"),
                dbl(0x4489, Math.max(1, endUs / 1000.0)));
        List<byte[]> entry = new ArrayList<>();
        entry.add(uint(0xD7, 1));
        entry.add(uint(0x73C5, 1));
        entry.add(uint(0x83, 0x11));
        entry.add(uint(0x88, isDefault ? 1 : 0));
        entry.add(uint(0x55AA, forced ? 1 : 0));
        entry.add(uint(0x9C, 0));
        entry.add(string(0x22B59C, lang));
        if (!name.isEmpty()) entry.add(string(0x536E, name));
        entry.add(string(0x86, codec));
        if (codecPrivate != null && codecPrivate.length > 0) entry.add(element(0x63A2, codecPrivate));
        byte[] tracks = element(TRACKS, element(TRACK_ENTRY, entry.toArray(new byte[0][])));
        // the clusters, each starting at its first packet's time: their lengths reckoned, their bytes written once
        List<int[]> spans = new ArrayList<>();
        List<Long> clusterMs = new ArrayList<>();
        List<Long> clusterLen = new ArrayList<>();
        int i = 0;
        while (i < packets.size()) {
            long start = times.get(i)[0] / 1000;
            int from = i;
            long body = uint(0xE7, start).length;
            while (i < packets.size() && times.get(i)[0] / 1000 - start <= CLUSTER_MS) {
                long n = 4 + packets.get(i).length;
                body += 1 + size(n).length + n;
                i++;
            }
            spans.add(new int[]{from, i});
            clusterMs.add(start);
            clusterLen.add(body);
        }
        // Cues of fixed-length numbers: its length is known before the clusters' places are
        int cuesLen = cues(clusterMs, new long[clusterMs.size()]).length;
        long[] at = new long[spans.size()];
        long pos = info.length + tracks.length + cuesLen;
        for (int k = 0; k < spans.size(); k++) {
            at[k] = pos;
            pos += id(CLUSTER).length + size(clusterLen.get(k)).length + clusterLen.get(k);
        }
        byte[] cues = cues(clusterMs, at);
        long total = head.length + id(SEGMENT).length + size(pos).length + pos;
        if (total > Integer.MAX_VALUE - 64) throw new IllegalStateException("too big: " + total + " bytes");
        ByteArrayOutputStream o = new ByteArrayOutputStream((int) total);
        write(o, head);
        write(o, id(SEGMENT));
        write(o, size(pos));
        write(o, info);
        write(o, tracks);
        write(o, cues);
        for (int k = 0; k < spans.size(); k++) {
            write(o, id(CLUSTER));
            write(o, size(clusterLen.get(k)));
            long start = clusterMs.get(k);
            write(o, uint(0xE7, start));
            for (int j = spans.get(k)[0]; j < spans.get(k)[1]; j++) {
                byte[] p = packets.get(j);
                long rel = times.get(j)[0] / 1000 - start;
                write(o, id(SIMPLE_BLOCK));
                write(o, size(4 + p.length));
                // track 1, the time from the cluster's, a key frame
                write(o, new byte[]{(byte) 0x81, (byte) (rel >> 8), (byte) rel, (byte) 0x80});
                write(o, p);
            }
        }
        return o.toByteArray();
    }

    private static void write(ByteArrayOutputStream o, byte[] b) {
        o.write(b, 0, b.length);
    }

    /** One cue point a cluster (none at all: one at the start, so the element is there). */
    private static byte[] cues(List<Long> ms, long[] at) {
        List<byte[]> points = new ArrayList<>();
        for (int k = 0; k < ms.size(); k++) {
            points.add(element(CUE_POINT, fixed(0xB3, ms.get(k), 8),
                    element(CUE_TRACK_POSITIONS, uint(0xF7, 1), fixed(0xF1, at[k], 8))));
        }
        return element(CUES, points.toArray(new byte[0][]));
    }
}
