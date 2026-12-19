// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Photos as stills over a mirroring session on a fake AirPlay TV without PUT /photo. */
public class AirPlayStillsTest {
    @After
    public void restore() {
        AirPlayStills.coder = null;
        AirPlayStills.againMs = 10_000;
    }

    private static List<byte[]> frames(FakeMirrorTv tv) {
        List<byte[]> out = new ArrayList<>();
        synchronized (tv.packets) {
            for (Object[] p : tv.packets) if ((Integer) p[0] == 0) out.add((byte[]) p[2]);
        }
        return out;
    }

    @Test
    public void aPhotoGoesAsTwoIdrsTakingTurnsAgainOnAKeyFrameRequestAndInTime() throws Exception {
        List<String> sizes = new ArrayList<>();
        AirPlayStills.coder = (jpeg, w, h) -> {
            sizes.add(w + "x" + h);
            return AirPlayStill.pcmIdr(AirPlayStill.I420.filled(64, 64, 80, 128, 128), 0);
        };
        AirPlayStills.againMs = 400;
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            OtherTv t = tv.tv();
            assertTrue("a TV that mirrors takes photos as stills", t.can().contains("photo"));
            AirPlayStills s = new AirPlayStills(t, null);
            s.show(new byte[] {(byte) 0xff, (byte) 0xd8});
            assertEquals("1920x1080", sizes.get(0));
            assertTrue(tv.packets(1 + AirPlayStills.BURST, 3000));
            assertNull(tv.openFailure);
            List<byte[]> f = frames(tv);
            assertEquals(AirPlayStills.BURST, f.size());
            assertFalse("two IDRs in a row never share an id", Arrays.equals(f.get(0), f.get(1)));
            assertTrue(Arrays.equals(f.get(0), f.get(2)));
            assertTrue("no sound for photos", tv.soundRaw.isEmpty());
            tv.forceKeyFrame();
            long until = System.currentTimeMillis() + 3000;
            while (frames(tv).size() < AirPlayStills.BURST + 2 && System.currentTimeMillis() < until) Thread.sleep(20);
            assertTrue("again on the request, and once more in time", frames(tv).size() >= AirPlayStills.BURST + 2);
            s.close();
            assertTrue(tv.saw("TEARDOWN", 3000));
        }
    }

    @Test
    public void withoutAnEncoderNoStills() throws Exception {
        try (FakeMirrorTv tv = new FakeMirrorTv(false)) {
            assertFalse(tv.tv().can().contains("photo"));
        }
    }
}
