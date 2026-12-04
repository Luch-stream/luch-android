// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The gallery's reading of this device: MediaStore's list (Android 10+, where an app sees the files it added itself
 * without a permission), the system's thumbnails, and a photo decoded no bigger than the screen needs.
 */
@RunWith(AndroidJUnit4.class)
public class GalleryStoreTest {
    private final Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
    private final List<Uri> added = new ArrayList<>();

    @After
    public void tearDown() {
        for (Uri u : added) {
            try {
                context.getContentResolver().delete(u, null, null);
            } catch (RuntimeException ignored) {
                // gone already
            }
        }
    }

    private static Bitmap picture(int w, int h, int colour) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        new Canvas(b).drawColor(colour);
        return b;
    }

    @Test
    public void theLibraryListsAPhotoWithItsAlbumAndThumbnail() throws Exception {
        assumeTrue("an app sees its own files without a permission from Android 10", Build.VERSION.SDK_INT >= 29);
        ContentResolver cr = context.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, "LuchGalleryTest.jpg");
        v.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/LuchGalleryTest");
        Uri u = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
        assertNotNull(u);
        added.add(u);
        try (OutputStream out = cr.openOutputStream(u)) {
            picture(1600, 1200, Color.BLUE).compress(Bitmap.CompressFormat.JPEG, 85, out);
        }
        List<GalleryList.Item> all = GalleryStore.library(context);
        int at = GalleryList.find(all, u.toString());
        assertTrue("the photo is listed: " + all.size() + " items", at >= 0);
        GalleryList.Item it = all.get(at);
        assertEquals("image/jpeg", it.mime);
        assertEquals("LuchGalleryTest.jpg", it.name);
        assertEquals("LuchGalleryTest", it.albumName);
        boolean inAlbum = false;
        for (GalleryList.Album a : GalleryList.albums(all)) inAlbum |= a.name.equals("LuchGalleryTest") && a.count == 1;
        assertTrue(inAlbum);
        Bitmap t = Thumbs.thumbnail(context, it, 256);
        assertNotNull("a thumbnail", t);
        assertTrue("small: " + t.getWidth() + "x" + t.getHeight(), Math.max(t.getWidth(), t.getHeight()) <= 512);
    }

    @Test
    public void aPhotoIsDecodedForTheScreenNotWhole() throws Exception {
        File f = new File(context.getCacheDir(), "gallery-store-test.jpg");
        try (OutputStream out = new FileOutputStream(f)) {
            picture(2000, 1500, Color.GREEN).compress(Bitmap.CompressFormat.JPEG, 85, out);
        }
        GalleryList.Item it = new GalleryList.Item(Uri.fromFile(f).toString(), -1, "image/jpeg", f.getName(), 0, "", "", 0);
        Bitmap b = Thumbs.fitted(context, it, 480, 800);
        assertNotNull(b);
        // drawn 480 wide: a quarter of 2000 (500) is the smallest that keeps it sharp
        assertEquals(500, b.getWidth());
        assertEquals(375, b.getHeight());
        assertNotNull("no MediaStore id, no document: decoded small", Thumbs.thumbnail(context, it, 200));
        f.delete();
    }

    @Test
    public void thePlayBuildAsksForNothing() {
        if (!GalleryStore.library()) assertEquals(GalleryStore.Access.NONE, GalleryStore.access(context));
        assertTrue(GalleryStore.permissions().length > 0);
        assertNotNull(GalleryStore.picker(context));
    }
}
