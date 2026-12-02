// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TimeZone;

public class GalleryRowsTest {
    private static final TimeZone ZONE = TimeZone.getTimeZone("Europe/Rome");
    private static final long H = 3600_000L, DAY = 24 * H;
    /** 2026-03-10 00:00 in Rome (UTC+1 then). */
    private static final long MARCH_10 = 1773097200_000L;

    private static GalleryList.Item at(int id, long ms) {
        return new GalleryList.Item("content://media/external/images/media/" + id, id, "image/jpeg", "IMG_" + id + ".jpg",
                ms, "camera", "Camera", 0);
    }

    @Test
    public void eachDayUnderItsHeadingInRowsOfItsOwn() {
        List<GalleryList.Item> items = new ArrayList<>();
        for (int i = 0; i < 5; i++) items.add(at(i, MARCH_10 + DAY + 20 * H - i * H));   // 11 March, five
        items.add(at(5, MARCH_10 + 23 * H));   // 10 March, late evening
        items.add(at(6, MARCH_10 + 30_000));   // 10 March, just after midnight
        List<GalleryList.Row> rows = GalleryList.rows(items, 3, ZONE);
        assertEquals(5, rows.size());
        assertTrue(rows.get(0).header);
        assertEquals(MARCH_10 + DAY, rows.get(0).day);
        assertRow(rows.get(1), 0, 3);
        assertRow(rows.get(2), 3, 5);   // the day's last row is short: the next day starts a new one
        assertTrue(rows.get(3).header);
        assertEquals(MARCH_10, rows.get(3).day);
        assertRow(rows.get(4), 5, 7);
        assertEquals(2, GalleryList.rowOf(rows, 4));
        assertEquals(4, GalleryList.rowOf(rows, 6));
        assertEquals(-1, GalleryList.rowOf(rows, 7));
    }

    @Test
    public void midnightIsTheZonesNotUtcs() {
        // 23:30 UTC on 9 March is 00:30 on 10 March in Rome
        List<GalleryList.Item> items = Arrays.asList(at(1, MARCH_10 + 30 * 60_000), at(2, MARCH_10 - 30 * 60_000));
        List<GalleryList.Row> rows = GalleryList.rows(items, 4, ZONE);
        assertEquals(4, rows.size());
        assertEquals(MARCH_10, rows.get(0).day);
        assertEquals(MARCH_10 - DAY, rows.get(2).day);
    }

    @Test
    public void undatedFilesComeUnderNoHeading() {
        List<GalleryList.Item> items = Arrays.asList(at(1, MARCH_10 + H), at(2, 0), at(3, 0));
        List<GalleryList.Row> rows = GalleryList.rows(items, 4, ZONE);
        assertEquals(3, rows.size());
        assertTrue(rows.get(0).header);
        assertRow(rows.get(1), 0, 1);
        assertRow(rows.get(2), 1, 3);
    }

    @Test
    public void nothingNoRows() {
        assertTrue(GalleryList.rows(new ArrayList<>(), 3, ZONE).isEmpty());
    }

    private static void assertRow(GalleryList.Row r, int start, int end) {
        assertFalse(r.header);
        assertEquals(start, r.start);
        assertEquals(end, r.end);
    }
}
