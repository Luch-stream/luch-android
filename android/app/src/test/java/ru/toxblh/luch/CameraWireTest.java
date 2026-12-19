// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/** The choices a phone makes for a computer's camera_start (PROTOCOL.md 4q): size, rate, lens, codec, turning. */
public class CameraWireTest {
    private static List<int[]> sizes(int... wh) {
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < wh.length; i += 2) out.add(new int[] {wh[i], wh[i + 1]});
        return out;
    }

    @Test
    public void theSizeIsTheNearestNeverLarger() {
        List<int[]> s = sizes(1920, 1080, 1280, 960, 1280, 720, 640, 480);
        assertArrayEquals(new int[] {1280, 720}, CameraWire.fitSize(1280, 720, s));
        assertArrayEquals(new int[] {1920, 1080}, CameraWire.fitSize(3840, 2160, s));
        // between two sizes: the one below, of the wish's shape
        assertArrayEquals(new int[] {1280, 720}, CameraWire.fitSize(1600, 900, s));
        assertArrayEquals(new int[] {640, 480}, CameraWire.fitSize(800, 600, s));
        // smaller than anything the lens makes: its smallest
        assertArrayEquals(new int[] {640, 480}, CameraWire.fitSize(320, 240, s));
        // a 4:3 wish gets the 4:3 size
        assertArrayEquals(new int[] {1280, 960}, CameraWire.fitSize(1280, 960, s));
    }

    @Test
    public void theRateIsTheHighestNoMoreThanAsked() {
        assertEquals(30, CameraWire.fitFps(30, Arrays.asList(15, 30, 60)));
        assertEquals(30, CameraWire.fitFps(50, Arrays.asList(15, 30, 60)));
        assertEquals(60, CameraWire.fitFps(120, Arrays.asList(15, 30, 60)));
        assertEquals(15, CameraWire.fitFps(10, Arrays.asList(15, 30)));
    }

    @Test
    public void theLensByIdFacingNextOrTheLastUsed() {
        List<CameraWire.Lens> l = Arrays.asList(lens("0", "back"), lens("1", "front"), lens("2", "back"));
        assertEquals("0", CameraWire.pickLens(null, l, null).id);
        assertEquals("1", CameraWire.pickLens(null, l, "1").id);
        assertEquals("1", CameraWire.pickLens("front", l, "0").id);
        assertEquals("2", CameraWire.pickLens("2", l, "0").id);
        assertEquals("1", CameraWire.pickLens("next", l, "0").id);
        assertEquals("0", CameraWire.pickLens("next", l, "2").id);
        assertNull(CameraWire.pickLens("external", l, "0"));
        assertNull(CameraWire.pickLens(null, Collections.<CameraWire.Lens>emptyList(), null));
    }

    private static CameraWire.Lens lens(String id, String facing) {
        return new CameraWire.Lens(id, facing, sizes(1280, 720), Collections.singletonList(30), false, 1f, 90);
    }

    @Test
    public void theCodecsAreTheComputersOrder() {
        assertEquals("video/avc", CameraWire.pickVideo(Arrays.asList("video/av01", "video/avc", "video/hevc"),
                new HashSet<>(Arrays.asList("video/hevc", "video/avc"))));
        assertNull(CameraWire.pickVideo(Collections.singletonList("video/av01"), new HashSet<>(Arrays.asList("video/avc"))));
        assertEquals("audio/opus", CameraWire.pickSound(Arrays.asList("audio/opus", "audio/pcm"), true));
        assertEquals("audio/pcm", CameraWire.pickSound(Arrays.asList("audio/opus", "audio/pcm"), false));
    }

    @Test
    public void howFarTheFramesAreTurned() {
        // a back sensor mounted at 90: upright phone 90, on its left side (turned 270 clockwise) 0
        assertEquals(90, CameraWire.rotation(90, 0, false));
        assertEquals(0, CameraWire.rotation(90, 270, false));
        assertEquals(180, CameraWire.rotation(90, 90, false));
        // a front sensor at 270 turns the other way
        assertEquals(270, CameraWire.rotation(270, 0, true));
        assertEquals(180, CameraWire.rotation(270, 90, true));
        // the accelerometer's angle as a quarter turn, sticky near the diagonals
        assertEquals(0, CameraWire.quarter(10, 0));
        assertEquals(0, CameraWire.quarter(50, 0));
        assertEquals(90, CameraWire.quarter(60, 0));
        assertEquals(90, CameraWire.quarter(40, 90));
        assertEquals(0, CameraWire.quarter(350, 0));
        assertEquals(270, CameraWire.quarter(-1, 270));
    }

    @Test
    public void theCaptureTimeIsOnTheSoundsClock() {
        // the sensor on the uptime clock: its own time; on the elapsed-realtime clock: moved by the clocks' difference
        assertEquals(1_000_000, CameraWire.capturePts(1_000_000, 1_020_000, 9_020_000, false));
        assertEquals(1_000_000, CameraWire.capturePts(9_000_000, 1_020_000, 9_020_000, true));
        // a timestamp from nowhere: now
        assertEquals(1_020_000, CameraWire.capturePts(77_000_000, 1_020_000, 9_020_000, false));
        assertEquals(200, CameraWire.host(1_000_000, 1_020_000));
        assertEquals(0, CameraWire.host(1_020_000, 1_000_000));
    }

    @Test
    public void base64AsEveryOtherReadsIt() {
        byte[] key = new byte[16];
        for (int i = 0; i < 16; i++) key[i] = (byte) i;
        assertArrayEquals(key, CameraWire.base64("AAECAwQFBgcICQoLDA0ODw=="));
        assertNull(CameraWire.base64("not base64!"));
    }
}
