// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;

/**
 * A photo for a TV without Luch that shows it by link (DLNA): a JPEG made on the phone, upright, sRGB, baseline,
 * no larger than {@link #LONG}x{@link #SHORT} either way round, so the TV's own photo viewer can take it. An LG
 * webOS renderer showed black for a phone's original (a 50 MP or Ultra HDR JPEG with its gain map). Its DLNA profile
 * (JPEG_SM, JPEG_MED, JPEG_LRG) goes in the DIDL-Lite and in the HTTP answer alike. Plain Java, for the JVM tests;
 * the decoding and encoding are CastService's.
 */
final class PhotoFit {
    /** The long side and the short side at most: a 4K panel, whichever way the photo stands. */
    static final int LONG = 3840, SHORT = 2160;
    /** The JPEG's quality: a photo, not a thumbnail. */
    static final int QUALITY = 90;

    private PhotoFit() {
    }

    /** {@code w}x{@code h} made to fit LONG x SHORT either way round, keeping its shape; never made bigger. */
    static int[] size(int w, int h) {
        w = Math.max(1, w);
        h = Math.max(1, h);
        int lng = Math.max(w, h), shrt = Math.min(w, h);
        double scale = Math.min(1.0, Math.min((double) LONG / lng, (double) SHORT / shrt));
        return new int[]{Math.max(1, (int) Math.round(w * scale)), Math.max(1, (int) Math.round(h * scale))};
    }

    /** The largest power of two a decoder may divide {@code w}x{@code h} by and stay at least {@code tw}x{@code th}. */
    static int sample(int w, int h, int tw, int th) {
        int s = 1;
        while (w / (s * 2) >= tw && h / (s * 2) >= th) s *= 2;
        return s;
    }

    /** DLNA's JPEG profile for a picture of this size (up to 640x480, 1024x768, 4096x4096); null beyond them all. */
    static String dlnaProfile(int w, int h) {
        int lng = Math.max(w, h), shrt = Math.min(w, h);
        if (lng <= 640 && shrt <= 480) return "JPEG_SM";
        if (lng <= 1024 && shrt <= 768) return "JPEG_MED";
        if (lng <= 4096 && shrt <= 4096) return "JPEG_LRG";
        return null;
    }

    /**
     * The DLNA words for a picture, the same in the DIDL-Lite's protocolInfo and in the HTTP answer's
     * {@code contentFeatures.dlna.org} (as luchd's cast::DLNA_PHOTO): interactive, no seeks; with {@code profile}
     * the JPEG's profile and CI=1 (made here), without it as before.
     */
    static String features(String profile) {
        if (profile == null) return ShareServer.DLNA_PHOTO;
        return "DLNA.ORG_PN=" + profile + ";DLNA.ORG_OP=00;DLNA.ORG_CI=1;DLNA.ORG_FLAGS=00D00000000000000000000000000000";
    }

    /** What a JPEG's header says: its size and whether it is baseline (SOF0/SOF1), not progressive. */
    static final class Info {
        final int width, height;
        final boolean baseline;

        Info(int width, int height, boolean baseline) {
            this.width = width;
            this.height = height;
            this.baseline = baseline;
        }
    }

    /** Reads the markers up to the first SOFn; null when it is not a JPEG or has none. */
    static Info info(InputStream in) throws IOException {
        if (in.read() != 0xFF || in.read() != 0xD8) return null;
        while (true) {
            int b = in.read();
            if (b < 0) return null;
            if (b != 0xFF) continue;
            int marker;
            do {
                marker = in.read();
            } while (marker == 0xFF);
            if (marker < 0 || marker == 0xD9 || marker == 0xDA) return null;
            if (marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) continue;   // no length
            int len = (in.read() << 8) | in.read();
            if (len < 2) return null;
            boolean sof = marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC;
            if (sof) {
                in.read();   // precision
                int h = (in.read() << 8) | in.read();
                int w = (in.read() << 8) | in.read();
                return new Info(w, h, marker == 0xC0 || marker == 0xC1);
            }
            for (long left = len - 2; left > 0; ) {
                long n = in.skip(left);
                if (n <= 0) {
                    if (in.read() < 0) return null;
                    n = 1;
                }
                left -= n;
            }
        }
    }
}
