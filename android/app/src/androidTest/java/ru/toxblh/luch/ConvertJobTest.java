// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.Uri;
import android.util.Log;

import androidx.media3.exoplayer.MediaExtractorCompat;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@link ConvertJob} on a device (PROTOCOL.md 4b): real files converted by the phone's own demuxers and codecs into an
 * HLS playlist of fMP4 pieces, which are then read back by Media3's own fMP4 demuxer and decoded by MediaCodec. The
 * pieces are left in the app's external files folder (convert-out/) to be checked by ffprobe on a computer. Silent.
 */
@RunWith(AndroidJUnit4.class)
public class ConvertJobTest {
    private static final String TAG = "ConvertJobTest";

    /** A TV that plays H.264 to 1080p and AAC and MP3, from MP4 and HLS only. */
    private static JSONObject tv() throws Exception {
        return new JSONObject("{\"media_types\":[\"video/mp4\",\"application/vnd.apple.mpegurl\"],"
                + "\"hw\":{\"display\":{\"output\":\"1920x1080@60\"},\"play\":{\"v\":1,"
                + "\"video\":{\"video/avc\":{\"fps\":{\"1080\":60,\"720\":60,\"480\":60}}},"
                + "\"audio\":{\"audio/mp4a-latm\":{\"by\":\"decoder\"},\"audio/mpeg\":{\"by\":\"decoder\"}}}}}");
    }

