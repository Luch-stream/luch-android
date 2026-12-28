// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class GalleryShowTest {
    /** A gallery from a pattern: p a photo, v a video. */
    private static List<GalleryList.Item> gallery(String kinds) {
        List<GalleryList.Item> out = new ArrayList<>();
        for (int i = 0; i < kinds.length(); i++) {
            boolean video = kinds.charAt(i) == 'v';
            out.add(new GalleryList.Item("content://media/external/" + i, i, video ? "video/mp4" : "image/jpeg",
                    (video ? "VID_" : "IMG_") + i, 1000L - i, "camera", "Camera", video ? 5000 : 0));
        }
        return out;
    }

    private static String photos(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append('p');
        return b.toString();
    }

    @Test
    public void aPhotoGoesWithItsNeighboursAndIsUp() {
        GalleryShow.Step s = GalleryShow.at(gallery("ppppp"), 2, 200);
        assertFalse(s.video);
        assertEquals(Arrays.asList(0, 1, 2, 3, 4), s.positions);
        assertEquals(2, s.index);
        assertEquals(2, s.up());
    }

    @Test
    public void aVideoPagedOntoWaitsForPlayUnlessAutoplayIsOn() {
        List<GalleryList.Item> g = gallery("pv");
        assertTrue(GalleryShow.waits(GalleryShow.at(g, 1), false));
        assertFalse(GalleryShow.waits(GalleryShow.at(g, 1), true));
        assertFalse("a photo has nothing to wait for", GalleryShow.waits(GalleryShow.at(g, 0), false));
    }

    @Test
    public void onlyAVideoThatPlayedToItsEndLeavesTheShowOn() {
        assertTrue(GalleryShow.goesOnAfter("ended", "ended"));
        assertFalse("the TV could not play it", GalleryShow.goesOnAfter("ended", "error"));
        assertFalse(GalleryShow.goesOnAfter("back", "playing"));
    }

    @Test
    public void videosAreLeftOutOfThePhotos() {
        GalleryShow.Step s = GalleryShow.at(gallery("pvpvp"), 2, 200);
        assertEquals(Arrays.asList(0, 2, 4), s.positions);
        assertEquals(1, s.index);
    }

    @Test
    public void aVideoGoesAlone() {
        GalleryShow.Step s = GalleryShow.at(gallery("pvp"), 1, 200);
        assertTrue(s.video);
        assertEquals(Arrays.asList(1), s.positions);
        assertEquals(0, s.index);
    }

    @Test
    public void aLongGalleryIsCutAroundTheOneTapped() {
        List<GalleryList.Item> g = gallery(photos(1000));
        GalleryShow.Step s = GalleryShow.at(g, 500, 200);
        assertEquals(200, s.positions.size());
        assertEquals(500, s.up());
        assertEquals(99, s.index);   // 99 before, 100 after
        assertEquals(401, (int) s.positions.get(0));
        assertEquals(600, (int) s.positions.get(199));
    }

    @Test
    public void nearAnEndTheOtherSideFillsTheList() {
        List<GalleryList.Item> g = gallery(photos(1000));
        GalleryShow.Step first = GalleryShow.at(g, 3, 200);
        assertEquals(200, first.positions.size());
        assertEquals(0, (int) first.positions.get(0));
        assertEquals(3, first.index);
        GalleryShow.Step last = GalleryShow.at(g, 998, 200);
        assertEquals(200, last.positions.size());
        assertEquals(999, (int) last.positions.get(199));
        assertEquals(198, last.index);
        assertEquals(800, (int) last.positions.get(0));
    }

    @Test
    public void neverMoreThanTheReceiverTakes() {
        GalleryShow.Step s = GalleryShow.at(gallery(photos(300)), 150);
        assertEquals(PhotoSession.MAX_ITEMS, s.positions.size());
    }

    @Test
    public void aTurnWithinTheListIsAPhotoIndex() {
        List<GalleryList.Item> g = gallery("ppvpp");
        GalleryShow.Step s = GalleryShow.at(g, 0, 200);   // 0, 1, 3, 4
        GalleryShow.Turn t = GalleryShow.turn(s, g, 3, 200);
        assertEquals(2, t.index);
        assertNull(t.send);
    }

    @Test
    public void aTurnToWhatIsUpDoesNothing() {
        List<GalleryList.Item> g = gallery("ppp");
        GalleryShow.Step s = GalleryShow.at(g, 1, 200);
        assertTrue(GalleryShow.turn(s, g, 1, 200).nothing());
        GalleryShow.Step v = GalleryShow.at(gallery("pvp"), 1, 200);
        assertTrue(GalleryShow.turn(v, gallery("pvp"), 1, 200).nothing());
    }

    @Test
    public void aVideoPagedOntoIsSentAlone() {
        List<GalleryList.Item> g = gallery("ppvpp");
        GalleryShow.Step s = GalleryShow.at(g, 1, 200);
        GalleryShow.Turn t = GalleryShow.turn(s, g, 2, 200);
        assertEquals(-1, t.index);
        assertNotNull(t.send);
        assertTrue(t.send.video);
        assertEquals(2, t.send.up());
    }

    @Test
    public void fromAVideoAPhotoComesWithANewList() {
        List<GalleryList.Item> g = gallery("ppvpp");
        GalleryShow.Step v = GalleryShow.at(g, 2, 200);
        GalleryShow.Turn t = GalleryShow.turn(v, g, 3, 200);
        assertNotNull(t.send);
        assertFalse(t.send.video);
        assertEquals(Arrays.asList(0, 1, 3, 4), t.send.positions);
        assertEquals(2, t.send.index);
    }

    @Test
    public void pastTheEndOfTheListANewOneIsSent() {
        List<GalleryList.Item> g = gallery(photos(1000));
        GalleryShow.Step s = GalleryShow.at(g, 500, 200);
        GalleryShow.Turn inside = GalleryShow.turn(s, g, 600, 200);
        assertEquals(199, inside.index);
        GalleryShow.Turn past = GalleryShow.turn(s, g, 601, 200);
        assertEquals(-1, past.index);
        assertEquals(601, past.send.up());
        assertEquals(99, past.send.index);
    }

    @Test
    public void withNothingShownATurnSends() {
        List<GalleryList.Item> g = gallery("pp");
        GalleryShow.Turn t = GalleryShow.turn(null, g, 1, 200);
        assertNotNull(t.send);
        assertEquals(1, t.send.up());
    }
}
