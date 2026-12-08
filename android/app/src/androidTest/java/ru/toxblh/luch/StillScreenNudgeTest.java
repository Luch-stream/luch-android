// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What Sender's EncoderStall counts on, on this device: a virtual display drawing into the encoder's input, still,
 * makes the encoder go quiet after a few repeats; given its surface again it draws a frame, a key frame when one was
 * asked for. A private display of the app's own: no screen capture, no permission. On the emulator (Android 16):
 * 11 frames (the first and ten repeats), then quiet; a key frame some 60 ms after the nudge.
 */
@RunWith(AndroidJUnit4.class)
public class StillScreenNudgeTest {
    private static final String TAG = "StillScreenNudgeTest";

    @Test
    public void aStillDisplayGoesQuietAndANudgeBringsAKeyFrame() throws Exception {
        Context c = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String name = Sender.encoderFor("video/avc");
        assertNotNull("an H.264 encoder", name);
        // without the low-latency keys, which the emulator's software encoder refuses (the ladder's next rung)
        MediaCodec e = Sender.makeEncoder(name, "video/avc", 640, 360, 60, false, false);
        Surface input = e.createInputSurface();
        e.start();
        DisplayManager dm = (DisplayManager) c.getSystemService(Context.DISPLAY_SERVICE);
        VirtualDisplay vd = dm.createVirtualDisplay("luch-nudge-test", 640, 360, 160, input,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY);
        // Something on it, drawn once and then still, as a phone's screen with nothing moving.
        android.app.Presentation[] shown = new android.app.Presentation[1];
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            shown[0] = new android.app.Presentation(c, vd.getDisplay());
            android.view.View v = new android.view.View(shown[0].getContext());
            v.setBackgroundColor(0xff3366cc);
            shown[0].setContentView(v);
            shown[0].show();
        });
        AtomicInteger out = new AtomicInteger(), keys = new AtomicInteger();
        AtomicLong last = new AtomicLong(SystemClock.elapsedRealtime());
        Thread drain = new Thread(() -> {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!Thread.currentThread().isInterrupted()) {
                int i;
                try {
                    i = e.dequeueOutputBuffer(info, 50_000);
                } catch (IllegalStateException stopped) {
                    return;
                }
                if (i < 0) continue;
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    out.incrementAndGet();
                    if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) keys.incrementAndGet();
                    last.set(SystemClock.elapsedRealtime());
                }
                e.releaseOutputBuffer(i, false);
            }
        }, "nudge-drain");
        drain.start();
        try {
            // Still: frames at first (the display's first picture and its repeats), then none.
            long until = SystemClock.elapsedRealtime() + 15_000;
            while (SystemClock.elapsedRealtime() < until
                    && (out.get() == 0 || SystemClock.elapsedRealtime() - last.get() < 3000)) {
                SystemClock.sleep(100);
            }
            int still = out.get();
            Log.i(TAG, "still screen: " + still + " frames, then quiet");
            assertTrue("frames at first", still > 0);
            assertTrue("quiet for 3 s with a still display", SystemClock.elapsedRealtime() - last.get() >= 3000);

            // The nudge, as Sender does it: a key frame asked for, the surface given again.
            int keysBefore = keys.get();
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            e.setParameters(b);
            // Given back at once it is no change and draws nothing (seen on Android 16): a moment without it first.
            vd.setSurface(null);
            SystemClock.sleep(Sender.NUDGE_GAP_MS);
            vd.setSurface(input);
            until = SystemClock.elapsedRealtime() + 2000;
            while (out.get() == still && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20);
            Log.i(TAG, "after the nudge: " + (out.get() - still) + " frames, " + (keys.get() - keysBefore) + " key");
            assertTrue("the nudge brought a frame", out.get() > still);
            assertTrue("a key frame", keys.get() > keysBefore);
        } finally {
            drain.interrupt();
            drain.join(1000);
            InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> shown[0].dismiss());
            vd.release();
            e.stop();
            e.release();
            input.release();
        }
    }
}
