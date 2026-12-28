// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The gallery's show as the phone runs it (CastService, ShareServer, Link) against this device's own receiver over
 * loopback, paired both ways beforehand: the tapped photo up first among its neighbours, turns from the phone and from
 * the TV's remote, a video on the same connection (its play, pause and seek), photos again, and Stop. Five test
 * pictures and the media test clip, no one's real photos.
 */
@RunWith(AndroidJUnit4.class)
public class GalleryCastTest {
    private Instrumentation instrumentation;
    private Context context;
    private final List<Uri> photos = new ArrayList<>();
    private final List<SharePlan.Shared> photoTypes = new ArrayList<>();
    private Uri clip;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        shell("input keyevent KEYCODE_WAKEUP");
        LuchService.start(context);
        long until = SystemClock.uptimeMillis() + 10_000;
        while (ControlServer.tlsPort <= 0 && SystemClock.uptimeMillis() < until) SystemClock.sleep(50);
        assertTrue("the receiver's TLS port", ControlServer.tlsPort > 0);
        // this phone as a sender, paired with itself as a TV: the TV knows its key, it pins the TV's certificate
        Identity me = Identity.load(context, Link.ALIAS);
        ControlServer.gate(context).pair(Pairing.hex(me.fingerprint), Luch.id(context), Luch.name(context));
        Identity tv = Identity.load(context, Identity.ALIAS);
        Link.pins(context).put(Luch.id(context), Pairing.hex(tv.fingerprint));
        File dir = new File(context.getCacheDir(), "gallery-test");
        dir.mkdirs();
        int[] colours = {Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.MAGENTA};
        for (int i = 0; i < colours.length; i++) {
            File f = new File(dir, "IMG_" + i + ".jpg");
            Bitmap b = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888);
            new Canvas(b).drawColor(colours[i]);
            try (OutputStream out = new FileOutputStream(f)) {
                b.compress(Bitmap.CompressFormat.JPEG, 85, out);
            }
            photos.add(Uri.fromFile(f));
            photoTypes.add(new SharePlan.Shared("image/jpeg", f.getName()));
        }
        File video = new File(dir, "clip.mp4");
        try (InputStream in = instrumentation.getContext().getAssets().open("media/clip.mp4");
             OutputStream out = new FileOutputStream(video)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        clip = Uri.fromFile(video);
    }

    @After
    public void tearDown() throws Exception {
        CastService.cancel();
        long until = SystemClock.uptimeMillis() + 5_000;
        while ((CastService.now() != null || PhotoSession.current != null || MediaCast.current != null)
                && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(100);
        }
        shell("input keyevent KEYCODE_HOME");
    }

    private Luch.Receiver me() {
        return new Luch.Receiver(Luch.id(context), "Living room TV", "", "127.0.0.1",
                LuchService.listening > 0 ? LuchService.listening : Luch.PORT, "", ControlServer.tlsPort);
    }

    interface Cond {
        boolean ok();
    }

    private static void waitFor(String what, long ms, Cond c) {
        long until = SystemClock.uptimeMillis() + ms;
        while (!c.ok()) {
            if (SystemClock.uptimeMillis() > until) throw new AssertionError("timed out waiting for " + what);
            SystemClock.sleep(50);
        }
    }

    @Test
    public void theGallerysShowGoesOnOneConnection() throws Exception {
        // a tap on the third photo: all five go, the third is up
        Intent share = CastService.share(context, photos, photoTypes, 2, false);
        CastService.start(context, me(), photos, null, share);
        waitFor("the photos on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        PhotoSession shown = PhotoSession.current;
        assertEquals(5, shown.items.size());
        waitFor("the third photo up", 5_000, () -> PhotoSession.current.index == 2);
        assertEquals(photos.get(2), CastService.now().up);

        // a swipe on the phone
        CastService.turn(3);
        waitFor("the TV turned to the fourth", 5_000, () -> PhotoSession.current.index == 3);
        waitFor("the phone knows", 5_000, () -> photos.get(3).equals(CastService.now().up));
        SystemClock.sleep(500);
        assertTrue("the TV's echo of the phone's turn is not taken for its own", !CastService.now().turnedOnTv);

        // the TV's remote turns back: the phone hears it from the TV
        // the photo screen up to take the key: Android 7 and older hold a start from the background for up to 5 s after
        // Home, which the test before this one pressed
        long until = SystemClock.uptimeMillis() + 10_000;
        while (!shellOut("dumpsys activity activities").matches("(?s).*mResumedActivity[^\\n]*PhotoActivity.*")
                && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
        int tvTurns = CastService.now().tvTurns;
        shell("input keyevent KEYCODE_DPAD_LEFT");
        waitFor("the TV's own turn", 5_000, () -> CastService.now() != null && CastService.now().turnedOnTv
                && photos.get(2).equals(CastService.now().up));
        // counted, for the gallery's full screen view to follow (GalleryFollow)
        assertEquals(tvTurns + 1, CastService.now().tvTurns);

        // a video paged onto: the same connection, the photos end, the show goes on
        List<SharePlan.Shared> videoType = new ArrayList<>();
        videoType.add(new SharePlan.Shared("video/mp4", "clip.mp4"));
        List<Uri> one = new ArrayList<>();
        one.add(clip);
        assertTrue(CastService.replace(one, videoType, 0, false));
        waitFor("the video on the TV", 30_000, () -> MediaCast.current != null && PhotoSession.current == null
                && CastService.now() != null && CastService.now().kind == SharePlan.Kind.MEDIA && !CastService.now().loading);
        assertEquals(clip, CastService.now().up);
        waitFor("it plays", 20_000, () -> CastService.now() != null && CastService.now().playing);
        // the file itself plays, at its own size: no copy made smaller on the way
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        mmr.setDataSource(context, clip);
        int w = Integer.parseInt(mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
        int h = Integer.parseInt(mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        mmr.release();
        waitFor("the size said back", 10_000, () -> CastService.now() != null && CastService.now().tracks.w > 0);
        assertEquals(w + "x" + h, CastService.now().tracks.w + "x" + CastService.now().tracks.h);
        CastService.media("pause", 0);
        waitFor("paused on the TV", 10_000, () -> CastService.now() != null && CastService.now().paused
                && !CastService.now().playing);
        CastService.media("seek", 6);
        waitFor("the seek said back", 10_000, () -> CastService.now() != null && Math.abs(CastService.now().pos - 6) < 1.5);
        CastService.media("toggle", 0);
        waitFor("playing again", 10_000, () -> CastService.now() != null && CastService.now().playing);

        // and photos again, the last one up
        assertTrue(CastService.replace(photos, photoTypes, 4, false));
        waitFor("photos again", 20_000, () -> PhotoSession.current != null && MediaCast.current == null
                && CastService.now() != null && CastService.now().kind == SharePlan.Kind.PHOTOS && !CastService.now().loading);
        waitFor("the fifth up", 5_000, () -> PhotoSession.current.index == 4);
        assertNotNull("the show is still on", CastService.now());

        // Stop on the phone ends it on the TV
        CastService.cancel();
        waitFor("stopped", 10_000, () -> CastService.now() == null && PhotoSession.current == null);
        assertNull(MediaCast.current);
    }

    /** A video of the gallery's plays to its end: the show stays connected and the next photo goes over it. */
    @Test
    public void theShowGoesOnAfterAVideoHasEnded() throws Exception {
        List<Uri> one = new ArrayList<>();
        one.add(clip);
        List<SharePlan.Shared> type = new ArrayList<>();
        type.add(new SharePlan.Shared("video/mp4", "clip.mp4"));
        CastService.start(context, me(), one, null, CastService.share(context, one, type, 0, false));
        waitFor("the video plays", 30_000, () -> CastService.now() != null && CastService.now().playing);
        assertEquals(clip, CastService.now().up);
        CastService.media("seek", 11);
        waitFor("the video has ended", 20_000, () -> MediaCast.current == null);
        waitFor("nothing up on the TV", 5_000, () -> CastService.now() == null || CastService.now().up == null);
        SystemClock.sleep(2_000);
        assertNotNull("still connected", CastService.now());
        assertTrue(CastService.now().showing);

        assertTrue(CastService.replace(photos, photoTypes, 1, false));
        waitFor("the photos on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && photos.get(1).equals(CastService.now().up));
    }

    /**
     * A big photo reaches the TV as the file on the phone, byte for byte (the TV keeps what it downloads in its cache),
     * and the TV decodes it from its full size: the phone sends no copy made smaller.
     */
    @Test
    public void aPhotoReachesTheTvAsTheOriginal() throws Exception {
        File big = new File(context.getCacheDir(), "gallery-test/BIG_4000x3000.jpg");
        Bitmap b = Bitmap.createBitmap(4000, 3000, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(b);
        c.drawColor(Color.DKGRAY);
        android.graphics.Paint p = new android.graphics.Paint();
        for (int i = 0; i < 40; i++) {   // detail, for a file of some size
            p.setColor(Color.HSVToColor(new float[]{i * 9, 0.8f, 0.9f}));
            c.drawCircle(100 * i, 75 * i, 60 + i * 5, p);
        }
        try (OutputStream out = new FileOutputStream(big)) {
            b.compress(Bitmap.CompressFormat.JPEG, 95, out);
        }
        b.recycle();
        List<Uri> one = new ArrayList<>();
        one.add(Uri.fromFile(big));
        List<SharePlan.Shared> type = new ArrayList<>();
        type.add(new SharePlan.Shared("image/jpeg", big.getName()));
        CastService.start(context, me(), one, null, CastService.share(context, one, type, 0, false));
        waitFor("the photo on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        String url = PhotoSession.current.items.get(0).url;
        assertTrue("from the phone's share server, not a copy: " + url, url.startsWith("http"));
        File got = new File(context.getCacheDir(), "photos/" + Integer.toHexString(url.hashCode()) + ".img");
        waitFor("the TV's download", 20_000, () -> got.length() == big.length());
        assertEquals(sha(big), sha(got));
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeFile(got.getPath(), o);
        assertEquals("4000x3000", o.outWidth + "x" + o.outHeight);
    }

    /**
     * A 50 MP photo zoomed into from the remote and from the phone: OK on the remote zooms in and the phone hears it,
     * an arrow looks right, the phone's view is taken on the TV, and the part seen is decoded sharp from the original
     * (no finer than the screen, no whole 50 MP picture: this would run out of memory).
     */
    @Test
    public void aBigPhotoZoomsFromTheRemoteAndFromThePhone() throws Exception {
        File big = new File(context.getCacheDir(), "gallery-test/IMG_50MP.jpg");
        try (InputStream in = instrumentation.getContext().getAssets().open("media/photo50.jpg");
             OutputStream out = new FileOutputStream(big)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        List<Uri> two = new ArrayList<>();
        two.add(Uri.fromFile(big));
        two.add(photos.get(0));
        List<SharePlan.Shared> types = new ArrayList<>();
        types.add(new SharePlan.Shared("image/jpeg", big.getName()));
        types.add(photoTypes.get(0));
        CastService.start(context, me(), two, null, CastService.share(context, two, types, 0, false));
        waitFor("the photo on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        long until = SystemClock.uptimeMillis() + 10_000;
        while (!shellOut("dumpsys activity activities").matches("(?s).*mResumedActivity[^\\n]*PhotoActivity.*")
                && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(200);
        }
        waitFor("the photo drawn", 20_000, () -> PhotoActivity.zoomShown() != null && PhotoActivity.zoomShown().size()[0] > 0);

        int views = CastService.now().tvViews;
        shell("input keyevent KEYCODE_DPAD_CENTER");
        waitFor("zoomed on the TV, the phone told", 5_000, () -> CastService.now().tvViews > views
                && Math.abs(CastService.now().view.zoom - 2) < 1e-3);
        shell("input keyevent KEYCODE_DPAD_RIGHT");
        waitFor("looked right", 5_000, () -> CastService.now().view.cx > 0.5);
        assertEquals("an arrow while zoomed is no turn", 0, PhotoSession.current.index);

        CastService.view(new PhotoView(8, 0.3, 0.4));
        waitFor("the phone's view on the TV", 5_000, () -> PhotoActivity.zoomShown().view().same(new PhotoView(8, 0.3, 0.4)));
        waitFor("the part seen decoded sharp", 10_000, () -> PhotoActivity.zoomShown().sharpPart() != null);
        Bitmap part = PhotoActivity.zoomShown().sharpPart();
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int screen = Math.max(dm.widthPixels, dm.heightPixels);
        assertTrue("the part, not the whole: " + part.getWidth() + "x" + part.getHeight(),
                part.getWidth() <= 2 * screen && part.getHeight() <= 2 * screen);
        // 8x into 8160 px fitted on this screen: each of its pixels drawn at least as big as one of the screen's
        double drawn = PhotoView.scale(new PhotoView(8, .5, .5), 8160, 6120, dm.widthPixels, dm.heightPixels);
        assertTrue("sharp: " + drawn, drawn >= 1 || part.getWidth() >= dm.widthPixels / 2);

        CastService.turn(1);
        waitFor("the next photo whole", 5_000, () -> PhotoSession.current.index == 1
                && PhotoActivity.zoomShown().view().fitted() && CastService.now().view.fitted());
    }

    /**
     * A HEIC photo: this receiver says HEIF among its image_types once its decoder read the sample, and then gets the
     * file itself; for a receiver without HEIF the phone makes a JPEG of it, upright and at its size.
     */
    @Test
    public void aHeicGoesAsItIsWhereTheTvReadsItAndAsAJpegWhereNot() throws Exception {
        org.junit.Assume.assumeTrue("HEIF from Android 9", android.os.Build.VERSION.SDK_INT >= 28);
        assertTrue("this decoder reads HEIF: " + ImageProbe.types(context), ImageProbe.types(context).contains("image/heif"));
        File heic = new File(context.getCacheDir(), "gallery-test/IMG_HEIC.heic");
        try (InputStream in = instrumentation.getContext().getAssets().open("media/photo.heic");
             OutputStream out = new FileOutputStream(heic)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        List<Uri> one = new ArrayList<>();
        one.add(Uri.fromFile(heic));
        List<SharePlan.Shared> type = new ArrayList<>();
        type.add(new SharePlan.Shared("image/heic", heic.getName()));
        CastService.start(context, me(), one, null, CastService.share(context, one, type, 0, false));
        waitFor("the photo on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        PhotoSession.Item item = PhotoSession.current.items.get(0);
        assertEquals("image/heic", item.mime);
        File got = new File(context.getCacheDir(), "photos/" + Integer.toHexString(item.url.hashCode()) + ".img");
        waitFor("the TV's download", 20_000, () -> got.length() == heic.length());
        assertEquals(sha(heic), sha(got));

        // for a TV that does not read it: a JPEG of the same picture
        java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
        try (InputStream in = CastService.jpeg(context, Uri.fromFile(heic), false).open(0)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) jpeg.write(buf, 0, n);
        }
        byte[] j = jpeg.toByteArray();
        assertTrue("a JPEG", j.length > 3 && (j[0] & 0xff) == 0xFF && (j[1] & 0xff) == 0xD8);
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(j, 0, j.length, o);
        assertEquals("1600x1200", o.outWidth + "x" + o.outHeight);
    }

    private static String sha(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[64 * 1024];
            for (int n; (n = in.read(buf)) > 0; ) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** A swipe while the TV is still being reached: the TV turns there once it shows the list, not stays on the first. */
    @Test
    public void aTurnBeforeTheShowIsUpIsMadeOnceItIs() throws Exception {
        CastService.start(context, me(), photos, null, CastService.share(context, photos, photoTypes, 0, false));
        long until = SystemClock.uptimeMillis() + 5_000;
        while (CastService.now() == null && SystemClock.uptimeMillis() < until) Thread.yield();   // at once: the TLS
        assertNotNull(CastService.now());                                                          // handshake is short
        org.junit.Assume.assumeTrue("the show came up before the swipe: nothing to queue", !CastService.now().showing);
        CastService.turn(3);
        waitFor("the photos on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        waitFor("the TV turned to the fourth", 10_000, () -> PhotoSession.current != null && PhotoSession.current.index == 3);
        assertEquals(photos.get(3), CastService.now().up);
    }

    /**
     * The phone's show has a media session whose volume is the TV's (CastService's VolumeProvider): the system's
     * volume bar sets the receiver's music volume, here this device's own, and the session follows what the TV says.
     * Its buttons turn the photos, and "Stop sending" is its custom action (Android 13+ draws only the session's).
     */
    @Test
    public void thePhonesMediaSessionTurnsPhotosAndSetsTheTvsVolume() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 29) return;   // the shell's permission to list sessions is adopted from 10
        android.media.AudioManager am = (android.media.AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        int before = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
        int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
        CastService.start(context, me(), photos, null, CastService.share(context, photos, photoTypes, 0, false));
        waitFor("the photos on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        instrumentation.getUiAutomation().adoptShellPermissionIdentity("android.permission.MEDIA_CONTENT_CONTROL");
        try {
            android.media.session.MediaSessionManager msm = (android.media.session.MediaSessionManager)
                    context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            android.media.session.MediaController[] cast = new android.media.session.MediaController[1];
            waitFor("the phone's session with the TV's volume", 10_000, () -> {
                for (android.media.session.MediaController c : msm.getActiveSessions(null)) {
                    if ("Luch cast".equals(c.getTag()) && c.getPlaybackInfo() != null
                            && c.getPlaybackInfo().getPlaybackType()
                            == android.media.session.MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
                        cast[0] = c;
                        return true;
                    }
                }
                return false;
            });
            android.media.session.MediaController c = cast[0];
            assertEquals(100, c.getPlaybackInfo().getMaxVolume());
            boolean hasStop = false;
            for (android.media.session.PlaybackState.CustomAction a : c.getPlaybackState().getCustomActions()) {
                hasStop |= "stop".equals(a.getAction());
            }
            assertTrue("Stop sending is a custom action", hasStop);
            c.getTransportControls().skipToNext();
            waitFor("the TV turned to photo 2", 5_000, () -> PhotoSession.current != null && PhotoSession.current.index == 1);
            int want = before > 0 ? 0 : 4;   // quiet levels only (a test never turns a speaker up past 5%)
            c.setVolumeTo(want, 0);
            waitFor("the TV's volume set", 5_000,
                    () -> Math.abs(am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) * 100 / max - want) <= 100 / max + 1);
            waitFor("the session follows the TV", 5_000,
                    () -> Math.abs(c.getPlaybackInfo().getCurrentVolume() - want) <= 100 / max + 1);
            c.getTransportControls().sendCustomAction("stop", null);
            waitFor("the show over", 10_000, () -> CastService.now() == null);
        } finally {
            instrumentation.getUiAutomation().dropShellPermissionIdentity();
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, before, 0);
        }
    }

    /**
     * The next thing fails on the TV after the TV has ended what was there to make room for it (photos, then a video
     * it cannot play): the show ends, on the TV and on the phone, rather than staying on with nothing shown.
     */
    @Test
    public void aNextThingTheTvCannotShowEndsTheShow() throws Exception {
        Intent share = CastService.share(context, photos, photoTypes, 0, false);
        CastService.start(context, me(), photos, null, share);
        waitFor("the photos on the TV", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        List<SharePlan.Shared> odd = new ArrayList<>();
        odd.add(new SharePlan.Shared("video/x-luch-unplayable", "clip.xyz"));
        // no video inside either: a real one under an odd type is converted by the phone, and plays
        File junk = new File(context.getCacheDir(), "gallery-test/clip.xyz");
        try (OutputStream out = new FileOutputStream(junk)) {
            byte[] b = new byte[64 * 1024];
            new java.util.Random(1).nextBytes(b);
            out.write(b);
        }
        List<Uri> one = new ArrayList<>();
        one.add(Uri.fromFile(junk));
        assertTrue(CastService.replace(one, odd, 0, false));
        waitFor("the show over on the phone", 15_000, () -> CastService.now() == null);
        waitFor("and nothing left on the TV", 5_000, () -> PhotoSession.current == null && MediaCast.current == null);
        // a new show starts as from scratch
        CastService.start(context, me(), photos, null, CastService.share(context, photos, photoTypes, 1, false));
        waitFor("photos again", 20_000, () -> PhotoSession.current != null && CastService.now() != null
                && CastService.now().showing);
        assertEquals(photos.get(1), CastService.now().up);
    }

    private String shellOut(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        pfd.close();
        return out.toString("UTF-8");
    }

    private void shell(String cmd) throws Exception {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] buf = new byte[4096];
            while (in.read(buf) > 0) {
                // wait for the command to finish
            }
        }
        pfd.close();
    }
}
