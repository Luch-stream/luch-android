// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** Picture subtitle tracks a sender sends beside a converted film (PROTOCOL.md 4b, sub_types). */
public class PictureSubsTest {
    @Test
    public void theWelcomeListsThePictureFormatsMedia3Reads() {
        assertEquals(Arrays.asList("application/pgs", "application/vobsub", "application/dvbsubs"), PictureSubs.TYPES);
        assertTrue(PictureSubs.is("application/pgs"));
        assertFalse(PictureSubs.is("text/vtt"));
        assertFalse(PictureSubs.is((String) null));
    }

    /** The sender's picture entries go as Matroska files of their own; text ones stay subtitle configurations. */
    @Test
    public void picturesAreSplitFromTheTextEntries() throws Exception {
        JSONArray subs = new JSONArray()
                .put(new JSONObject().put("id", "s0").put("url", "http://h/s.vtt").put("mime", "text/vtt"))
                .put(new JSONObject().put("id", "p2").put("url", "http://h/p2.mks").put("mime", "application/pgs")
                        .put("forced", true))
                .put(new JSONObject().put("id", "p3").put("url", "http://h/p3.mks").put("mime", "application/vobsub"));
        assertFalse(PictureSubs.is(subs.getJSONObject(0)));
        assertTrue(PictureSubs.is(subs.getJSONObject(1)));
        assertTrue(PictureSubs.is(subs.getJSONObject(2)));
    }

    /**
     * A track of a sidecar comes out of the outer merge as "<child>:<its own id>" (child 0 the film): it is told by
     * the sender's id of that sidecar; any other is not one.
     */
    @Test
    public void aSidecarTrackIsKnownByItsChild() {
        assertEquals("p2", PictureSubs.sidecarId("1:1", Arrays.asList("p2", "p3")));
        assertEquals("p3", PictureSubs.sidecarId("2:1", Arrays.asList("p2", "p3")));
        assertNull(PictureSubs.sidecarId("0:1:s0", Arrays.asList("p2", "p3")));
        assertNull(PictureSubs.sidecarId("3:1", Arrays.asList("p2", "p3")));
        assertNull(PictureSubs.sidecarId("1", Arrays.asList("p2")));
        assertNull(PictureSubs.sidecarId(null, Arrays.asList("p2")));
        assertNull(PictureSubs.sidecarId("x:1", Collections.singletonList("p2")));
    }

    /** Shown from the start: the first forced track (the file's mark or the sender's), else none. */
    @Test
    public void theForcedTrackIsShownFromTheStart() {
        assertEquals(1, PictureSubs.shownAtStart(Arrays.asList(false, true, true)));
        assertEquals(-1, PictureSubs.shownAtStart(Arrays.asList(false, false)));
        assertEquals(-1, PictureSubs.shownAtStart(Collections.emptyList()));
    }

    /**
     * Where a picture cue goes on the video (Media3's SubtitlePainter): its position and line as fractions of the
     * video, anchored at their start, middle or end, its width a fraction too and its height as said, else as the
     * bitmap's shape.
     */
    @Test
    public void aBitmapCueIsPlacedAsMedia3Does() {
        // A PGS cue: 80% wide in the middle, its foot at 90% of the height, 10% high, on a 1920x1080 video.
        assertArrayEquals(new int[]{192, 864, 1728, 972},
                PictureSubs.place(0.5f, 1, 0.9f, 2, 0.8f, 0.1f, 1536, 108, 1920, 1080));
        // From its top-left corner, its height from the bitmap's shape (unset: Cue.DIMEN_UNSET).
        assertArrayEquals(new int[]{96, 54, 576, 114},
                PictureSubs.place(0.05f, 0, 0.05f, 0, 0.25f, -Float.MAX_VALUE, 400, 50, 1920, 1080));
    }

    /**
     * A sidecar is answered once the sender has read the whole film: a 503 or a broken connection is asked again
     * while the film plays (for up to ten minutes); one the sender has not got (404) or refuses is left out.
     */
    @Test
    public void aSidecarStillBeingMadeIsAskedAgain() {
        assertTrue(PictureSubs.fetchAgain(503, 1_000));
        assertTrue(PictureSubs.fetchAgain(-1, 1_000));          // the connection broke or timed out
        assertTrue(PictureSubs.fetchAgain(503, 9 * 60_000));
        assertFalse(PictureSubs.fetchAgain(503, 10 * 60_000));
        assertFalse(PictureSubs.fetchAgain(404, 1_000));
        assertFalse(PictureSubs.fetchAgain(403, 1_000));
    }

    /**
     * The player holds the sidecars that have come (their files' lengths), in the sender's order; it is made again
     * (from where it plays) only when that list has grown.
     */
    @Test
    public void theFilmIsMadeAgainOnlyForMoreSidecars() {
        java.util.Map<String, Long> got = new java.util.HashMap<>();
        java.util.List<String> order = Arrays.asList("p4", "p5", "p6");
        assertEquals(Collections.emptyList(), PictureSubs.ready(order, got));
        got.put("p5", 10L);
        assertEquals(Collections.singletonList("p5"), PictureSubs.ready(order, got));
        got.put("p4", 10L);
        assertEquals(Arrays.asList("p4", "p5"), PictureSubs.ready(order, got));
        assertTrue(PictureSubs.grown(Collections.singletonList("p5"), Arrays.asList("p4", "p5")));
        assertFalse(PictureSubs.grown(Arrays.asList("p4", "p5"), Arrays.asList("p4", "p5")));
        // An empty answer (a track with nothing in it) is no sidecar.
        got.put("p6", 0L);
        assertEquals(Arrays.asList("p4", "p5"), PictureSubs.ready(order, got));
    }

    /** Asked again ever later (2 s, 4 s, ... a minute at most): a sender whose read fails reads the film no oftener. */
    @Test
    public void aSidecarIsAskedAgainEverLater() {
        assertEquals(2000, PictureSubs.fetchPause(0));
        assertEquals(4000, PictureSubs.fetchPause(1));
        assertEquals(32000, PictureSubs.fetchPause(4));
        assertEquals(60000, PictureSubs.fetchPause(5));
        assertEquals(60000, PictureSubs.fetchPause(40));
    }
}
