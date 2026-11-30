// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.graphics.Point;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The gallery's pictures on the phone: small ones for the grid (the system's own thumbnails: {@code loadThumbnail} on
 * Android 10+, MediaStore's or the document provider's before it), and one fitted to the screen for the pager. The
 * TV gets the original file instead (ShareServer); these never leave the phone. A cache of a seventh of the app's
 * memory, three threads, and a view scrolled away before its turn is skipped.
 */
final class Thumbs {
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final ExecutorService big = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> cache;

    Thumbs(Context context) {
        this.context = context.getApplicationContext();
        int kb = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 1024 / 7);
        cache = new LruCache<String, Bitmap>(kb) {
            @Override
            protected int sizeOf(String key, Bitmap b) {
                return Math.max(1, b.getByteCount() / 1024);
            }
        };
    }

    void close() {
        pool.shutdownNow();
        big.shutdownNow();
        cache.evictAll();
    }

    /** The grid's square thumbnail of {@code item}, {@code px} on a side, into {@code v} (if it still shows it then). */
    void thumb(ImageView v, GalleryList.Item item, int px) {
        String key = item.uri + "@" + px;
        v.setTag(key);
        Bitmap hit = cache.get(key);
        v.setImageBitmap(hit);
        if (hit != null) return;
        pool.execute(() -> {
            if (!key.equals(v.getTag())) return;   // scrolled away
            Bitmap b = thumbnail(context, item, px);
            if (b == null) return;
            cache.put(key, b);
            main.post(() -> {
                if (key.equals(v.getTag())) v.setImageBitmap(b);
            });
        });
    }

    /** The pager's picture of {@code item}: the grid's thumbnail at once, then one fitted to {@code w}×{@code h}. */
    void full(ImageView v, GalleryList.Item item, int w, int h, int thumbPx) {
        String key = item.uri + "#" + w + "x" + h;
        v.setTag(key);
        Bitmap hit = cache.get(key);
        if (hit == null) hit = cache.get(item.uri + "@" + thumbPx);
        v.setImageBitmap(hit);
        if (hit != null && cache.get(key) != null) return;
        big.execute(() -> {
            if (!key.equals(v.getTag())) return;
            Bitmap b = item.video ? thumbnail(context, item, Math.max(w, h)) : fitted(context, item, w, h);
            if (b == null) return;
            cache.put(key, b);
            main.post(() -> {
                if (key.equals(v.getTag())) v.setImageBitmap(b);
            });
        });
    }

    // ---- the decoding, on the pool's threads ----

    /** The system's thumbnail of a photo or a video, about {@code px} on its longer side; null when there is none. */
    @SuppressWarnings("deprecation")   // MediaStore's Thumbnails: what there is before Android 10
    static Bitmap thumbnail(Context c, GalleryList.Item item, int px) {
        ContentResolver cr = c.getContentResolver();
        Uri u = Uri.parse(item.uri);
        if (Build.VERSION.SDK_INT >= 29 && ContentResolver.SCHEME_CONTENT.equals(u.getScheme())) {
            try {
                return cr.loadThumbnail(u, new android.util.Size(px, px), null);
            } catch (Exception | OutOfMemoryError e) {
                // a provider with no thumbnails: decoded here then
            }
        }
        try {
            if (Build.VERSION.SDK_INT < 29 && item.id >= 0) {
                Bitmap b = item.video
                        ? MediaStore.Video.Thumbnails.getThumbnail(cr, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null)
                        : MediaStore.Images.Thumbnails.getThumbnail(cr, item.id, MediaStore.Images.Thumbnails.MINI_KIND, null);
                if (b != null) return item.video ? b : turned(b, item.orientation);
            }
            if (DocumentsContract.isDocumentUri(c, u)) {
                Bitmap b = DocumentsContract.getDocumentThumbnail(cr, u, new Point(px, px), null);
                if (b != null) return b;
            }
            return item.video ? frame(c, u, px) : fitted(c, item, px, px);
        } catch (Exception | OutOfMemoryError e) {
            return null;   // a file gone, or one Android cannot draw: an empty cell
        }
    }

    /** A video's frame from a second in, scaled to {@code px}. */
    private static Bitmap frame(Context c, Uri u, int px) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(c, u);
            Bitmap b = r.getFrameAtTime(1_000_000);
            return b == null ? null : scaled(b, px, px);
        } catch (RuntimeException e) {
            return null;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
                // released
            }
        }
    }

    /** A photo no bigger than {@code w}×{@code h} needs, turned as its EXIF says. */
    static Bitmap fitted(Context c, GalleryList.Item item, int w, int h) {
        ContentResolver cr = c.getContentResolver();
        Uri u = Uri.parse(item.uri);
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                // ImageDecoder turns the picture itself and decodes HEIF too
                return android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(cr, u),
                        (decoder, info, src) -> {
                            android.util.Size s = info.getSize();
                            int sample = sample(s.getWidth(), s.getHeight(), w, h);
                            decoder.setTargetSampleSize(sample);
                            decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
                        });
            }
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = cr.openInputStream(u)) {
                BitmapFactory.decodeStream(in, null, o);
            }
            if (o.outWidth <= 0) return null;
            int turn = item.orientation != 0 ? item.orientation : exif(cr, u);
            boolean side = turn == 90 || turn == 270;
            o.inSampleSize = sample(side ? o.outHeight : o.outWidth, side ? o.outWidth : o.outHeight, w, h);
            o.inJustDecodeBounds = false;
            Bitmap b;
            try (InputStream in = cr.openInputStream(u)) {
                b = BitmapFactory.decodeStream(in, null, o);
            }
            return b == null ? null : turned(b, turn);
        } catch (Exception | OutOfMemoryError e) {
            return null;
        }
    }

    /**
     * The largest power of two to divide a {@code width}×{@code height} picture by that still leaves it as sharp as
     * it is drawn fitted into {@code w}×{@code h}.
     */
    static int sample(int width, int height, int w, int h) {
        if (width <= 0 || height <= 0) return 1;
        double k = Math.min((double) w / width, (double) h / height);
        int s = 1;
        while (s * 2 * k <= 1) s *= 2;
        return s;
    }

    /** EXIF's orientation in degrees, read from the stream (Android 7+); 0 before it, or when it says nothing. */
    private static int exif(ContentResolver cr, Uri u) {
        if (Build.VERSION.SDK_INT < 24) return 0;
        try (InputStream in = cr.openInputStream(u)) {
            if (in == null) return 0;
            int o = new android.media.ExifInterface(in).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,
                    android.media.ExifInterface.ORIENTATION_NORMAL);
            return o == android.media.ExifInterface.ORIENTATION_ROTATE_90 ? 90
                    : o == android.media.ExifInterface.ORIENTATION_ROTATE_180 ? 180
                    : o == android.media.ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private static Bitmap turned(Bitmap b, int degrees) {
        if (degrees % 360 == 0) return b;
        Matrix m = new Matrix();
        m.postRotate(degrees);
        Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
        if (r != b) b.recycle();
        return r;
    }

    private static Bitmap scaled(Bitmap b, int w, int h) {
        float k = Math.min(1f, Math.max((float) w / b.getWidth(), (float) h / b.getHeight()));
        if (k >= 1f) return b;
        Bitmap s = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)),
                Math.max(1, Math.round(b.getHeight() * k)), true);
        if (s != b) b.recycle();
        return s;
    }
}
