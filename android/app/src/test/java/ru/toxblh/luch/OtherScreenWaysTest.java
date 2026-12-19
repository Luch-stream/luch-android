// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;

import java.util.Arrays;

/** The rows' words for the new screen ways: DLNA says "screen" only once it can show it; the order stays. */
public class OtherScreenWaysTest {
    @Test
    public void dlnasLineFollowsWhetherItShowsTheScreen() {
        assertEquals(R.string.way_dlna_line,
                Ways.line(new Ways.Way("dlna", "dlna:x", Arrays.asList("media", "photo", "mirror"))));
        assertEquals(R.string.way_dlna_line_no_mirror, Ways.line(new Ways.Way("dlna", "dlna:x", Arrays.asList("media", "photo"))));
        assertFalse("not before ScreenCapture is merged", Ways.OTHER_SCREEN);
        assertEquals(Arrays.asList("luch", "cast", "miracast", "mice", "airplay", "browser", "dlna"), Ways.ALL);
    }
}
