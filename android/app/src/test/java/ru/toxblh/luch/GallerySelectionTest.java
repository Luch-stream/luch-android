// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class GallerySelectionTest {
    private static GalleryList.Item item(int id, String mime) {
        return new GalleryList.Item("content://media/external/images/media/" + id, id, mime, "IMG_" + id, 1000 - id,
                "camera", "Camera", 0);
    }

    @Test
    public void pickedInAnyOrderShownInTheGallerys() {
        List<GalleryList.Item> all = new ArrayList<>();
        for (int i = 0; i < 6; i++) all.add(item(i, i == 3 ? "video/mp4" : "image/jpeg"));
        GallerySelection s = new GallerySelection();
        assertFalse(s.active());
        s.toggle(all.get(4));
        s.toggle(all.get(1));
        s.toggle(all.get(3));
        assertTrue(s.active());
        assertEquals(3, s.size());
        assertEquals(Arrays.asList(all.get(1), all.get(3), all.get(4)), s.in(all));
        // a second tap takes it away
        s.toggle(all.get(3));
        assertFalse(s.has(all.get(3)));
        assertEquals(Arrays.asList(all.get(1), all.get(4)), s.in(all));
    }

    @Test
    public void atMostOnePhotoListsWorth() {
        GallerySelection s = new GallerySelection();
        for (int i = 0; i < GalleryShow.MAX; i++) assertTrue(s.toggle(item(i, "image/jpeg")));
        assertFalse("full", s.toggle(item(GalleryShow.MAX, "image/jpeg")));
        assertEquals(GalleryShow.MAX, s.size());
        assertTrue("taking one away still works", s.toggle(item(0, "image/jpeg")));
    }

    @Test
    public void filesGoneLeaveTheSelection() {
        GalleryList.Item a = item(1, "image/jpeg"), b = item(2, "image/jpeg");
        GallerySelection s = new GallerySelection();
        s.toggle(a);
        s.toggle(b);
        s.keepIn(Arrays.asList(b));
        assertEquals(1, s.size());
        assertTrue(s.has(b));
        s.clear();
        assertFalse(s.active());
    }
}
