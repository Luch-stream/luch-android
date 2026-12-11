// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Build;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * The JPEG a DLNA TV gets (CastService.jpeg with fit): a 5000x1000 photo (wider than 4K, made in 10 MB of RGB 565:
 * the test fits an old emulator's heap too) stored sideways (EXIF: turn 90) comes out upright within 3840x2160 either
 * way round, baseline, with its length known before the TV's first request. Before Android 9 it is read in strips.
 */
@RunWith(AndroidJUnit4.class)
public class PhotoFitDeviceTest {
    @Test
    public void aBigSidewaysPhotoComesOutUprightBaselineAndWithin4k() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File f = new File(c.getCacheDir(), "fit-test-" + System.nanoTime() + ".jpg");
        Bitmap b = Bitmap.createBitmap(5000, 1000, Bitmap.Config.RGB_565);
        new Canvas(b).drawColor(Color.rgb(30, 120, 200));
        Paint p = new Paint();
        p.setColor(Color.WHITE);
        new Canvas(b).drawRect(0, 0, 500, 100, p);
        try (FileOutputStream o = new FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.JPEG, 90, o);
        }
        b.recycle();
        boolean turned = Build.VERSION.SDK_INT >= 24;
        if (turned) {
            android.media.ExifInterface e = new android.media.ExifInterface(f.getPath());
            e.setAttribute(android.media.ExifInterface.TAG_ORIENTATION,
                    String.valueOf(android.media.ExifInterface.ORIENTATION_ROTATE_90));
            e.saveAttributes();
        }
        try {
            ShareServer.Source s = CastService.jpeg(c, Uri.fromFile(f), true);
            long length = s.length();
            assertTrue("the length is known at the first request: " + length, length > 0);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            try (InputStream in = s.open(0)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
            }
            assertEquals(length, all.size());
            PhotoFit.Info info = PhotoFit.info(new java.io.ByteArrayInputStream(all.toByteArray()));
            assertNotNull(info);
            assertTrue("baseline", info.baseline);
            if (turned) {
                assertEquals(768, info.width);
                assertEquals(3840, info.height);
            } else {
                assertEquals(3840, info.width);
                assertEquals(768, info.height);
            }
            assertEquals("JPEG_LRG", PhotoFit.dlnaProfile(info.width, info.height));
            // upright: the white corner of the original is top right once turned 90, top left as it was
            Bitmap shown = android.graphics.BitmapFactory.decodeByteArray(all.toByteArray(), 0, all.size());
            int corner = turned ? shown.getPixel(shown.getWidth() - 5, 5) : shown.getPixel(5, 5);
            int far = turned ? shown.getPixel(5, shown.getHeight() - 5) : shown.getPixel(shown.getWidth() - 5, shown.getHeight() - 5);
            assertTrue("white where the corner went: " + Integer.toHexString(corner), Color.red(corner) > 200);
            assertTrue("blue elsewhere: " + Integer.toHexString(far), Color.blue(far) > 150 && Color.red(far) < 100);
            shown.recycle();
        } finally {
            f.delete();
        }
    }

    /**
     * A phone's real size: luch-parity's fixture, 6000x4000, progressive, EXIF orientation 6, from the test's assets
     * (no bitmap made here). Made to fit without the original's 96 MB in memory on any version (strips before
     * Android 9, a sample within the heap where an old decoder takes no regions of a progressive JPEG): upright,
     * within the box, baseline. Exactly 2160x3240 unless the heap made it smaller.
     */
    @Test
    public void aPhonesFullSizeProgressivePhotoFitsWithoutItsWholeBitmap() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File f = new File(c.getCacheDir(), "fit-big-" + System.nanoTime() + ".jpg");
        try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("photo-big.jpg");
             FileOutputStream o = new FileOutputStream(f)) {
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) o.write(buf, 0, n);
        }
        try {
            ShareServer.Source s = CastService.jpeg(c, Uri.fromFile(f), true);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            try (InputStream in = s.open(0)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
            }
            assertEquals(s.length(), all.size());
            PhotoFit.Info info = PhotoFit.info(new java.io.ByteArrayInputStream(all.toByteArray()));
            assertNotNull("a JPEG made, not the original sent", info);
            assertTrue("baseline (the original is progressive)", info.baseline);
            assertTrue("upright: " + info.width + "x" + info.height, info.height > info.width);
            assertTrue("within the box: " + info.width + "x" + info.height, info.height <= 3840 && info.width <= 2160);
            if (Runtime.getRuntime().maxMemory() >= 256L * 1024 * 1024) {
                assertEquals(2160, info.width);
                assertEquals(3240, info.height);
            }
        } finally {
            f.delete();
        }
    }
}
