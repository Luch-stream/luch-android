// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * An encoder that worked and then broke in the middle of a show: the show goes on with the next rung of its ladder,
 * a new start only when the codec or the size changes, and never back to a rung that broke.
 */
public class EncoderLadderTest {
    private static final String HEVC = "video/hevc", AVC = "video/avc", AV1 = "video/av01";
    private static final String HW_HEVC = "c2.hw.hevc.encoder", HW_AVC = "c2.hw.avc.encoder",
            HW_AV1 = "c2.hw.av1.encoder", SW_AVC = "c2.android.avc.encoder";

    /** A fake encoder: {@code frames} frames, then it throws as a MediaCodec whose codec died does. */
    static final class Fake {
        final String name;
        final Sender.Plan plan;
        int left;

        Fake(String name, Sender.Plan plan, int frames) {
            this.name = name;
            this.plan = plan;
            this.left = frames;
        }

        void frame() {
            if (left-- <= 0) throw new IllegalStateException(name + " codec died");
        }
    }

    /** The phone's encoders: each codec's hardware one, Android's own H.264; how many frames each makes, which refuse. */
    static final class Phone {
        final Map<String, Integer> lives = new HashMap<>();
        final List<String> refuse = new ArrayList<>();
        final List<String> opened = new ArrayList<>();

        EncoderLadder<Fake> ladder() {
            return new EncoderLadder<>(p -> p.software ? SW_AVC : AV1.equals(p.mime) ? HW_AV1 : HEVC.equals(p.mime)
                    ? HW_HEVC : HW_AVC, (p, name) -> {
                        if (refuse.contains(name + " " + p)) throw new IllegalArgumentException("refused " + p);
                        opened.add(name + " " + p);
                        Integer n = lives.get(name);
                        return new Fake(name, p, n == null ? Integer.MAX_VALUE : n);
                    });
        }
    }

    private static List<Sender.Plan> plans(String first, int w, int h) {
        return Sender.ladder(first, Arrays.asList(AV1, HEVC, AVC), w, h);
    }

    @Test
    public void aWorkingEncoderThatBreaksGivesWayToTheNextCodecWithANewStart() throws Exception {
        Phone phone = new Phone();
        phone.lives.put(HW_HEVC, 100);
        EncoderLadder<Fake> ladder = phone.ladder();
        EncoderLadder.Rung<Fake> r = ladder.start(plans(HEVC, 1920, 1080));
        assertEquals(HW_HEVC, r.name);
        int shown = 0;
        String why = null;
        try {
            while (true) {
                r.encoder.frame();
                shown++;
            }
        } catch (IllegalStateException e) {
            why = e.getMessage();
        }
        assertEquals(100, shown);
        ladder.drain();
        EncoderLadder.Step<Fake> step = ladder.broke(why, plans(HEVC, 1920, 1080));
        // HEVC's other ways are on the same encoder that broke: the next codec of the ladder, AV1.
        assertEquals(HW_AV1, step.next.name);
        assertEquals("video/av01 1920x1080", step.next.plan.toString());
        assertTrue("another codec: a new start", step.newStart);
        assertEquals(Arrays.asList(
                "encoder video/hevc c2.hw.hevc.encoder broke mid-show: c2.hw.hevc.encoder codec died; "
                        + "next video/av01 c2.hw.av1.encoder"), ladder.drain());
        assertEquals("start again with video/av01 1920x1080: c2.hw.hevc.encoder broke mid-show",
                EncoderLadder.againLine(step.next.plan, ladder.brokeWhy(step)));
        assertSame(step.next, ladder.current());
    }

    @Test
    public void theSameCodecOnAnotherEncoderAtTheSameSizeNeedsOnlyAKeyframe() throws Exception {
        Phone phone = new Phone();
        phone.lives.put(HW_AVC, 10);
        EncoderLadder<Fake> ladder = phone.ladder();
        // A small screen: the software H.264 rung is at the same size as the hardware one.
        EncoderLadder.Rung<Fake> r = ladder.start(Sender.ladder(AVC, Arrays.asList(AVC), 1280, 720));
        assertEquals(HW_AVC, r.name);
        ladder.drain();
        EncoderLadder.Step<Fake> step = ladder.broke("codec died", Sender.ladder(AVC, Arrays.asList(AVC), 1280, 720));
        assertEquals(SW_AVC, step.next.name);
        assertFalse("same codec and size: no new start", step.newStart);
        assertEquals(Arrays.asList(
                "encoder video/avc c2.hw.avc.encoder broke mid-show: codec died; next video/avc c2.android.avc.encoder",
                "video/avc goes on with c2.android.avc.encoder: no new start, a keyframe first"), ladder.drain());
    }

