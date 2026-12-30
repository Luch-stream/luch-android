// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Gainmap;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.util.function.BooleanSupplier;

/**
 * An HDR photo goes to the video layer once decoded, leaves it zoomed in and for a photo without HDR, and comes back
 * (PROTOCOL.md 4a), on a device that shows HDR10 and makes HDR stills: a phone's own screen will do. {@code -e hdrPhoto
 * <file>}: with that photo instead of a made one, looked at for 8 s.
 */
@RunWith(AndroidJUnit4.class)
public class HdrPhotoTest {
    private final Instrumentation in = InstrumentationRegistry.getInstrumentation();
    private final Context c = in.getTargetContext();

    @Test
    public void anHdrPhotoIsShownOnTheVideoLayer() throws Exception {
        JSONObject screen = Caps.collect(c).optJSONObject("display");
        String max = HdrLayer.says(screen == null ? null : screen.optJSONArray("hdr"));
        Assume.assumeTrue(Build.VERSION.SDK_INT >= 34 && max != null && HdrStill.encoder() != null);
        int[] m = HdrPixels.max(max);
        String given = InstrumentationRegistry.getArguments().getString("hdrPhoto");
        File wide = given != null ? new File(given) : photo("wide", 1600, 900, true), tall = photo("tall", 900, 1600, true),
                plain = photo("plain", 1600, 900, false);
        InetAddress me = InetAddress.getByName("127.0.0.1");
        LuchService.start(c);
        TestSender sender = TestSender.connect(10_000);
        try (ShareServer server = new ShareServer(me, me)) {
            assertEquals(max, sender.hello("photo").optString("photo_hdr"));
            JSONArray items = new JSONArray();
            for (File f : new File[]{wide, plain, tall}) {
                Uri u = Uri.fromFile(f);
                JSONObject i = new JSONObject().put("url", server.share(CastService.file(c, u), "image/jpeg", f.getName(), "127.0.0.1"))
                        .put("mime", "image/jpeg").put("name", f.getName());
                if (HdrStill.has(c, u)) {
                    i.put("hdr", new JSONObject().put("mime", "video/hevc")
                            .put("url", server.share(HdrStill.source(c, u, m[0], m[1]), "video/hevc", "hdr.h265", "127.0.0.1")));
                }
                items.put(i);
            }
            assertTrue(items.getJSONObject(0).has("hdr") && !items.getJSONObject(1).has("hdr"));
            sender.send(new JSONObject().put("t", "photo").put("index", 0).put("items", items));
            until("the first in HDR", PhotoActivity::inHdr);
            SystemClock.sleep(given != null ? 8000 : 1000);
            sender.send(new JSONObject().put("t", "photo_view").put("index", 0).put("zoom", 2).put("cx", .5).put("cy", .5));
            until("zoomed in: the original", () -> !PhotoActivity.inHdr());
            sender.send(new JSONObject().put("t", "photo_view").put("index", 0).put("zoom", 1).put("cx", .5).put("cy", .5));
            until("whole again: HDR", PhotoActivity::inHdr);
            sender.send(new JSONObject().put("t", "photo_index").put("index", 1));
            until("a photo without HDR", () -> !PhotoActivity.inHdr());
            SystemClock.sleep(1500);
            assertTrue("it stays so", !PhotoActivity.inHdr());
            sender.send(new JSONObject().put("t", "photo_index").put("index", 2));
            until("the third, another shape, in HDR", PhotoActivity::inHdr);
            SystemClock.sleep(1000);
            sender.send(new JSONObject().put("t", "stop"));
            until("gone", () -> PhotoSession.current == null);
        } finally {
            sender.close();
        }
    }

    private void until(String what, BooleanSupplier is) {
        long end = SystemClock.uptimeMillis() + 15_000;
        boolean[] now = new boolean[1];
        while (!now[0] && SystemClock.uptimeMillis() < end) {
            in.runOnMainSync(() -> now[0] = is.getAsBoolean());
            if (!now[0]) SystemClock.sleep(50);
        }
        assertTrue(what, now[0]);
    }

    private File photo(String name, int w, int h, boolean gain) throws Exception {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        b.eraseColor(Color.rgb(200, 180, 160));
        if (gain) {
            Bitmap g = Bitmap.createBitmap(w / 4, h / 4, Bitmap.Config.ARGB_8888);
            for (int y = 0; y < h / 4; y++) for (int x = 0; x < w / 4; x++) g.setPixel(x, y, x * 8 / w % 2 == 0 ? Color.BLACK : Color.WHITE);
            Gainmap m = new Gainmap(g);
            m.setRatioMax(4, 4, 4);
            m.setDisplayRatioForFullHdr(4);
            b.setGainmap(m);
        }
        File f = new File(c.getCacheDir(), "hdr-" + name + ".jpg");
        try (FileOutputStream o = new FileOutputStream(f)) {
            b.compress(Bitmap.CompressFormat.JPEG, 90, o);
        }
        return f;
    }
}
