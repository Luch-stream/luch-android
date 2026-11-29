// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Surface;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;

/**
 * Mirroring in AV1 (PROTOCOL.md 4, video): the bench clip as a sender sends it, and this device's own encoder as the
 * phone's sender uses it, its frames through the receiver over localhost, a lost frame answered with a key frame.
 * On an emulator the codecs are software ones; on a phone with AV1 in hardware (a Pixel 10) both ends are hardware.
 * Skipped without an AV1 decoder (the encoder's test also without an encoder): Android before 10 has neither.
 * Presses no sleep key: safe to run alone on a phone (with -PluchDev beside a release).
 */
@RunWith(AndroidJUnit4.class)
public class Av1MirrorTest {
    private static final String TAG = "Av1MirrorTest";
    private Instrumentation instrumentation;
    private Context context;
    private TestSender sender;

    @Before
    public void setUp() throws Exception {
        instrumentation = InstrumentationRegistry.getInstrumentation();
        context = instrumentation.getTargetContext();
        // Android's own AV1 decoder came with Android 10; a TV may have one in hardware before that, or none at all.
        assumeTrue("no AV1 decoder on this device", anyCodec(Av1.MIME, false) != null);
        shell("appops set " + context.getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        wake();
        LuchService.start(context);
        sender = TestSender.connect(10_000);
        sender.hello("mirror");
        waitFor(() -> Bench.cached(context) != null && !Bench.running(), 60_000, "decoder bench did not finish");
    }

    @After
    public void tearDown() throws Exception {
        if (sender != null) {
            sender.close();
            // a phone's dev receiver keeps its pairings: the test's own goes again
            ControlServer.gate(context).forget(Pairing.hex(sender.ownFp));
        }
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MirrorSession.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        shell("input keyevent KEYCODE_HOME");
    }

    @Test
    public void theBenchClipInAv1IsShown() throws Exception {
        JSONObject bench = Bench.cached(context);
        android.util.Log.i(TAG, "bench: " + bench);
        int port = sender.startCodec(Av1.MIME, null).getInt("video_port");
        sender.stream(port, 4_000);
        JSONObject stats = null;
        for (JSONObject m : sender.drain()) {
            String t = m.getString("t");
            if ("error".equals(t) || "stop".equals(t)) fail("receiver gave up: " + m);
            if ("stats".equals(t) && m.optInt("fps") > 0) stats = m;
        }
        assertNotNull("no frames shown", stats);
        android.util.Log.i(TAG, "clip stats: " + stats);
        assertTrue("decoded by " + stats.optString("decoder"), stats.optString("decoder").toLowerCase(java.util.Locale.ROOT).contains("av1"));
    }

    /**
     * The phone's encoder as {@link Sender} sets it up, into the receiver here; a frame left out on purpose is a loss,
     * the receiver asks for a key frame, the encoder makes one with the sequence header, and the picture goes on.
     */
    @Test
    public void theEncodersFramesAreShownAndALossIsAnsweredWithAKeyFrame() throws Exception {
        String name = Sender.encoderFor(Av1.MIME);
        boolean hardware = name != null;
        if (name == null) name = anyCodec(Av1.MIME, true);   // an emulator: Android's own, in software
        assumeTrue("no AV1 encoder on this device", name != null);
        int w = hardware ? 1920 : 640, h = hardware ? 1080 : 360;
        sender.width = w;
        sender.height = h;
        int port = sender.startCodec(Av1.MIME, null).getInt("video_port");

        MediaCodec enc = Sender.makeEncoder(name, Av1.MIME, w, h, 30);
        Surface input = enc.createInputSurface();
        enc.start();
        boolean[] drawing = {true};
        Thread painter = new Thread(() -> paint(input, w, h, hardware, drawing), "test-painter");
        painter.start();

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] config = null;
        int sent = 0, keys = 0, keysAfterAsk = 0, natively = 0;
        boolean dropped = false, askedAfterDrop = false;
        JSONObject lastStats = null;
        long start = SystemClock.uptimeMillis(), dropAt = start + 3_000, end = start + 9_000;
        StringBuilder shape = new StringBuilder();
        try {
            while (SystemClock.uptimeMillis() < end) {
                for (JSONObject m : sender.drain()) {
                    String t = m.getString("t");
                    if ("error".equals(t) || "stop".equals(t)) fail("receiver gave up: " + m);
                    if ("stats".equals(t)) {
                        lastStats = m;
                        android.util.Log.i(TAG, "stats " + m.optInt("fps") + " fps, lost " + m.optInt("lost")
                                + ", decode " + m.optDouble("decode_ms") + " ms");
                    }
                    if ("keyframe".equals(t)) {
                        if (dropped) askedAfterDrop = true;
                        Bundle b = new Bundle();
                        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        enc.setParameters(b);
                    }
                }
                int i = enc.dequeueOutputBuffer(info, 20_000);
                if (i < 0) continue;
                ByteBuffer buf = enc.getOutputBuffer(i);
                byte[] data = new byte[info.size];
                buf.position(info.offset);
                buf.get(data, 0, info.size);
                int flags = info.flags;
                enc.releaseOutputBuffer(i, false);
                if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    config = data;
                    android.util.Log.i(TAG, name + " config: " + hex(data, 16) + " (" + data.length + " bytes)");
                    continue;
                }
                boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (key && Av1.has(data, Av1.SEQUENCE_HEADER)) natively++;
                if (sent < 4 || key) shape.append(key ? "K" : "-").append(obuTypes(data)).append(' ');
                data = Sender.accessUnit(Av1.MIME, data, key, config);
                if (key) {
                    assertTrue("a key frame without the sequence header", Av1.has(data, Av1.SEQUENCE_HEADER));
                    keys++;
                    if (askedAfterDrop) keysAfterAsk++;
                }
                if (!dropped && !key && SystemClock.uptimeMillis() > dropAt) {
                    dropped = true;   // this one never goes: the receiver sees a gap
                    sender.skipUnit();
                    sent++;
                    continue;
                }
                sender.sendUnit(port, data, key);
                sent++;
            }
        } finally {
            drawing[0] = false;
            painter.join(1000);
            try {
                enc.stop();
            } catch (RuntimeException ignored) {
            }
            enc.release();
            input.release();
        }
        android.util.Log.i(TAG, name + (hardware ? " (hardware)" : " (software)") + " " + w + "x" + h + ": " + sent
                + " frames, " + keys + " key (" + natively + " with the sequence header of its own), OBUs: " + shape
                + "; stats " + lastStats);
        assertTrue("a frame was left out", dropped);
        assertTrue("the receiver did not ask for a key frame after the loss", askedAfterDrop);
        assertTrue("no key frame after the receiver asked", keysAfterAsk > 0);
        assertNotNull("no stats", lastStats);
        assertTrue("the loss was not counted: " + lastStats, lastStats.optInt("lost") > 0);
        assertTrue("no picture after the key frame: " + lastStats, lastStats.optInt("fps") > 0);
        assertTrue("decoded by " + lastStats.optString("decoder"), lastStats.optString("decoder").toLowerCase(java.util.Locale.ROOT).contains("av1"));
    }

    /**
     * A moving bar and a changing colour, 30 times a second: an encoder makes a frame of each. A software encoder's
     * surface is drawn on in software: the XGIMI's Mali ran out of buffers (EGL_BAD_ALLOC, the process aborted) drawing
     * on it with the GPU.
     */
    private static void paint(Surface s, int w, int h, boolean gpu, boolean[] on) {
        Paint p = new Paint();
        p.setColor(Color.WHITE);
        for (int n = 0; on[0]; n++) {
            try {
                Canvas c = gpu ? s.lockHardwareCanvas() : s.lockCanvas(null);
                c.drawColor(Color.rgb(n * 3 % 256, 80, 160));
                float x = (n * 12) % w;
                c.drawRect(x, h / 3f, x + w / 10f, 2 * h / 3f, p);
                s.unlockCanvasAndPost(c);
            } catch (RuntimeException e) {
                return;   // the encoder is gone
            }
            SystemClock.sleep(33);
        }
    }

    /** Any encoder (or decoder) of {@code mime}, software ones too; null when there is none. */
    private static String anyCodec(String mime, boolean encoder) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder() != encoder) continue;
            for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return info.getName();
        }
        return null;
    }

    private static String obuTypes(byte[] b) {
        StringBuilder s = new StringBuilder("[");
        for (int p = 0; p < b.length; ) {
            int q = Av1.next(b, p, b.length);
            if (q < 0) return s.append("?]").toString();
            if (s.length() > 1) s.append(',');
            s.append(Av1.type(b[p]));
            p = q;
        }
        return s.append(']').toString();
    }

    private static String hex(byte[] b, int max) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < Math.min(max, b.length); i++) s.append(String.format("%02x", b[i] & 0xff));
        return s.toString();
    }

    // ---- helpers, as MirrorStartTest's ----------------------------------------------------------------------

    private void wake() throws IOException {
        PowerManager pm = Compat.service(context, PowerManager.class);
        shell("input keyevent KEYCODE_WAKEUP");
        waitFor(pm::isInteractive, 5_000, "screen did not wake up");
        shell("wm dismiss-keyguard");
    }

    private interface Check {
        boolean ok() throws Exception;
    }

    private static void waitFor(Check c, long ms, String what) {
        long until = SystemClock.uptimeMillis() + ms;
        try {
            while (!c.ok()) {
                if (SystemClock.uptimeMillis() > until) fail(what);
                SystemClock.sleep(50);
            }
        } catch (Exception e) {
            throw new AssertionError(what, e);
        }
    }

    private void shell(String cmd) throws IOException {
        ParcelFileDescriptor pfd = instrumentation.getUiAutomation().executeShellCommand(cmd);
        try (InputStream in = new FileInputStream(pfd.getFileDescriptor())) {
            byte[] b = new byte[1024];
            while (in.read(b) >= 0) {
                // wait for the command to finish
            }
        }
        pfd.close();
    }
}
