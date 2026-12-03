// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.content.Context;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * The sound's quality, measured: a 997 Hz sine through a sound-only session, over a path that loses, delays and
 * reorders packets from a sender whose clock drifts, with the receiver's tap on (AudioTap). The test only plays it and
 * logs the session's counters; tools/audio_check.py counts the clicks in the tap afterwards. Not part of the usual run:
 * it is skipped unless asked for with {@code -Pandroid.testInstrumentationRunnerArguments.audioSeconds=600}.
 *
 * <p>Other arguments: {@code audioFormat} pcm (default) or opus (5 ms packets of libopus from
 * {@code /data/local/tmp/luch-sine.opus}, made by {@code tools/audio_check.py opus}), {@code driftPpm} (200),
 * {@code lossPct} (1), {@code delayMs} (5), {@code jitterMs} (10), {@code seed}, {@code red} (1: copies of earlier frames
 * in each packet, AudioRed), {@code quantile} (of lateness for D; default ArrivalSchedule.QUANTILE), {@code lateMode} (0 worst of the
 * last 0.5 s, 1 a late packet held 60 s, 2 the quantile alone; ArrivalSchedule). The media volume is turned to zero for the
 * run (the track still plays and is timed) and put back after.
 */
@RunWith(AndroidJUnit4.class)
public class AudioQualityTest {
    private Context context;
    private TestSender sender;
    private AudioManager am;
    private int volume = -1;

    @Before
    public void setUp() throws Exception {
        assumeTrue("not asked for", arg("audioSeconds", 0) > 0);
        context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        volume = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
        LuchService.start(context);
        sender = TestSender.connect(10_000);
        File tap = new File(context.getFilesDir(), AudioTap.FILE);
        if (tap.exists()) assertTrue(tap.delete());
        File q = new File(context.getFilesDir(), "audio_quantile");
        if (arg("quantile", 0) > 0 || arg("lateMode", -1) >= 0) {
            String v = arg("quantile", 0) + (arg("lateMode", -1) >= 0 ? " " + (int) arg("lateMode", -1) : "");
            try (java.io.FileOutputStream o = new java.io.FileOutputStream(q)) {
                o.write(v.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            }
        } else if (q.exists()) {
            assertTrue(q.delete());
        }
        assertTrue(new File(context.getFilesDir(), AudioTap.FLAG).createNewFile()
                || new File(context.getFilesDir(), AudioTap.FLAG).exists());
    }

    @After
    public void tearDown() {
        if (context == null) return;
        new File(context.getFilesDir(), AudioTap.FLAG).delete();
        new File(context.getFilesDir(), "audio_quantile").delete();
        if (sender != null) sender.close();
        long until = SystemClock.uptimeMillis() + 5_000;
        while (MirrorSession.current != null && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
        if (volume >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0);
    }

    private static double arg(String name, double def) {
        Bundle b = androidx.test.platform.app.InstrumentationRegistry.getArguments();
        String v = b.getString(name);
        return v == null ? def : Double.parseDouble(v);
    }

    private static String arg(String name, String def) {
        String v = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString(name);
        return v == null ? def : v;
    }

    @Test
    public void aSineOverALossyDriftingPathIsPlayedAndTapped() throws Exception {
        double seconds = arg("audioSeconds", 0);
        boolean opus = "opus".equals(arg("audioFormat", "pcm"));
        TestSender.Path path = new TestSender.Path();
        path.driftPpm = arg("driftPpm", 200);
        path.loss = arg("lossPct", 1) / 100;
        path.delayMs = arg("delayMs", 5);
        path.jitterMs = arg("jitterMs", 10);
        path.seed = (long) arg("seed", 1);
        path.red = arg("red", 0) > 0;
        List<byte[]> frames = opus ? opusFrames(seconds) : pcmFrames(seconds);
        sender.mode = "audio";
        sender.hello("mirror");
        JSONObject audio = new JSONObject().put("codec", opus ? "audio/opus" : "audio/pcm").put("rate", 48000)
                .put("channels", 2).put("frame_ms", 5);
        JSONObject ready = sender.start(audio);
        long started = SystemClock.uptimeMillis();
        Thread t = sender.streamPackets(ready.getInt("audio_port"), frames, opus, 5000, path);
        // A ping every 5 s, as a sender does: the receiver drops a control connection quiet for 30 s.
        long until = SystemClock.uptimeMillis() + (long) (seconds * 1000) + 30_000;
        for (int i = 0; t.isAlive() && SystemClock.uptimeMillis() < until; i++) {
            sender.send(new JSONObject().put("t", "ping").put("n", i));
            t.join(5_000);
        }
        MirrorSession s = MirrorSession.current;
        assertNotNull("the session ended by itself", s);
        String stats = s.audioStats().toString();
        String line = String.format(java.util.Locale.US, "{\"format\":\"%s\",\"seconds\":%.0f,\"drift_ppm\":%.0f,"
                        + "\"loss\":%.3f,\"delay_ms\":%.1f,\"jitter_ms\":%.1f,\"red\":%b,\"sent\":%d,\"lost_on_path\":%d,"
                        + "\"wall_s\":%.1f,\"receiver\":%s}", opus ? "opus" : "pcm", seconds, path.driftPpm, path.loss,
                path.delayMs, path.jitterMs, path.red, sender.packetsSent, sender.packetsLost,
                (SystemClock.uptimeMillis() - started) / 1000.0, stats);
        Log.i("LuchAudioQuality", line);
        System.out.println("LuchAudioQuality " + line);
        Bundle results = new Bundle();
        results.putString("audio_quality", line);
        InstrumentationRegistry.getInstrumentation().sendStatus(0, results);
        assertTrue("almost nothing reached the track: " + line, s.audioChunks() > seconds * 100);
    }

    /** The sine, 5 ms at a time, as raw PCM: a quarter of full scale (−12 dBFS), both channels alike. */
    private static List<byte[]> pcmFrames(double seconds) {
        List<byte[]> out = new ArrayList<>();
        long n = 0;
        for (int f = 0; f < seconds * 200; f++) {
            ByteBuffer b = ByteBuffer.allocate(960).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < 240; i++, n++) {
                short v = (short) Math.round(0.25 * 32767 * Math.sin(2 * Math.PI * 997 * n / 48000.0));
                b.putShort(v).putShort(v);
            }
            out.add(b.array());
        }
        return out;
    }

    /** The OpusHead and the 5 ms packets of the sine that tools/audio_check.py made, as many as {@code seconds} needs. */
    private static List<byte[]> opusFrames(double seconds) throws Exception {
        File f = new File("/data/local/tmp/luch-sine.opus");
        assumeTrue("no " + f + ": tools/audio_check.py opus, then adb push", f.canRead());
        List<byte[]> out = new ArrayList<>();
        try (DataInputStream in = new DataInputStream(new java.io.BufferedInputStream(new FileInputStream(f)))) {
            int count = in.readInt();
            for (int i = 0; i < count && out.size() < seconds * 200 + 1; i++) {
                byte[] p = new byte[in.readUnsignedShort()];
                in.readFully(p);
                out.add(p);
            }
        }
        assumeTrue("the file holds only " + (out.size() - 1) / 200 + " s", out.size() >= seconds * 200);
        return out;
    }
}
