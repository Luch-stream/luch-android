// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.provider.MediaStore;
import android.provider.OpenableColumns;

import java.util.ArrayList;
import java.util.List;

/**
 * Where the gallery's photos and videos come from. The github and fdroid builds read this phone's library through
 * MediaStore, with the permission Android asks for (photos and videos on 13+, the person's own choice of them on 14+,
 * storage before 13). The play build never asks for it, as Google Play wants of an app whose main job is not a
 * gallery: the system's photo picker hands it what the person picks, and so does it in the other builds for a person
 * who would rather not give the permission. Picked files are remembered while Android lets the app keep them.
 */
final class GalleryStore {
    private static final String PICKED = "gallery_picked";
    /** The picker's limit where it has none of its own; Android keeps at most 128 to 512 grants an app took. */
    static final int PICK_MAX = 100;

    private GalleryStore() {
    }

    /** Whether this build reads the library itself; Play's only takes what the picker gives it. */
    static boolean library() {
        return BuildConfig.GALLERY_LIBRARY;
    }

    enum Access { ALL, SELECTED, NONE }

    /** What Android asks for to read photos and videos here. */
    static String[] permissions() {
        if (Build.VERSION.SDK_INT >= 34) {
            return new String[]{"android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO",
                    "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"};
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return new String[]{"android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO"};
        }
        return new String[]{"android.permission.READ_EXTERNAL_STORAGE"};
    }

    /** What may be read: everything, only some (Android 14's "Select photos", or one of photos and videos), or nothing. */
    static Access access(Context c) {
        if (!library()) return Access.NONE;
        return accessOf(Build.VERSION.SDK_INT, granted(c, "android.permission.READ_MEDIA_IMAGES"),
                granted(c, "android.permission.READ_MEDIA_VIDEO"),
                Build.VERSION.SDK_INT >= 34 && granted(c, "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"),
                Build.VERSION.SDK_INT < 33 && granted(c, "android.permission.READ_EXTERNAL_STORAGE"));
    }

    /**
     * The access the grants give on Android {@code sdk}: from 13 photos and videos are two permissions, and with only
     * one of them the other kind is missing, so that is "some" too (the banner's Change asks for both again).
     */
    static Access accessOf(int sdk, boolean images, boolean video, boolean selected, boolean storage) {
        if (sdk < 33) return storage ? Access.ALL : Access.NONE;
        if (images && video) return Access.ALL;
        return images || video || selected ? Access.SELECTED : Access.NONE;
    }

