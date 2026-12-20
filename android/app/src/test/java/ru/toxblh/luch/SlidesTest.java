// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A PDF's pages as pictures for a TV without Luch, as luchd's present.rs Slides (its test's vector). */
public class SlidesTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final List<Integer> made = Collections.synchronizedList(new ArrayList<>());

    private Slides.Make make() {
        return new Slides.Make() {
            @Override
            public void page(int page, int w, int h, File out) throws IOException {
                made.add(page);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                try (FileOutputStream o = new FileOutputStream(out)) {
                    o.write(new byte[] {(byte) 0xff, (byte) 0xd8, (byte) page});
                }
            }

            @Override
            public void black(int w, int h, File out) throws IOException {
                try (FileOutputStream o = new FileOutputStream(out)) {
                    o.write(new byte[] {(byte) 0xff, (byte) 0xd8, 0});
                }
            }
        };
    }

    /** luchd present.rs slides_are_made_once_and_ahead: 5 pages, page 1 shown: 1, then 2, 3 and 0 ahead, each once. */
    @Test
    public void slidesAreMadeOnceAndAhead() throws Exception {
        File dir = new File(tmp.getRoot(), "slides");
        Slides s = new Slides(dir, 64, 36, 5, make());
        s.readyAndAhead(1);
        assertTrue(s.path(1).isFile());
        long until = System.currentTimeMillis() + 3000;
        while (!(s.path(2).isFile() && s.path(3).isFile() && s.path(0).isFile()) && System.currentTimeMillis() < until) {
            Thread.sleep(20);
        }
        assertTrue(s.path(2).isFile() && s.path(3).isFile() && s.path(0).isFile());
        s.ready(2);
        List<Integer> m = new ArrayList<>(made);
        Collections.sort(m);
        assertEquals("each once", java.util.Arrays.asList(0, 1, 2, 3), m);
        try {
            s.ready(5);
            fail("there is no such");
        } catch (IOException expected) {
            // as luchd
        }
        assertFalse(s.path(4).isFile());
        // served: made on the TV's first request, ranges from an offset
        ShareServer.Source page5 = s.source(4);
        assertEquals(3, page5.length());
        try (InputStream in = page5.open(2)) {
            assertEquals(4, in.read());
        }
        assertEquals(3, s.blackSource().length());
        s.close();
        until = System.currentTimeMillis() + 3000;
        while (dir.exists() && System.currentTimeMillis() < until) Thread.sleep(20);
        assertFalse("gone with the show", dir.exists());
    }

    @Test
    public void aPageIsFittedWithBars() {
        // A4 portrait (595x842 pt) in Full HD: 763 wide, bars at the sides
        assertArrayEquals(new int[] {578, 0, 763, 1080}, Slides.fit(595, 842, 1920, 1080));
        // 4:3 slide
        assertArrayEquals(new int[] {240, 0, 1440, 1080}, Slides.fit(720, 540, 1920, 1080));
        // wider than 16:9: bars above and below
        assertArrayEquals(new int[] {0, 60, 1920, 960}, Slides.fit(2000, 1000, 1920, 1080));
        assertArrayEquals(new int[] {0, 0, 1920, 1080}, Slides.fit(0, 0, 1920, 1080));
    }
}
