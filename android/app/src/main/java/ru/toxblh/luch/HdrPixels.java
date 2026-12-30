// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * An Ultra HDR photo's pixels as HDR10 (PROTOCOL.md 4a, {@code hdr}): the SDR picture times its gain map (ISO 21496-1:
 * per channel, {@code hdr = (sdr + eps_sdr) * 2^(log2(min) + (log2(max) - log2(min)) * g^(1/gamma)) - eps_hdr}), SDR
 * white at 203 nits (BT.2408), BT.2020 primaries, PQ, 10-bit limited YCbCr 4:2:0. Plain Java, for JVM tests.
 */
final class HdrPixels {
    static final float WHITE_NITS = 203f;
    private static final float[] P3 = {.753833f, .198597f, .047570f, .045744f, .941777f, .012479f, -.001210f, .017602f, .983609f};
    private static final float[] BT709 = {.627404f, .329283f, .043313f, .069097f, .919540f, .011362f, .016391f, .088013f, .895595f};
    /** PQ by the square root of the light: even steps there are fine enough for 10 bits. */
    private static final int PQ_STEPS = 1 << 16;
    private static volatile float[] pqTable;

    private final float[] linear = new float[256];
    /** gain[channel][gain map value] */
    private final float[][] gain = new float[3][256];
    private final float[] epsSdr, epsHdr, m;
    private final float[] pq = pqTable();