    private static Context target() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext();
    }

    private static File asset(String name) throws Exception {
        File f = new File(target().getCacheDir(), name);
        try (InputStream in = InstrumentationRegistry.getInstrumentation().getContext().getAssets().open("convert/" + name);
             OutputStream out = new FileOutputStream(f)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
        return f;
    }

    private static ConvertJob.Probed probe(String name) throws Exception {
        File f = asset(name);
        String ext = name.substring(name.lastIndexOf('.') + 1);
        String mime = ext.equals("webm") ? "video/webm" : ext.equals("mkv") ? "video/x-matroska" : "video/x-msvideo";
        return ConvertJob.probe(target(), Uri.fromFile(f), ConvertJob.container(mime, name), f.length());
    }

    /** The whole conversion: init and every piece, written out as one fMP4 file; its pieces' count. */
    private static File whole(ConvertJob job, String dir, String name) throws Exception {
        File out = new File(new File(target().getExternalFilesDir(null), "convert-out/" + dir), name);
        //noinspection ResultOfMethodCallIgnored
        out.getParentFile().mkdirs();
        String prefix = dir.contains("/") ? dir.substring(dir.indexOf('/') + 1) + "/" : "";
        try (OutputStream o = new FileOutputStream(out)) {
            o.write(job.serve(prefix + "init.mp4"));
            for (int i = 0; i < job.starts.size(); i++) o.write(job.serve(prefix + i + ".m4s"));
        }
        return out;
    }

    /** Each track of an fMP4 file: its MIME type and how many samples (frames, for a picture: decoded by MediaCodec). */
    private static List<String> readBack(File f) throws Exception {
        List<String> out = new ArrayList<>();
        MediaExtractorCompat probe = new MediaExtractorCompat(target());
        probe.setDataSource(Uri.fromFile(f), 0);
        int n = probe.getTrackCount();
        probe.release();
        for (int t = 0; t < n; t++) {
            MediaExtractorCompat ex = new MediaExtractorCompat(target());
            ex.setDataSource(Uri.fromFile(f), 0);
            MediaFormat fmt = ex.getTrackFormat(t);
            ex.selectTrack(t);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            int samples = 0;
            long last = -1;
            ByteBuffer b = ByteBuffer.allocate(1 << 20);
            boolean ordered = true;
            List<Long> times = new ArrayList<>();
            while (ex.getSampleTime() >= 0) {
                if (mime.startsWith("audio/") && ex.getSampleTime() < last) ordered = false;
                last = ex.getSampleTime();
                times.add(last);
                samples++;
                ex.advance();
            }
            ex.release();
            assertTrue(mime + " goes on in time", ordered);
            String line = mime + " " + samples;
            if (mime.startsWith("video/")) line += " decoded " + decode(f, t);
            Log.i(TAG, f.getName() + ": " + line + " up to " + last / 1000 + " ms");
            out.add(line);
        }
        return out;
    }

    /** How many frames MediaCodec makes of track {@code t}. */
    private static int decode(File f, int t) throws Exception {
        MediaExtractorCompat ex = new MediaExtractorCompat(target());
        ex.setDataSource(Uri.fromFile(f), 0);
        MediaFormat fmt = ex.getTrackFormat(t);
        ex.selectTrack(t);
        MediaCodec c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
        c.configure(fmt, null, null, 0);
        c.start();
        int frames = 0;
        boolean inDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long until = System.currentTimeMillis() + 60_000;
        try {
            while (System.currentTimeMillis() < until) {
                if (!inDone) {
                    int i = c.dequeueInputBuffer(5000);
                    if (i >= 0) {
                        int size = ex.readSampleData(c.getInputBuffer(i), 0);
                        if (size < 0) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            c.queueInputBuffer(i, 0, size, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int o = c.dequeueOutputBuffer(info, 5000);
                if (o >= 0) {
                    if (info.size > 0) frames++;
                    c.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
        } finally {
            c.stop();
            c.release();
            ex.release();
        }
        return frames;
    }

    private static int count(List<String> lines, String prefix) {
        for (String l : lines) if (l.startsWith(prefix)) return Integer.parseInt(l.split(" ")[1]);
        return -1;
    }

    private static int decoded(List<String> lines) {
        for (String l : lines) if (l.contains(" decoded ")) return Integer.parseInt(l.substring(l.lastIndexOf(' ') + 1));
        return -1;
    }

    @Test
    public void vp9AndOpusAreReEncodedIntoH264AndAac() throws Exception {
        ConvertJob.Probed p = probe("vp9-opus.webm");
        assertEquals(Convert.VP9, p.probe.v.codec);
        assertEquals(320, p.probe.v.w);
        try (ConvertJob job = ConvertJob.prepare(target(), p, tv(), null, 0)) {
            assertNotNull(job);
            assertEquals(Convert.Way.VIDEO, job.plan.way);
            assertEquals(Convert.AVC, job.plan.video.codec);
            assertEquals(Arrays.asList(0.0, 4.0), job.starts);
            List<String> codecs = Convert.initCodecs(job.serve("init.mp4"));
            assertEquals(2, codecs.size());
            assertTrue(codecs.toString(), codecs.get(0).startsWith("avc1."));
            assertEquals("mp4a.40.2", codecs.get(1));
            String master = new String(job.serve("master.m3u8"), StandardCharsets.UTF_8);
            assertTrue(master, master.contains("CODECS=\"" + codecs.get(0) + ",mp4a.40.2\""));
            List<String> got = readBack(whole(job, "vp9-opus", "whole.mp4"));
            int frames = decoded(got);
            assertTrue(got.toString(), frames >= 170 && frames <= 181);
            int aac = count(got, "audio/mp4a-latm");
            assertTrue(got.toString(), aac >= 275 && aac <= 290);   // 6 s at 48 kHz in frames of 1024
        }
    }

    @Test
    public void sixChannelFlacBecomesStereoAacThePictureCopiedAtItsKeyFrames() throws Exception {
        ConvertJob.Probed p = probe("avc-flac.mkv");
        assertEquals(2, p.probe.a.size());
        assertEquals(6, p.probe.a.get(0).ch);
        try (ConvertJob job = ConvertJob.prepare(target(), p, tv(), null, 0)) {
            assertNotNull(job);
            assertEquals(Convert.Way.SOUND, job.plan.way);
            assertEquals(Arrays.asList(0.0, 4.0, 8.0), job.starts);
            List<String> got = readBack(whole(job, "avc-flac", "whole.mp4"));
            assertEquals(got.toString(), 225, decoded(got));   // 9 s at 25: every frame copied once
            int aac = count(got, "audio/mp4a-latm");
            assertTrue(got.toString(), aac >= 418 && aac <= 428);   // 9 s at 48 kHz (from 96)
            // a film of two sound tracks: the master offers each as a rendition
            String master = new String(job.serve("master.m3u8"), StandardCharsets.UTF_8);
            Log.i(TAG, master);
            assertTrue(master, master.contains("NAME=\"eng\",LANGUAGE=\"eng\",DEFAULT=YES"));
            assertTrue(master, master.contains("URI=\"a1/index.m3u8\""));
            assertTrue(master, master.contains("\nv/index.m3u8\n"));
            assertEquals(new String(job.serve("index.m3u8"), StandardCharsets.UTF_8),
                    new String(job.serve("a1/index.m3u8"), StandardCharsets.UTF_8));
            List<String> v = readBack(whole(job, "avc-flac/v", "v.mp4"));
            assertEquals(v.toString(), 1, v.size());
            List<String> a1 = readBack(whole(job, "avc-flac/a1", "a1.mp4"));
            assertEquals(a1.toString(), 1, a1.size());
        }
    }

    @Test
    public void anAviIsRemuxedItsStreamsCopied() throws Exception {
        ConvertJob.Probed p = probe("avc-mp3.avi");
        assertEquals("video/x-msvideo", p.probe.container);
        try (ConvertJob job = ConvertJob.prepare(target(), p, tv(), null, 0)) {
            assertNotNull(job);
            assertEquals(Convert.Way.REMUX, job.plan.way);
            List<String> codecs = Convert.initCodecs(job.serve("init.mp4"));
            assertEquals(codecs.toString(), "mp4a.6B", codecs.get(1));
            List<String> got = readBack(whole(job, "avc-mp3", "whole.mp4"));
            assertEquals(got.toString(), 175, decoded(got));
            assertTrue(got.toString(), count(got, "audio/mpeg") > 250);
        }
    }

    @Test
    public void anAviIsReEncodedToo() throws Exception {
        ConvertJob.Probed p = probe("avc-mp3.avi");
        try (ConvertJob job = ConvertJob.prepare(target(), p, tv(), Convert.AVC, 0)) {
            assertNotNull(job);
            assertEquals(Convert.Way.VIDEO, job.plan.way);
            List<String> got = readBack(whole(job, "avc-mp3-video", "whole.mp4"));
            assertTrue(got.toString(), decoded(got) >= 170);
        }
    }

    @Test
    public void aTvThatCannotDecodeTheH264GetsItReEncoded() throws Exception {
        ConvertJob.Probed p = probe("avc-flac.mkv");
        try (ConvertJob job = ConvertJob.prepare(target(), p, tv(), Convert.AVC, 5)) {
            assertNotNull(job);
            assertEquals(Convert.Way.VIDEO, job.plan.way);
            // the piece where the show goes on was made first
            byte[] second = job.serve("1.m4s");
            assertTrue(second.length > 1000);
        }
    }
}
