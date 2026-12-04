// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.InputStream;
import java.util.List;

/**
 * Which picture formats this device's decoder really reads, for the welcome's {@code image_types}: a 16-pixel HEIC and
 * AVIF in the app are decoded once, the way the photo screen decodes (BitmapFactory). An Android version's promise is
 * not enough: HEIF needs a HEVC decoder the maker may leave out, and AVIF came to BitmapFactory with Android 12 on some
 * devices and later on others.
 */
final class ImageProbe {
    private static volatile List<String> types;

    private ImageProbe() {
    }

    static List<String> types(Context c) {
        List<String> t = types;
        if (t == null) {
            boolean heif = android.os.Build.VERSION.SDK_INT >= 28 && reads(c, R.raw.probe_heif);
            boolean avif = android.os.Build.VERSION.SDK_INT >= 31 && reads(c, R.raw.probe_avif);
            types = t = ImageTypes.of(heif, avif);
            Log.i(LuchService.TAG, "image types: " + t);
        }
        return t;
    }

    private static boolean reads(Context c, int sample) {
        try (InputStream in = c.getResources().openRawResource(sample)) {
            Bitmap b = BitmapFactory.decodeStream(in);
            boolean ok = b != null && b.getWidth() == 16 && b.getHeight() == 16;
            if (b != null) b.recycle();
            return ok;
        } catch (Exception | OutOfMemoryError e) {
            return false;   // a decoder that throws reads nothing
        }
    }
}
