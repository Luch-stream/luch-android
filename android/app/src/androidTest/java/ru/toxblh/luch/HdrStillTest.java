// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Gainmap;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * An Ultra HDR JPEG becomes one HDR10 key frame ({@link HdrStill}): white where the gain map lifts it 4 times comes out
 * at 812 nits, white where it does not at 203. {@code -e hdrPhoto <file>}: that file is made too, into the cache.
 */
@RunWith(AndroidJUnit4.class)
public class HdrStillTest {
    private final Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();

    @Test
    public void theGainMapComesOutAsLight() throws Exception {
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 34 && HdrStill.encoder() != null);
        Bitmap b = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.WHITE);
        Bitmap g = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888);
        for (int y = 0; y < 180; y++) for (int x = 0; x < 320; x++) g.setPixel(x, y, x < 160 ? Color.BLACK : Color.WHITE);
        Gainmap m = new Gainmap(g);
        m.setRatioMax(4, 4, 4);
        m.setDisplayRatioForFullHdr(4);
        b.setGainmap(m);
        File f = new File(c.getCacheDir(), "hdr-test.jpg");
        try (FileOutputStream o = new FileOutputStream(f)) {
            assertTrue(b.compress(Bitmap.CompressFormat.JPEG, 95, o));
        }
        assertTrue(HdrStill.has(c, Uri.fromFile(f)));
        int[] luma = decode(HdrStill.encode(c, Uri.fromFile(f), 3840, 2160), 1280, 720);
        assertEquals(64 + 876 * HdrPixels.pq(203), luma[0], 8);
        assertEquals(64 + 876 * HdrPixels.pq(812), luma[1], 8);
        b.setGainmap(null);
        try (FileOutputStream o = new FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.JPEG, 95, o);
        }
        assertFalse(HdrStill.has(c, Uri.fromFile(f)));
        f.delete();
    }

    @Test
    public void aGivenPhotoIsMade() throws Exception {
        String at = InstrumentationRegistry.getArguments().getString("hdrPhoto");
        Assume.assumeTrue(at != null);
        Uri u = Uri.fromFile(new File(at));
        assertTrue(HdrStill.has(c, u));
        try (FileOutputStream o = new FileOutputStream(new File(c.getCacheDir(), "hdr-photo.h265"))) {
            o.write(HdrStill.encode(c, u, 3840, 2160));
        }
    }

    /** The luma a quarter and three quarters across the middle row, by this phone's decoder. */
    private static int[] decode(byte[] au, int w, int h) throws Exception {
        MediaFormat f = MediaFormat.createVideoFormat("video/hevc", w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010);
        MediaCodec d = MediaCodec.createDecoderByType("video/hevc");
        try {
            d.configure(f, null, null, 0);
            d.start();
            boolean fed = false, eos = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            for (int n = 0; n < 300; n++) {
                int i = eos ? -1 : d.dequeueInputBuffer(10_000);
                if (i >= 0 && !fed) {
                    ByteBuffer b = d.getInputBuffer(i);
                    b.put(au);
                    d.queueInputBuffer(i, 0, au.length, 0, 0);
                    fed = true;
                } else if (i >= 0) {
                    d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    eos = true;
                }
                int o = d.dequeueOutputBuffer(info, 10_000);
                if (o < 0 || info.size == 0) continue;
                MediaFormat out = d.getOutputFormat();
                assertEquals(MediaFormat.COLOR_TRANSFER_ST2084, out.getInteger(MediaFormat.KEY_COLOR_TRANSFER));
                assertEquals(MediaFormat.COLOR_STANDARD_BT2020, out.getInteger(MediaFormat.KEY_COLOR_STANDARD));
                Image img = d.getOutputImage(o);
                Image.Plane p = img.getPlanes()[0];
                ByteBuffer y = p.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
                int row = h / 2 * p.getRowStride();
                return new int[]{(y.getShort(row + w / 4 * 2) & 0xFFFF) >> 6, (y.getShort(row + w * 3 / 4 * 2) & 0xFFFF) >> 6};
            }
            throw new AssertionError("no picture");
        } finally {
            d.release();
        }
    }
}
