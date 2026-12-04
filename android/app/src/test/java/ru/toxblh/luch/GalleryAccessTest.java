// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** What the gallery may read from the permissions Android granted, by version. */
public class GalleryAccessTest {
    private static GalleryStore.Access on(int sdk, boolean images, boolean video, boolean selected, boolean storage) {
        return GalleryStore.accessOf(sdk, images, video, selected, storage);
    }

    @Test
    public void beforeThirteenStorageIsAll() {
        assertEquals(GalleryStore.Access.ALL, on(21, false, false, false, true));
        assertEquals(GalleryStore.Access.ALL, on(32, false, false, false, true));
        assertEquals(GalleryStore.Access.NONE, on(32, true, true, false, false));
    }

    @Test
    public void fromThirteenBothKindsAreAll() {
        assertEquals(GalleryStore.Access.ALL, on(33, true, true, false, false));
        assertEquals(GalleryStore.Access.ALL, on(34, true, true, true, false));
        assertEquals(GalleryStore.Access.NONE, on(33, false, false, false, true));
    }

    /** Only photos, only videos, or Android 14's own choice of them: some, with the banner to ask again. */
    @Test
    public void oneKindOrTheSelectionIsSome() {
        assertEquals(GalleryStore.Access.SELECTED, on(33, true, false, false, false));
        assertEquals(GalleryStore.Access.SELECTED, on(33, false, true, false, false));
        assertEquals(GalleryStore.Access.SELECTED, on(34, false, false, true, false));
        assertEquals(GalleryStore.Access.NONE, on(34, false, false, false, false));
    }
}
