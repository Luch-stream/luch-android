// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class GalleryListTest {
    private static GalleryList.Item item(long id, String mime, long taken, String album) {
        return new GalleryList.Item("content://media/external/images/media/" + id, id, mime, "IMG_" + id + ".jpg", taken,
                album, album.isEmpty() ? "" : album.substring(0, 1).toUpperCase() + album.substring(1), 0);
    }

    @Test
    public void newestFirstThenTheLaterAdded() {
        GalleryList.Item a = item(1, "image/jpeg", 100, "camera"), b = item(2, "image/jpeg", 300, "camera"),
                c = item(3, "video/mp4", 200, "camera"), d = item(4, "image/jpeg", 200, "camera");
        List<GalleryList.Item> s = GalleryList.newestFirst(Arrays.asList(a, b, c, d));
        assertEquals(Arrays.asList(b, d, c, a), s);
    }

    @Test
    public void undatedPickedFilesKeepTheirOrderAtTheEnd() {
        GalleryList.Item a = new GalleryList.Item("content://x/1", -1, "image/jpeg", "a.jpg", 0, "", "", 0),
                b = new GalleryList.Item("content://x/2", -1, "image/jpeg", "b.jpg", 0, "", "", 0),
                c = new GalleryList.Item("content://x/3", -1, "image/jpeg", "c.jpg", 50, "", "", 0);
        assertEquals(Arrays.asList(c, a, b), GalleryList.newestFirst(Arrays.asList(a, b, c)));
    }

    @Test
    public void albumsByTheirNewestWithCountAndCover() {
        List<GalleryList.Item> s = GalleryList.newestFirst(Arrays.asList(item(1, "image/jpeg", 100, "camera"),
                item(2, "image/jpeg", 400, "screenshots"), item(3, "image/jpeg", 300, "camera"),
                item(4, "image/jpeg", 50, "")));
        List<GalleryList.Album> albums = GalleryList.albums(s);
        assertEquals(2, albums.size());
        assertEquals("screenshots", albums.get(0).id);
        assertEquals("Screenshots", albums.get(0).name);
        assertEquals(1, albums.get(0).count);
        assertEquals("camera", albums.get(1).id);
        assertEquals(2, albums.get(1).count);
        assertEquals(3, albums.get(1).cover.id);
        assertEquals(2, GalleryList.in(s, "camera").size());
        assertSame(s, GalleryList.in(s, ""));
        assertEquals(4, GalleryList.in(s, null).size());
    }

    private static GalleryList.Item file(String name, String mime, String album) {
        return new GalleryList.Item("content://x/" + album + name, 1, mime, name, 0, album, album, 0);
    }

    @Test
    public void aRawPhotoWithItsOrdinaryTwinIsLeftOut() {
        GalleryList.Item pixel = file("PXL_1.RAW-01.COVER.jpg", "image/jpeg", "camera"),
                pixelRaw = file("PXL_1.RAW-02.ORIGINAL.dng", "image/x-adobe-dng", "camera"),
                heic = file("IMG_2.heic", "image/heic", "camera"), nef = file("IMG_2.NEF", "image/x-nikon-nef", "camera"),
                alone = file("PXL_3.dng", "image/x-adobe-dng", "camera"),
                elsewhere = file("PXL_3.jpg", "image/jpeg", "downloads"),
                video = file("IMG_4.mp4", "video/mp4", "camera"), beside = file("IMG_4.dng", "image/x-adobe-dng", "camera");
        assertEquals(Arrays.asList(pixel, heic, alone, elsewhere, video, beside), GalleryList.withoutRawTwins(
                Arrays.asList(pixel, pixelRaw, heic, nef, alone, elsewhere, video, beside)));
    }

    @Test
    public void withoutScreenshotsTheRestKeepsItsOrder() {
        GalleryList.Item a = item(1, "image/jpeg", 400, "camera"), shot = item(2, "image/png", 300, "screenshots"),
                video = item(3, "video/mp4", 200, "camera"), loose = item(4, "image/jpeg", 100, "");
        List<GalleryList.Item> all = Arrays.asList(a, shot, video, loose);
        assertEquals(Arrays.asList(a, video, loose), GalleryList.withoutScreenshots(all));
        assertEquals("their album still has them", Arrays.asList(shot), GalleryList.in(all, "screenshots"));
        assertTrue(GalleryList.isScreenshots("Screenshots"));
        assertFalse(GalleryList.isScreenshots("Screenshots of the trip"));
    }

    @Test
    public void videosAreToldByTheirType() {
        assertTrue(item(1, "video/mp4", 0, "").video);
        assertFalse(item(1, "image/heic", 0, "").video);
    }

    @Test
    public void findsByLink() {
        List<GalleryList.Item> s = Arrays.asList(item(1, "image/jpeg", 1, ""), item(2, "image/jpeg", 1, ""));
        assertEquals(1, GalleryList.find(s, "content://media/external/images/media/2"));
        assertEquals(-1, GalleryList.find(s, "content://media/external/images/media/9"));
        assertEquals(-1, GalleryList.find(s, null));
    }

    @Test
    public void aListReadAgainUnchangedIsTheSame() {
        List<GalleryList.Item> a = Arrays.asList(item(1, "image/jpeg", 1, ""), item(2, "image/jpeg", 1, ""));
        List<GalleryList.Item> again = Arrays.asList(item(1, "image/jpeg", 1, ""), item(2, "image/jpeg", 1, ""));
        assertTrue(GalleryList.sameFiles(a, again));
        assertFalse(GalleryList.sameFiles(a, Arrays.asList(item(2, "image/jpeg", 1, ""), item(1, "image/jpeg", 1, ""))));
        assertFalse(GalleryList.sameFiles(a, Arrays.asList(item(1, "image/jpeg", 1, ""))));
    }

    @Test
    public void theGrantsOfFilesNoLongerPickedAreGivenBack() {
        assertEquals(Arrays.asList("content://p/1", "content://p/3"), GalleryList.dropped(
                Arrays.asList("content://p/1", "content://p/2", "content://p/3", "content://p/1", ""),
                Arrays.asList("content://p/2", "content://p/4")));
        assertTrue(GalleryList.dropped(Arrays.asList(""), Arrays.asList("content://p/1")).isEmpty());
    }

    @Test
    public void durations() {
        assertEquals("0:07", GalleryList.duration(7_400));
        assertEquals("12:30", GalleryList.duration(750_000));
        assertEquals("1:02:03", GalleryList.duration(3_723_000));
        assertEquals("0:00", GalleryList.duration(-5));
    }

    @Test
    public void aPhotoIsDecodedNoSmallerThanItIsDrawn() {
        // 4000×3000 fitted into a 1080×2400 phone held upright: drawn 1080 wide, so 2000 (÷2) is the least to keep
        assertEquals(2, Thumbs.sample(4000, 3000, 1080, 2400));
        assertEquals(1, Thumbs.sample(800, 600, 1080, 2400));
        assertEquals(4, Thumbs.sample(8000, 6000, 1920, 1080));
        assertEquals(1, Thumbs.sample(0, 0, 100, 100));
    }
}
