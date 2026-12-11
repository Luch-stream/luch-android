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
 * The JPEG a DLNA TV gets (CastService.jpeg with fit): a 6000x4000 photo stored sideways (EXIF: turn 90) comes out
 * upright within 3840x2160 either way round, baseline, with its length known before the TV's first request.
 */
@RunWith(AndroidJUnit4.class)
public class PhotoFitDeviceTest {
    @Test
    public void aBigSidewaysPhotoComesOutUprightBaselineAndWithin4k() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        File f = new File(c.getCacheDir(), "fit-test-" + System.nanoTime() + ".jpg");
        Bitmap b = Bitmap.createBitmap(6000, 4000, Bitmap.Config.ARGB_8888);
        new Canvas(b).drawColor(Color.rgb(30, 120, 200));
        Paint p = new Paint();
        p.setColor(Color.WHITE);
        new Canvas(b).drawRect(0, 0, 600, 400, p);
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
                assertEquals(2160, info.width);
                assertEquals(3240, info.height);
            } else {
                assertEquals(3240, info.width);
                assertEquals(2160, info.height);
            }
            assertEquals("JPEG_LRG", PhotoFit.dlnaProfile(info.width, info.height));
        } finally {
            f.delete();
        }
    }
}
