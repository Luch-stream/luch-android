// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ColorSpace;
import android.graphics.Gainmap;
import android.graphics.ImageDecoder;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An Ultra HDR photo as one HDR10 picture (PROTOCOL.md 4a, {@code hdr}): a TV's menus are drawn in SDR, but its video
 * layer shows HDR, so the photo goes there as an HEVC Main 10 key frame. Android 14+, where the system reads the gain
 * map, on a phone whose encoder takes 10-bit pictures.
 */
final class HdrStill {
    private static final String TAG = "LuchHdrStill";
    private static final String HEVC = "video/hevc";
    private static final int HEAD = 256 * 1024;

    /** This phone's encoder for it; null when it has none. */
    static String encoder() {
        if (Build.VERSION.SDK_INT < 34) return null;
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!i.isEncoder() || !i.isHardwareAccelerated()) continue;
            for (String t : i.getSupportedTypes()) {
                if (!t.equalsIgnoreCase(HEVC)) continue;
                boolean p010 = false, main10 = false;
                MediaCodecInfo.CodecCapabilities c = i.getCapabilitiesForType(t);
                for (int f : c.colorFormats) p010 |= f == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010;
                for (MediaCodecInfo.CodecProfileLevel p : c.profileLevels) {
                    main10 |= p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                            || p.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10;
                }
                if (p010 && main10) return i.getName();
            }
        }
        return null;
    }

    /** Whether the photo says it has a gain map: its first bytes only. */
    static boolean has(Context c, Uri uri) {
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) return false;
            byte[] b = new byte[HEAD];
            int n = 0;
            for (int k; n < b.length && (k = in.read(b, n, b.length - n)) > 0; ) n += k;
            return HdrPixels.said(b, n);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The picture for the TV's fetch, made at the first and kept while the server has it. */
    static ShareServer.Source source(Context c, Uri uri, int maxW, int maxH) {
        return new ShareServer.Source() {
            private java.lang.ref.SoftReference<byte[]> made;
            private int size = -1;

            private synchronized byte[] made() throws IOException {
                byte[] b = made == null ? null : made.get();
                if (b == null) {
                    synchronized (HdrStill.class) {   // one at a time: each holds the photo whole
                        b = encode(c, uri, maxW, maxH);
                    }
                    made = new java.lang.ref.SoftReference<>(b);
                    size = b.length;
                }
                return b;
            }

            @Override
            public long length() {
                try {
                    return size >= 0 ? size : made().length;
                } catch (IOException e) {
                    Log.w(TAG, "HDR photo not made: " + e.getMessage());
                    return -1;
                }
            }

            @Override
            public InputStream open(long from) throws IOException {
                byte[] b = made();
                if (from > b.length) throw new IOException("short");
                return new java.io.ByteArrayInputStream(b, (int) from, b.length - (int) from);
            }
        };
    }

    /** The photo upright, within {@code maxW}x{@code maxH}: one Annex-B access unit with its parameter sets. */
    @TargetApi(34)
    static byte[] encode(Context c, Uri uri, int maxW, int maxH) throws IOException {
        String encoder = encoder();
        if (encoder == null) throw new IOException("no 10-bit HEVC encoder");
        long t0 = SystemClock.elapsedRealtime();
        Bitmap b = ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.getContentResolver(), uri), (d, info, src) -> {
            int[] to = HdrPixels.size(info.getSize().getWidth(), info.getSize().getHeight(), maxW, maxH);
            d.setTargetSize(to[0], to[1]);
            ColorSpace cs = info.getColorSpace();
            if (cs == null || !cs.isSrgb()) d.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.DISPLAY_P3));
            d.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
        try {
            Gainmap g = b.getGainmap();
            if (g == null) throw new IOException("no gain map");
            int w = b.getWidth(), h = b.getHeight();
            Bitmap map = g.getGainmapContents();
            int mw = map.getWidth(), mh = map.getHeight();
            // One channel comes as alpha alone: the same gain for all three
            boolean alpha = map.getConfig() == Bitmap.Config.ALPHA_8;
            Bitmap soft = map.getConfig() == Bitmap.Config.ARGB_8888 || alpha ? map : map.copy(Bitmap.Config.ARGB_8888, false);
            int[] gains = new int[mw * mh];
            soft.getPixels(gains, 0, mw, 0, 0, mw, mh);
            if (alpha) for (int i = 0; i < gains.length; i++) gains[i] = (gains[i] >>> 24) * 0x010101;
            ColorSpace cs = b.getColorSpace();
            HdrPixels px = new HdrPixels(g.getRatioMin(), g.getRatioMax(), g.getGamma(), g.getEpsilonSdr(), g.getEpsilonHdr(),
                    cs != null && !cs.isSrgb());
            long t1 = SystemClock.elapsedRealtime();
            byte[] au = encode(encoder, b, px, gains, mw, mh, w, h);
            Log.i(TAG, "HDR photo: " + w + "x" + h + ", gain map " + mw + "x" + mh + " to " + g.getRatioMax()[0] + "x, "
                    + au.length / 1024 + " KB by " + encoder + ", read in " + (t1 - t0) + " ms, made in "
                    + (SystemClock.elapsedRealtime() - t1) + " ms");
            return au;
        } catch (OutOfMemoryError e) {
            throw new IOException("too big", e);
        } finally {
            b.recycle();
        }
    }

    @TargetApi(34)
    private static byte[] encode(String name, Bitmap pic, HdrPixels px, int[] map, int mw, int mh, int w, int h) throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(HEVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10);
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 100_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        // One picture, looked at for long: the rate control's guess for a video's first frame loses its fine detail
        f.setInteger(MediaFormat.KEY_VIDEO_QP_I_MIN, 4);
        f.setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 16);
        f.setInteger(MediaFormat.KEY_VIDEO_QP_MAX, 16);
        MediaCodec e = MediaCodec.createByCodecName(name);
        ByteArrayOutputStream au = new ByteArrayOutputStream();
        try {
            e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            e.start();
            boolean fed = false, eos = false, key = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long until = SystemClock.elapsedRealtime() + 10_000;
            while (!key && SystemClock.elapsedRealtime() < until) {
                if (!eos) {
                    int i = e.dequeueInputBuffer(20_000);
                    if (i >= 0 && !fed) {
                        Image img = e.getInputImage(i);
                        if (img == null) throw new IOException("the encoder takes no picture by planes");
                        fill(img, pic, px, map, mw, mh, w, h);
                        e.queueInputBuffer(i, 0, w * h * 3, 0, 0);
                        fed = true;
                    } else if (i >= 0) {
                        e.queueInputBuffer(i, 0, 0, 33_333, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        eos = true;
                    }
                }
                int o = e.dequeueOutputBuffer(info, 20_000);
                if (o < 0) continue;
                ByteBuffer b = e.getOutputBuffer(o);
                if (b != null) {
                    byte[] data = new byte[info.size];
                    b.position(info.offset);
                    b.get(data);
                    au.write(data, 0, data.length);
                }
                key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                e.releaseOutputBuffer(o, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            if (!key) throw new IOException("the encoder made no key frame of the photo");
            return au.toByteArray();
        } catch (RuntimeException failed) {
            throw new IOException("the HEVC encoder refused the photo: " + failed, failed);
        } finally {
            try {
                e.stop();
            } catch (RuntimeException ignored) {
                // not started
            }
            e.release();
        }
    }

    /** The picture into the encoder's P010 planes (the codes in the high ten bits), two rows at a time on every core. */
    private static void fill(Image img, Bitmap pic, HdrPixels px, int[] map, int mw, int mh, int w, int h) throws IOException {
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer();
        int yr = p[0].getRowStride(), ur = p[1].getRowStride();
        if (p[0].getPixelStride() != 2 || p[1].getPixelStride() != 4) throw new IOException("the encoder's planes are not P010");
        AtomicInteger next = new AtomicInteger();
        RuntimeException[] failed = new RuntimeException[1];
        Thread[] on = new Thread[Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()))];
        for (int t = 0; t < on.length; t++) {
            on[t] = new Thread(() -> {
                int[] a = new int[w], b = new int[w];
                short[] y0 = new short[w], y1 = new short[w], uv = new short[w];
                ShortBuffer ys = shorts(yb), us = shorts(ub);
                try {
                    for (int y; (y = next.getAndAdd(2)) < h; ) {
                        pic.getPixels(a, 0, w, 0, y, w, 1);
                        pic.getPixels(b, 0, w, 0, y + 1, w, 1);
                        px.rows(a, b, w, h, y, map, mw, mh, y0, y1, uv);
                        put(ys, y * yr / 2, y0);
                        put(ys, (y + 1) * yr / 2, y1);
                        put(us, y / 2 * ur / 2, uv);
                    }
                } catch (RuntimeException e) {
                    synchronized (failed) {
                        failed[0] = e;
                    }
                }
            }, "hdr-photo");
            on[t].start();
        }
        for (Thread t : on) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                next.set(h);
                throw new IOException("interrupted");
            }
        }
        if (failed[0] != null) throw failed[0];
    }

    private static ShortBuffer shorts(ByteBuffer b) {
        ByteBuffer d = b.duplicate();
        d.position(0);
        return d.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
    }

    private static void put(ShortBuffer to, int at, short[] row) {
        for (int i = 0; i < row.length; i++) row[i] <<= 6;
        to.position(at);
        to.put(row, 0, Math.min(row.length, to.remaining()));   // the last row's end may be cut by the plane's view
    }

    private HdrStill() {
    }
}