    /** The ratios are linear, as android.graphics.Gainmap gives them; {@code p3}: Display P3 primaries, else sRGB's. */
    HdrPixels(float[] min, float[] max, float[] gamma, float[] epsSdr, float[] epsHdr, boolean p3) {
        this.epsSdr = epsSdr;
        this.epsHdr = epsHdr;
        m = p3 ? P3 : BT709;
        for (int i = 0; i < 256; i++) {
            double s = i / 255.0;
            linear[i] = (float) (s <= 0.04045 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4));
        }
        for (int c = 0; c < 3; c++) {
            double lo = log2(min[c]), hi = log2(max[c]);
            for (int i = 0; i < 256; i++) {
                gain[c][i] = (float) Math.pow(2, lo + (hi - lo) * Math.pow(i / 255.0, 1.0 / gamma[c]));
            }
        }
    }

    private static double log2(double v) {
        return Math.log(v) / Math.log(2);
    }

    /** SMPTE ST 2084's inverse EOTF: the 0 to 1 signal of {@code nits}. */
    static double pq(double nits) {
        double y = Math.pow(Math.max(0, Math.min(1, nits / 10000)), 0.1593017578125);
        return Math.pow((0.8359375 + 18.8515625 * y) / (1 + 18.6875 * y), 78.84375);
    }

    private static float[] pqTable() {
        float[] t = pqTable;
        if (t != null) return t;
        t = new float[PQ_STEPS + 1];
        for (int i = 0; i <= PQ_STEPS; i++) {
            double r = i / (double) PQ_STEPS;
            t[i] = (float) pq(r * r * 10000);
        }
        return pqTable = t;
    }

    /**
     * Two rows of ARGB pixels into 10-bit codes: {@code y0}, {@code y1} a row each, {@code uv} the two rows' CbCr pairs.
     * {@code map}: the whole gain map as ARGB, {@code mw}x{@code mh}, read between its pixels; {@code row} is the upper
     * one's place in a picture {@code h} high.
     */
    void rows(int[] argb0, int[] argb1, int w, int h, int row, int[] map, int mw, int mh, short[] y0, short[] y1, short[] uv) {
        float[] a = new float[3], b = new float[3], c = new float[3], d = new float[3];
        for (int x = 0; x < w; x += 2) {
            int x1 = Math.min(x + 1, w - 1);
            pixel(argb0[x], x, row, w, h, map, mw, mh, a);
            pixel(argb0[x1], x1, row, w, h, map, mw, mh, b);
            pixel(argb1[x], x, row + 1, w, h, map, mw, mh, c);
            pixel(argb1[x1], x1, row + 1, w, h, map, mw, mh, d);
            y0[x] = luma(a);
            y0[x1] = luma(b);
            y1[x] = luma(c);
            y1[x1] = luma(d);
            float r = (a[0] + b[0] + c[0] + d[0]) / 4, g = (a[1] + b[1] + c[1] + d[1]) / 4, bl = (a[2] + b[2] + c[2] + d[2]) / 4;
            float y = .2627f * r + .6780f * g + .0593f * bl;
            uv[x] = code(512 + 896 * (bl - y) / 1.8814f, 64, 960);
            uv[x + 1] = code(512 + 896 * (r - y) / 1.4746f, 64, 960);
        }
    }

    private static short luma(float[] p) {
        return code(64 + 876 * (.2627f * p[0] + .6780f * p[1] + .0593f * p[2]), 64, 940);
    }

    private static short code(float v, int lo, int hi) {
        return (short) Math.max(lo, Math.min(hi, (int) (v + .5f)));
    }

    /** One pixel's PQ-coded BT.2020 R'G'B', 0 to 1. */
    private void pixel(int argb, int x, int y, int w, int h, int[] map, int mw, int mh, float[] out) {
        float gx = Math.max(0, Math.min(mw - 1, (x + .5f) * mw / w - .5f)), gy = Math.max(0, Math.min(mh - 1, (y + .5f) * mh / h - .5f));
        int ix = (int) gx, iy = (int) gy, ix1 = Math.min(ix + 1, mw - 1), iy1 = Math.min(iy + 1, mh - 1);
        float fx = gx - ix, fy = gy - iy;
        int p00 = map[iy * mw + ix], p01 = map[iy * mw + ix1], p10 = map[iy1 * mw + ix], p11 = map[iy1 * mw + ix1];
        float r = 0, g = 0, b = 0;
        for (int c = 0; c < 3; c++) {
            int s = 16 - 8 * c;
            float[] k = gain[c];
            float q = (k[p00 >> s & 255] * (1 - fx) + k[p01 >> s & 255] * fx) * (1 - fy)
                    + (k[p10 >> s & 255] * (1 - fx) + k[p11 >> s & 255] * fx) * fy;
            float v = (linear[argb >> s & 255] + epsSdr[c]) * q - epsHdr[c];
            if (c == 0) r = v;
            else if (c == 1) g = v;
            else b = v;
        }
        out[0] = coded(m[0] * r + m[1] * g + m[2] * b);
        out[1] = coded(m[3] * r + m[4] * g + m[5] * b);
        out[2] = coded(m[6] * r + m[7] * g + m[8] * b);
    }

    private float coded(float light) {
        if (!(light > 0)) return pq[0];
        return pq[(int) (Math.sqrt(Math.min(1f, light * WHITE_NITS / 10000f)) * PQ_STEPS + .5)];
    }

    /** Whether a file that starts with {@code head} says it has a gain map (Ultra HDR's XMP, or ISO 21496-1's name). */
    static boolean said(byte[] head, int n) {
        return find(head, n, "hdrgm:Version") || find(head, n, "urn:iso:std:iso:ts:21496:-1");
    }

    private static boolean find(byte[] in, int n, String what) {
        byte[] w = what.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        next:
        for (int i = 0; i + w.length <= n; i++) {
            for (int k = 0; k < w.length; k++) if (in[i + k] != w[k]) continue next;
            return true;
        }
        return false;
    }

    /** A welcome's {@code photo_hdr}, "WxH"; null for none or nonsense. */
    static int[] max(String said) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("([1-9][0-9]{2,4})x([1-9][0-9]{2,4})").matcher(said == null ? "" : said);
        return m.matches() ? new int[]{Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))} : null;
    }

    /** The size a {@code w}x{@code h} photo is made in for a receiver that takes {@code maxW}x{@code maxH}: even, never larger. */
    static int[] size(int w, int h, int maxW, int maxH) {
        double k = Math.min(1, Math.min(maxW / (double) w, maxH / (double) h));
        return new int[]{Math.max(2, (int) (w * k) & ~1), Math.max(2, (int) (h * k) & ~1)};
    }
}
