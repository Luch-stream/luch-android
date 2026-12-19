// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * A photo as one H.264 IDR picture for an AirPlay TV's mirroring session ({@link AirPlayStills.Coder}): the JPEG
 * (already upright, PhotoFit) decoded no larger than needed, fitted into the TV's picture with black bars, turned
 * into YUV 4:2:0 (BT.601, limited range) and given to the phone's H.264 encoder as its only frame, at a high bit rate
 * for sharp text. What comes out (the parameter sets and the IDR) is one Annex-B access unit.
 */
final class StillEncoder implements AirPlayStills.Coder {
    private static final long WAIT_US = 100_000;

    static void install() {
        AirPlayStills.coder = new StillEncoder();
    }

    @Override
    public byte[] encode(byte[] jpeg, int w, int h) throws IOException {
        Bitmap pic = fitted(jpeg, w, h);
        try {
            return encode(pic, w, h);
        } finally {
            pic.recycle();
        }
    }

    /** The photo in the middle of a black w x h picture, as large as fits. */
    private static Bitmap fitted(byte[] jpeg, int w, int h) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) throw new IOException("the photo does not decode");
        int sample = 1;
        while (o.outWidth / (sample * 2) >= w && o.outHeight / (sample * 2) >= h) sample *= 2;
        BitmapFactory.Options d = new BitmapFactory.Options();
        d.inSampleSize = sample;
        Bitmap src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, d);
        if (src == null) throw new IOException("the photo does not decode");
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        c.drawColor(Color.BLACK);
        double k = Math.min(w / (double) src.getWidth(), h / (double) src.getHeight());
        int dw = (int) Math.round(src.getWidth() * k), dh = (int) Math.round(src.getHeight() * k);
        int x = (w - dw) / 2, y = (h - dh) / 2;
        c.drawBitmap(src, null, new Rect(x, y, x + dw, y + dh), new Paint(Paint.FILTER_BITMAP_FLAG));
        src.recycle();
        return out;
    }

    private static byte[] encode(Bitmap pic, int w, int h) throws IOException {
        String name = Sender.encoderFor("video/avc");
        if (name == null) throw new IOException("this phone has no H.264 encoder");
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 40_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        MediaCodec e = MediaCodec.createByCodecName(name);
        ByteArrayOutputStream au = new ByteArrayOutputStream();
        try {
            e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            e.start();
            int[] argb = new int[w * h];
            pic.getPixels(argb, 0, w, 0, 0, w, h);
            boolean fed = false, eos = false, key = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long until = System.nanoTime() + 5_000_000_000L;
            while (!key && System.nanoTime() < until) {
                if (!eos) {
                    int i = e.dequeueInputBuffer(WAIT_US);
                    if (i >= 0) {
                        if (!fed) {
                            Image img = e.getInputImage(i);
                            if (img == null) throw new IOException("the encoder takes no picture by planes");
                            fill(img, argb, w, h);
                            e.queueInputBuffer(i, 0, w * h * 3 / 2, 0, 0);
                            fed = true;
                        } else {
                            e.queueInputBuffer(i, 0, 0, 33_333, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eos = true;
                        }
                    }
                }
                int o = e.dequeueOutputBuffer(info, WAIT_US);
                if (o < 0) continue;
                ByteBuffer b = e.getOutputBuffer(o);
                byte[] data = new byte[info.size];
                if (b != null) {
                    b.position(info.offset);
                    b.get(data);
                }
                au.write(data, 0, data.length);
                if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) key = true;
                e.releaseOutputBuffer(o, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            if (!key) throw new IOException("the encoder made no key frame of the photo");
            return au.toByteArray();
        } catch (RuntimeException failed) {
            throw new IOException("the H.264 encoder refused the photo: " + failed, failed);
        } finally {
            try {
                e.stop();
            } catch (RuntimeException ignored) {
                // not started
            }
            e.release();
        }
    }

    /** ARGB pixels into the encoder's YUV 4:2:0 planes, whatever their strides (BT.601, limited range). */
    private static void fill(Image img, int[] argb, int w, int h) {
        Image.Plane[] p = img.getPlanes();
        ByteBuffer yb = p[0].getBuffer(), ub = p[1].getBuffer(), vb = p[2].getBuffer();
        int yr = p[0].getRowStride(), yp = p[0].getPixelStride();
        int ur = p[1].getRowStride(), up = p[1].getPixelStride();
        int vr = p[2].getRowStride(), vp = p[2].getPixelStride();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = argb[y * w + x];
                int r = c >> 16 & 0xFF, g = c >> 8 & 0xFF, b = c & 0xFF;
                yb.put(y * yr + x * yp, (byte) (((66 * r + 129 * g + 25 * b + 128) >> 8) + 16));
                if ((x & 1) == 0 && (y & 1) == 0) {
                    int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    ub.put((y / 2) * ur + (x / 2) * up, (byte) u);
                    vb.put((y / 2) * vr + (x / 2) * vp, (byte) v);
                }
            }
        }
    }
}
