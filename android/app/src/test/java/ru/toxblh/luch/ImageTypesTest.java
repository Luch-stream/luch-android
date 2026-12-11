// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class ImageTypesTest {
    private static final JSONArray PLAIN_TV = new JSONArray(ImageTypes.of(false, false));
    private static final List<String> PHONE_READS_HEIF = ImageTypes.of(true, false);

    @Test
    public void theListSaysHeifAndAvifOnlyWhenRead() {
        assertFalse(ImageTypes.of(false, false).contains(ImageTypes.HEIF));
        assertTrue(ImageTypes.of(true, false).contains(ImageTypes.HEIF));
        assertTrue(ImageTypes.of(false, true).contains(ImageTypes.AVIF));
        assertTrue(ImageTypes.of(false, false).contains("image/jpeg"));
    }

    @Test
    public void namesOfOneFormatAreOne() {
        assertEquals("image/heif", ImageTypes.normal("image/HEIC"));
        assertEquals("image/heif", ImageTypes.normal("image/heic-sequence"));
        assertEquals("image/jpeg", ImageTypes.normal("image/jpg; q=1"));
    }

    @Test
    public void whatGoesAsItIs() {
        assertTrue("a receiver with no list gets the original, as before", ImageTypes.asIs(null, "image/heic"));
        assertFalse(ImageTypes.asIs(PLAIN_TV, "image/heic"));
        assertFalse(ImageTypes.asIs(PLAIN_TV, "image/avif"));
        assertTrue(ImageTypes.asIs(PLAIN_TV, "image/jpeg"));
        assertTrue(ImageTypes.asIs(new JSONArray(ImageTypes.of(true, true)), "image/heic"));
        assertTrue("not a picture", ImageTypes.asIs(PLAIN_TV, "video/mp4"));
        assertEquals("IMG_1.jpg", ImageTypes.jpegName("IMG_1.HEIC"));
        assertEquals("photo.jpg", ImageTypes.jpegName(""));
    }

    private static SharePlan photos() {
        return SharePlan.of(Arrays.asList(new SharePlan.Shared("image/heic", "IMG_1.HEIC"),
                new SharePlan.Shared("image/jpeg", "IMG_2.jpg"), new SharePlan.Shared("image/avif", "IMG_3.avif")), null);
    }

    @Test
    public void aHeicGoesAsAJpegOnlyToATvThatDoesNotReadIt() throws Exception {
        SharePlan p = photos().forReceiver(new JSONObject().put("image_types", PLAIN_TV), PHONE_READS_HEIF);
        assertTrue(p.things.get(0).converted);
        assertEquals("image/jpeg", p.things.get(0).mime);
        assertEquals("IMG_1.jpg", p.things.get(0).name);
        assertFalse("a JPEG stays the original", p.things.get(1).converted);
        assertFalse("an AVIF this phone cannot read either goes as it is", p.things.get(2).converted);
        assertEquals("image/avif", p.things.get(2).mime);

        JSONObject heifTv = new JSONObject().put("image_types", new JSONArray(ImageTypes.of(true, true)));
        SharePlan same = photos();
        assertSame(same, same.forReceiver(heifTv, PHONE_READS_HEIF));
        assertSame("an older receiver: originals", same, same.forReceiver(new JSONObject(), PHONE_READS_HEIF));
    }
    /**
     * A DLNA TV (an LG among them) gets every photo it can be given as a JPEG made here to fit 3840x2160, upright and
     * baseline: a phone's 50 MP or Ultra HDR original showed black there. The message marks it fitted (the DIDL's
     * JPEG profile); a Luch receiver and Cast keep the originals.
     */
    @Test
    public void aDlnaTvGetsEveryPhotoMadeToFit() throws Exception {
        JSONObject dlna = new JSONObject().put("way", "dlna").put("image_types", new JSONArray(Arrays.asList("image/jpeg", "image/png")));
        SharePlan p = photos().forReceiver(dlna, PHONE_READS_HEIF);
        assertTrue(p.things.get(0).converted && p.things.get(0).fitted);
        assertTrue("a JPEG too", p.things.get(1).converted && p.things.get(1).fitted);
        assertEquals("image/jpeg", p.things.get(1).mime);
        assertEquals("IMG_2.jpg", p.things.get(1).name);
        assertFalse("one this phone cannot read goes as it is", p.things.get(2).converted);
        JSONObject m = p.message(Arrays.asList("u0", "u1", "u2"));
        assertTrue(m.getJSONArray("items").getJSONObject(1).getBoolean("fitted"));
        assertFalse(m.getJSONArray("items").getJSONObject(2).has("fitted"));

        SharePlan cast = photos().forReceiver(new JSONObject().put("way", "cast")
                .put("image_types", new JSONArray(ImageTypes.ALWAYS)), PHONE_READS_HEIF);
        assertFalse(cast.things.get(1).converted);
        assertFalse(cast.things.get(0).fitted);
        SharePlan luch = photos().forReceiver(new JSONObject().put("image_types", PLAIN_TV), PHONE_READS_HEIF);
        assertFalse(luch.things.get(0).fitted);
        assertFalse(luch.message(Arrays.asList("u0", "u1", "u2")).getJSONArray("items").getJSONObject(0).has("fitted"));
    }

    /**
     * An AirPlay TV gets every photo as a JPEG made to fit as well: its PUT /photo carries the bytes, read whole, and a
     * phone's 50 MP or Ultra HDR original is what an LG's viewer showed black by DLNA.
     */
    @Test
    public void anAirPlayTvGetsEveryPhotoMadeToFit() throws Exception {
        JSONObject airplay = new JSONObject().put("way", "airplay")
                .put("image_types", new JSONArray(Arrays.asList("image/jpeg")));
        SharePlan p = photos().forReceiver(airplay, PHONE_READS_HEIF);
        assertTrue(p.things.get(0).converted && p.things.get(0).fitted);
        assertTrue("a JPEG too", p.things.get(1).converted && p.things.get(1).fitted);
        assertEquals("image/jpeg", p.things.get(1).mime);
    }
}
