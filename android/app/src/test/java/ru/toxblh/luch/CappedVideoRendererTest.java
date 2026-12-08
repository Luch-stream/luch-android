// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import androidx.media3.common.Format;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The player's decoders for a format, as the renderer hands them on: the criteria's pick first. */
public class CappedVideoRendererTest {
    @Test
    public void theRendererHandsOnTheDecodersInTheCriteriasOrder() {
        List<PlayCaps.Decoder> d = new ArrayList<>();
        d.add(new PlayCapsTest.Fake("hw.vp9", PlayCapsTest.VP9, true, 3840, 2160, 60));
        d.add(new PlayCapsTest.Fake("c2.android.vp9.decoder", PlayCapsTest.VP9, false, 3840, 2160, 30));
        PlayCaps.Learned l = new PlayCaps.Learned("fp");
        l.learn(PlayCapsTest.VP9, "hw.vp9", 3840, 2160, 30, PlayFacts.Outcome.DROPS);
        PlayCaps caps = PlayCaps.of(d, l);
        Format uhd = new Format.Builder().setSampleMimeType(PlayCapsTest.VP9).setWidth(3840).setHeight(2160)
                .setFrameRate(30).build();
        List<String> infos = Arrays.asList("hw.vp9", "c2.android.vp9.decoder");
        assertEquals(Arrays.asList("c2.android.vp9.decoder", "hw.vp9"),
                CappedVideoRenderer.ordered(caps, uhd, infos, s -> s));
        Format hd = uhd.buildUpon().setWidth(1920).setHeight(1080).build();
        assertEquals(infos, CappedVideoRenderer.ordered(caps, hd, infos, s -> s));
    }
}