    /** Context.checkSelfPermission is Android 6; before it the install granted them, which this also says. */
    private static boolean granted(Context c, String p) {
        return c.checkPermission(p, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
    }

    // ---- the library ----

    /** Every photo and video MediaStore lists that this app may read, newest first. Slow: not on the main thread. */
    static List<GalleryList.Item> library(Context c) {
        List<GalleryList.Item> out = new ArrayList<>();
        query(c, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, out);
        query(c, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, out);
        return GalleryList.newestFirst(GalleryList.withoutRawTwins(out));
    }

    private static void query(Context c, Uri base, boolean video, List<GalleryList.Item> out) {
        // The column names of Images/VideoColumns, there since Android 1 (MediaColumns has them only from 10).
        String[] cols = {MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DISPLAY_NAME,
                "datetaken", MediaStore.MediaColumns.DATE_ADDED, "bucket_id", "bucket_display_name",
                video ? "duration" : "orientation"};
        try (Cursor q = c.getContentResolver().query(base, cols, null, null, null)) {
            if (q == null) return;
            while (q.moveToNext()) {
                long id = q.getLong(0);
                long taken = q.isNull(3) ? 0 : q.getLong(3);
                if (taken <= 0 && !q.isNull(4)) taken = q.getLong(4) * 1000;
                String mime = q.getString(1);
                if (mime == null || mime.isEmpty()) mime = ShareServer.mimeOf(q.getString(2));
                if (mime.isEmpty()) mime = video ? "video/mp4" : "image/jpeg";
                out.add(new GalleryList.Item(ContentUris.withAppendedId(base, id).toString(), id, mime, q.getString(2),
                        taken, q.getString(5), q.getString(6), video && !q.isNull(7) ? q.getLong(7) : 0,
                        !video && !q.isNull(7) ? q.getInt(7) : 0));
            }
        } catch (RuntimeException e) {
            // a storage that went away, or a provider that refuses: what was read so far
            Log.w(LuchService.TAG, "gallery: " + e);
        }
    }

    // ---- the picker ----

    /**
     * The system's photo picker for several photos and videos (Android 13+, or 11+ with its update), else Google Play
     * services' (what AndroidX's PickVisualMedia falls back to), else the document picker.
     */
    static Intent picker(Context c) {
        if (pickerAvailable()) {
            Intent i = new Intent("android.provider.action.PICK_IMAGES");   // no type: photos and videos
            // the picker's own limit (Android 13's call; its update on 11 and 12 allows 100 as well)
            int max = Build.VERSION.SDK_INT >= 33 ? Math.min(PICK_MAX, MediaStore.getPickImagesMaxLimit()) : PICK_MAX;
            return i.putExtra("android.provider.extra.PICK_IMAGES_MAX", max);
        }
        for (String[] gms : new String[][]{
                {"androidx.activity.result.contract.action.PICK_IMAGES", "androidx.activity.result.contract.extra.PICK_IMAGES_MAX"},
                {"com.google.android.gms.provider.action.PICK_IMAGES", "com.google.android.gms.provider.extra.PICK_IMAGES_MAX"}}) {
            String pkg = systemApp(c, new Intent(gms[0]));
            if (pkg != null) return new Intent(gms[0]).setPackage(pkg).putExtra(gms[1], PICK_MAX);
        }
        return new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "video/*"})
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
    }

    private static boolean pickerAvailable() {
        if (Build.VERSION.SDK_INT >= 33) return true;
        return Build.VERSION.SDK_INT >= 30 && android.os.ext.SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2;
    }

    /** The package of a system app that answers {@code i}, null when none does. */
    private static String systemApp(Context c, Intent i) {
        try {
            for (ResolveInfo r : c.getPackageManager().queryIntentActivities(i, PackageManager.MATCH_DEFAULT_ONLY)) {
                ApplicationInfo a = r.activityInfo == null ? null : r.activityInfo.applicationInfo;
                if (a != null && (a.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return r.activityInfo.packageName;
            }
        } catch (RuntimeException ignored) {
            // no such app
        }
        return null;
    }

    /** What the picker returned, its grants kept where Android lets them be, remembered with what was picked before. */
    static void picked(Context c, Intent result) {
        List<Uri> got = new ArrayList<>();
        ClipData clip = result == null ? null : result.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
            if (clip.getItemAt(i).getUri() != null) got.add(clip.getItemAt(i).getUri());
        }
        if (got.isEmpty() && result != null && result.getData() != null) got.add(result.getData());
        if (got.isEmpty()) return;
        ContentResolver cr = c.getContentResolver();
        List<String> keep = new ArrayList<>();
        for (Uri u : got) {
            try {
                cr.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException | IllegalArgumentException e) {
                // a grant only for now: shown until Luch is closed
            }
            keep.add(u.toString());
        }
        // the newest pick replaces the last one, as the person chose these to show now; the grants of the files
        // picked before and not now are given back: Android keeps only so many per app
        String before = prefs(c).getString(PICKED, "");
        for (String u : GalleryList.dropped(java.util.Arrays.asList(before.split("\n")), keep)) {
            try {
                cr.releasePersistableUriPermission(Uri.parse(u), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException | IllegalArgumentException e) {
                // a grant for that time only, nothing kept
            }
        }
        prefs(c).edit().putString(PICKED, android.text.TextUtils.join("\n", keep)).apply();
    }

    /** What was picked and can still be read, newest first. Slow: not on the main thread. */
    static List<GalleryList.Item> pickedItems(Context c) {
        String s = prefs(c).getString(PICKED, "");
        List<GalleryList.Item> out = new ArrayList<>();
        if (s.isEmpty()) return out;
        for (String u : s.split("\n")) {
            GalleryList.Item it = describe(c, Uri.parse(u));
            if (it != null) out.add(it);
        }
        return GalleryList.newestFirst(out);
    }

    static boolean anyPicked(Context c) {
        return !prefs(c).getString(PICKED, "").isEmpty();
    }

    /** A picked file as the gallery lists it; null when it can no longer be read. */
    private static GalleryList.Item describe(Context c, Uri u) {
        ContentResolver cr = c.getContentResolver();
        String name = "", mime;
        long taken = 0, duration = 0;
        try {
            mime = cr.getType(u);
        } catch (RuntimeException e) {
            return null;
        }
        try (Cursor q = cr.query(u, null, null, null, null)) {
            if (q == null || !q.moveToFirst()) return null;
            int n = q.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            if (n >= 0 && !q.isNull(n)) name = q.getString(n);
            // the photo picker's and MediaStore's own columns; a document provider has the last change
            int t = q.getColumnIndex("datetaken");
            if (t < 0) t = q.getColumnIndex("last_modified");
            if (t >= 0 && !q.isNull(t)) taken = q.getLong(t);
            int d = q.getColumnIndex("duration");
            if (d < 0) d = q.getColumnIndex("duration_millis");
            if (d >= 0 && !q.isNull(d)) duration = q.getLong(d);
            if (mime == null) {
                int m = q.getColumnIndex("mime_type");
                if (m >= 0) mime = q.getString(m);
            }
        } catch (RuntimeException e) {
            return null;   // the grant is gone
        }
        String type = SharePlan.mimeOf(mime, name);
        if (!type.startsWith("image/") && !type.startsWith("video/")) return null;
        return new GalleryList.Item(u.toString(), -1, type, name, taken, "", "", duration);
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("luch", Context.MODE_PRIVATE);
    }
}
