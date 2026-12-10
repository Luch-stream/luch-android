// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The line under the player's controls at the start (PROTOCOL.md 4b, "On the TV"): subtitles, quality, speed. */
public class PlayerLineTest {
    private static final PlayerLine.Words EN = new PlayerLine.Words("Subtitles", "Off", "Speed");

    @Test
    public void allThree() {
        assertEquals("Subtitles: English  ·  1080p  ·  Speed 1.5×",
                PlayerLine.text(EN, true, "English", 1920, 1080, null, 1.5f));
    }

    @Test
    public void subtitlesOffOnlyWhenThereAreAny() {
        assertEquals("Subtitles: Off  ·  720p  ·  Speed 1×", PlayerLine.text(EN, true, null, 1280, 720, null, 1f));
        assertEquals("720p  ·  Speed 1×", PlayerLine.text(EN, false, null, 1280, 720, null, 1f));
    }

    @Test
    public void qualityFromThePictureElseTheSourcesLabelElseNone() {
        assertEquals("2160p  ·  Speed 1×", PlayerLine.text(EN, false, null, 3840, 2160, "1080p", 1f));
        assertEquals("2160p  ·  Speed 1×", PlayerLine.text(EN, false, null, 2160, 3840, null, 1f));   // upright
        // a wide film is named by its width, as a 1080p or 4K one is
        assertEquals("1080p  ·  Speed 1×", PlayerLine.text(EN, false, null, 1920, 800, null, 1f));
        assertEquals("2160p  ·  Speed 1×", PlayerLine.text(EN, false, null, 3840, 1600, null, 1f));
        assertEquals("720p  ·  Speed 1×", PlayerLine.text(EN, false, null, 1280, 544, null, 1f));
        assertEquals("480p  ·  Speed 1×", PlayerLine.text(EN, false, null, 640, 480, null, 1f));   // 4:3
        assertEquals("1080p  ·  Speed 1×", PlayerLine.text(EN, false, null, 1916, 796, null, 1f));   // cropped
        assertEquals("1080p  ·  Speed 1×", PlayerLine.text(EN, false, null, 1080, 2400, null, 1f));  // a phone's
        assertEquals("1000p  ·  Speed 1×", PlayerLine.text(EN, false, null, 1000, 1000, null, 1f));
        assertEquals("1080p  ·  Speed 2×", PlayerLine.text(EN, false, null, 0, 0, "1080p", 2f));
        assertEquals("Speed 0.75×", PlayerLine.text(EN, false, null, 0, 0, "", 0.75f));
        assertEquals("Speed 1×", PlayerLine.text(EN, false, null, 0, 0, "—", 1f));
    }
}
