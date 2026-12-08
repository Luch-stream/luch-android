// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

public class PhotoViewTest {
    // a 50 MP photo, 8192x6144, on a 1920x1080 TV: fitted by height, 0.17578 screen pixels per photo pixel
    private static final int W = 8192, H = 6144, SW = 1920, SH = 1080;

    @Test
    public void saidAndReadBack() throws Exception {
        JSONObject m = new PhotoView(2.5, 0.25, 0.75).message(3);
        assertEquals("photo_view", m.getString("t"));
        assertEquals(3, m.getInt("index"));
        PhotoView v = PhotoView.of(m);
        assertEquals(2.5, v.zoom, 1e-9);
        assertEquals(0.25, v.cx, 1e-9);
        assertEquals(0.75, v.cy, 1e-9);
        PhotoView wild = PhotoView.of(new JSONObject("{\"zoom\":100,\"cx\":-1,\"cy\":2}"));
        assertEquals(PhotoView.MAX, wild.zoom, 1e-9);
        assertEquals(0, wild.cx, 1e-9);
        assertEquals(1, wild.cy, 1e-9);
        assertTrue(PhotoView.of(new JSONObject()).fitted());
    }

    @Test
    public void fittedIsTheWholePhotoInTheMiddle() {
        PhotoView v = new PhotoView(1, 0.1, 0.9).within(W, H, SW, SH);
        assertEquals(0.5, v.cx, 1e-9);   // the photo is narrower than the screen: nothing to move to
        assertEquals(0.5, v.cy, 1e-9);
        assertArrayEquals(new int[]{0, 0, W, H}, PhotoView.seen(v, W, H, SW, SH));
    }

    @Test
    public void zoomedTheCentreStaysInsideThePhoto() {
        PhotoView v = new PhotoView(4, 0, 0).within(W, H, SW, SH);
        int[] seen = PhotoView.seen(v, W, H, SW, SH);
        assertEquals(0, seen[0]);
        assertEquals(0, seen[1]);
        // 4x of fitted: a quarter of the height seen, the screen's shape
        assertEquals(H / 4, seen[3] - seen[1], 2);
        assertEquals(Math.round(H / 4.0 * SW / SH), seen[2] - seen[0], 2);
    }

    @Test
    public void theRemoteGoesThroughTheStepsAndPans() {
        PhotoView v = PhotoView.FIT.next();
        assertEquals(2, v.zoom, 1e-9);
        assertEquals(4, v.next().zoom, 1e-9);
        assertTrue(v.next().next().fitted());
        PhotoView right = v.within(W, H, SW, SH).pan(1 / 3.0, 0, W, H, SW, SH);
        assertTrue(right.cx > 0.5);
        // panned far to the right, it stops at the edge
        PhotoView far = v;
        for (int i = 0; i < 20; i++) far = far.pan(1 / 3.0, 0, W, H, SW, SH);
        assertEquals(W, PhotoView.seen(far, W, H, SW, SH)[2]);
    }

    @Test
    public void aPinchKeepsTheSpotUnderTheFingers() {
        PhotoView v = PhotoView.FIT.zoomAt(2, 1100, 500, W, H, SW, SH);
        // the photo's point that was under (1100, 500) fitted is under it still
        double s1 = PhotoView.scale(PhotoView.FIT, W, H, SW, SH), s2 = PhotoView.scale(v, W, H, SW, SH);
        double ix = 0.5 + (1100 - SW / 2.0) / (s1 * W), iy = 0.5 + (500 - SH / 2.0) / (s1 * H);
        assertEquals(ix, v.cx + (1100 - SW / 2.0) / (s2 * W), 1e-6);
        assertEquals(iy, v.cy + (500 - SH / 2.0) / (s2 * H), 1e-6);
    }

    @Test
    public void thePartIsDecodedNoFinerThanTheScreen() {
        assertEquals(4, PhotoView.sample(PhotoView.scale(PhotoView.FIT, W, H, SW, SH)));   // 0.176: a quarter is enough
        assertEquals(1, PhotoView.sample(PhotoView.scale(new PhotoView(8, .5, .5), W, H, SW, SH)));
        assertEquals(1, PhotoView.sample(2));
    }

    @Test
    public void theUprightPartInTheFilesPixels() {
        // stored 40x20, turned 90 degrees to stand 20x40: the upright top-left 10x10 is the stored top-right... bottom
        int[] up = {0, 0, 10, 10};
        assertArrayEquals(new int[]{0, 10, 10, 20}, PhotoView.stored(up, 90, 40, 20));
        assertArrayEquals(new int[]{30, 10, 40, 20}, PhotoView.stored(up, 180, 40, 20));
        assertArrayEquals(new int[]{30, 0, 40, 10}, PhotoView.stored(up, 270, 40, 20));
        assertArrayEquals(up, PhotoView.stored(up, 0, 40, 20));
    }

    @Test
    public void thePartSeenOnA4kPanelIsDecodedForItsPixelsWithinTheCap() {
        // A 12000x9000 photo on 1080p menus over a 4K panel (drawn twice the views' size), zoomed 4×: a pixel of the
        // photo for each of the panel's, not of the menus'.
        PhotoView z4 = new PhotoView(4, .5, .5);
        double s4 = PhotoView.scale(z4, 12000, 9000, 1920, 1080);
        int[] seen = PhotoView.seen(z4, 12000, 9000, 1920, 1080);
        assertEquals(2, PhotoView.sample(s4));
        assertEquals(1, PhotoView.sample(s4 * 2, seen[2] - seen[0], seen[3] - seen[1], Sharpness.MAX_SIDE));
        // An 8000x6000 one zoomed 2×: a pixel each would be 5334 wide: halved, no worse than at the menus' size, never past the cap.
        PhotoView z2 = new PhotoView(2, .5, .5);
        double s2 = PhotoView.scale(z2, 8000, 6000, 1920, 1080);
        int[] seen2 = PhotoView.seen(z2, 8000, 6000, 1920, 1080);
        int sample = PhotoView.sample(s2 * 2, seen2[2] - seen2[0], seen2[3] - seen2[1], Sharpness.MAX_SIDE);
        assertEquals(PhotoView.sample(s2), sample);
        assertTrue((seen2[2] - seen2[0]) / sample <= Sharpness.MAX_SIDE);
    }
}