    @Test
    public void aRungThatBrokeIsNeverTakenAgainAndTheLastOneEndsTheShowNamingEach() throws Exception {
        Phone phone = new Phone();
        phone.lives.put(HW_AV1, 5);
        phone.lives.put(HW_HEVC, 5);
        phone.lives.put(HW_AVC, 5);
        phone.lives.put(SW_AVC, 5);
        EncoderLadder<Fake> ladder = phone.ladder();
        EncoderLadder.Rung<Fake> r = ladder.start(plans(AV1, 1920, 1080));
        List<String> used = new ArrayList<>();
        EncoderLadder.Step<Fake> step;
        do {
            used.add(r.name);
            try {
                while (true) r.encoder.frame();
            } catch (IllegalStateException e) {
                step = ladder.broke(e.getMessage(), plans(AV1, 1920, 1080));
            }
            r = step.next;
        } while (r != null);
        assertEquals("each encoder once, down the ladder", Arrays.asList(HW_AV1, HW_HEVC, HW_AVC, SW_AVC), used);
        assertNull(step.next);
        for (String said : new String[] {"video/av01 c2.hw.av1.encoder: c2.hw.av1.encoder codec died",
                "video/hevc c2.hw.hevc.encoder: c2.hw.hevc.encoder codec died",
                "video/avc c2.hw.avc.encoder: c2.hw.avc.encoder codec died",
                "video/avc c2.android.avc.encoder: c2.android.avc.encoder codec died"}) {
            assertTrue(step.words, step.words.contains(said));
        }
        List<String> log = ladder.drain();
        assertEquals("encoder video/avc c2.android.avc.encoder broke mid-show: c2.android.avc.encoder codec died; "
                + "no other encoder", log.get(log.size() - 1));
    }

    @Test
    public void aRungThatRefusedAtTheStartIsNotTriedAgainMidShow() throws Exception {
        Phone phone = new Phone();
        // AV1 refuses every way at the start: the show starts on HEVC.
        for (Sender.Plan p : plans(AV1, 1920, 1080)) if (AV1.equals(p.mime)) phone.refuse.add(HW_AV1 + " " + p);
        phone.lives.put(HW_HEVC, 3);
        EncoderLadder<Fake> ladder = phone.ladder();
        EncoderLadder.Rung<Fake> r = ladder.start(plans(AV1, 1920, 1080));
        assertEquals(HW_HEVC, r.name);
        List<String> log = ladder.drain();
        assertEquals("encoder video/av01 c2.hw.av1.encoder refused at start: java.lang.IllegalArgumentException: "
                + "refused video/av01 1920x1080; next video/av01 c2.hw.av1.encoder", log.get(0));
        assertTrue(log.get(log.size() - 1), log.get(log.size() - 1).endsWith("; next video/hevc c2.hw.hevc.encoder"));
        phone.opened.clear();
        EncoderLadder.Step<Fake> step = ladder.broke("codec died", plans(AV1, 1920, 1080));
        assertEquals(HW_AVC, step.next.name);
        assertEquals("below the rung that broke only", Arrays.asList(HW_AVC + " video/avc 1920x1080"), phone.opened);
    }

    @Test
    public void aNewSizeLaterDoesNotGoBackToTheEncoderThatBroke() throws Exception {
        Phone phone = new Phone();
        phone.lives.put(HW_AVC, 3);
        EncoderLadder<Fake> ladder = phone.ladder();
        ladder.start(Sender.ladder(AVC, Arrays.asList(AVC), 1920, 1080));
        EncoderLadder.Step<Fake> step = ladder.broke("codec died", Sender.ladder(AVC, Arrays.asList(AVC), 1920, 1080));
        assertEquals(SW_AVC, step.next.name);
        assertTrue("the software rung is smaller: a new start", step.newStart);
        // The phone turned: the rotation's ladder (its codec only) starts with the hardware encoder that broke.
        EncoderLadder.Rung<Fake> turned = ladder.start(Sender.ladder(AVC, Arrays.asList(AVC), 1080, 1920));
        assertEquals(SW_AVC, turned.name);
        assertEquals("start again with video/avc 720x1280: new size", EncoderLadder.againLine(turned.plan, "new size"));
    }

    @Test
    public void nothingLeftAtTheStartEndsWithEveryRefusal() {
        Phone phone = new Phone();
        for (Sender.Plan p : Sender.ladder(AVC, Arrays.asList(AVC), 1280, 720)) {
            phone.refuse.add((p.software ? SW_AVC : HW_AVC) + " " + p);
        }
        try {
            phone.ladder().start(Sender.ladder(AVC, Arrays.asList(AVC), 1280, 720));
            fail("no encoder took any format");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().startsWith("no encoder took any format:"));
            assertTrue(e.getMessage(), e.getMessage().contains("video/avc 1280x720 in software on c2.android.avc.encoder"));
        }
    }

    @Test
    public void theTestSwitchBreaksTheEncoderAfterSoManyFrames() {
        assertEquals(300, EncoderLadder.failAfter("fail-after:300"));
        assertEquals(-1, EncoderLadder.failAfter(""));
        assertEquals(-1, EncoderLadder.failAfter("fail-after:x"));
        assertEquals(-1, EncoderLadder.failAfter("something else"));
    }

    private static void assertSame(Object a, Object b) {
        org.junit.Assert.assertSame(a, b);
    }
}
