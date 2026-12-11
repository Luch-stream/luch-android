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

import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.MediaExtractorCompat;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.json.JSONArray;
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

    /** tv() that shows picture subtitles beside a film (a Luch receiver's sub_types). */
    private static JSONObject luchTv() throws Exception {
        return tv().put("sub_types", new JSONArray().put("application/pgs").put("application/vobsub")
                .put("application/dvbsubs"));
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    /** luchd's clip-subs.mkv: SubRip "English", ASS in Russian, a PGS box "Signs" marked default and forced. */
    @Test
    public void subtitleTracksAreReadWithTheirNamesAndMarks() throws Exception {
        ConvertJob.Probed p = probe("clip-subs.mkv");
        assertEquals(3, p.probe.s.size());
        Convert.SubTrack srt = p.probe.s.get(0), ass = p.probe.s.get(1), pgs = p.probe.s.get(2);
        assertEquals(Arrays.asList("application/x-subrip", "text/x-ssa", "application/pgs"),
                Arrays.asList(srt.codec, ass.codec, pgs.codec));
        assertEquals(Arrays.asList("eng", "rus", "eng"), Arrays.asList(srt.lang, ass.lang, pgs.lang));
        assertEquals(Arrays.asList("English", "", "Signs"), Arrays.asList(srt.title, ass.title, pgs.title));
        assertTrue(pgs.isDefault && pgs.forced && !srt.forced && !ass.isDefault);
    }

    @Test
    public void textSubtitlesAreRenditionsAndPicturesGoBesideToALuchTv() throws Exception {
        ConvertJob.Probed p = probe("clip-subs.mkv");
        try (ConvertJob job = ConvertJob.prepare(target(), p, luchTv(), null, 0)) {
            assertNotNull(job);
            assertEquals(Convert.Way.REMUX, job.plan.way);
            assertEquals(Arrays.asList(0, 1), job.plan.subs);
            assertEquals(Arrays.asList(2), job.plan.pics);
            assertEquals(-1, job.plan.burn);
            assertEquals("subs.m3u8", job.entry());
            String master = text(job.serve("subs.m3u8"));
            Log.i(TAG, master);
            assertTrue(master, master.contains("#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\",NAME=\"English\",LANGUAGE=\"eng\","
                    + "DEFAULT=NO,AUTOSELECT=YES,URI=\"s0/index.m3u8\"\n#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID=\"s\","
                    + "NAME=\"rus\",LANGUAGE=\"rus\",DEFAULT=NO,AUTOSELECT=YES,URI=\"s1/index.m3u8\"\n"));
            assertTrue(master, master.endsWith(",SUBTITLES=\"s\"\nindex.m3u8\n"));
            assertEquals(master, text(job.serve("master.m3u8")));
            assertEquals(Convert.subsPlaylist(p.probe.dur), text(job.serve("s1/index.m3u8")));
            String en = text(job.serve("s0/0.vtt")), ru = text(job.serve("s1/0.vtt"));
            Log.i(TAG, en + ru);
            assertTrue(en, en.startsWith("WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:0,LOCAL:00:00:00.000\n\n00:00:01.000 --> "
                    + "00:00:03.000\nHello <i>world</i> &amp; friends\n\n"));
            assertTrue(en, en.contains("00:00:05.500 --> 00:00:06.250\nTwo lines,\nthe second\n"));
            assertTrue(ru, ru.contains("00:00:02.000 --> 00:00:04.000\n"));
            assertTrue(ru, ru.contains("Привет, мир\nвторая строка"));
            for (String none : new String[]{"s2/index.m3u8", "s01/0.vtt", "s0/1.vtt", "p0.mks", "p02.mks"}) {
                try {
                    job.serve(none);
                    throw new AssertionError(none + " is served");
                } catch (ShareServer.NotYet e) {
                    throw new AssertionError(none + ": " + e);
                } catch (java.io.IOException expected) {
                    // no such file
                }
            }
            // the PGS track beside, as media's subs names it, its packets as they were
            JSONArray subs = job.picSubs("http://x/");
            assertEquals(1, subs.length());
            JSONObject e = subs.getJSONObject(0);
            assertEquals(Arrays.asList("p2", "http://x/p2.mks", "application/pgs", "eng", "Signs", true, true),
                    Arrays.asList(e.get("id"), e.get("url"), e.get("mime"), e.get("lang"), e.get("label"), e.get("default"),
                            e.get("forced")));
            assertEquals(7, e.length());
            File mks = new File(new File(target().getExternalFilesDir(null), "convert-out/clip-subs"), "p2.mks");
            //noinspection ResultOfMethodCallIgnored
            mks.getParentFile().mkdirs();
            try (OutputStream o = new FileOutputStream(mks)) {
                o.write(job.serve("p2.mks"));
            }
            assertEquals(Arrays.asList(1_000_000L, 3_000_000L), rawTimes(mks, 0));
            // its marks and language as the film's (a file of subtitles alone: no picture or sound to probe)
            MediaExtractorCompat ex = new MediaExtractorCompat(target());
            ex.setDataSource(Uri.fromFile(mks), 0);
            try {
                MediaFormat f = ex.getTrackFormat(0);
                assertEquals(1, f.getInteger(MediaFormat.KEY_IS_FORCED_SUBTITLE));
                assertEquals(1, f.getInteger(MediaFormat.KEY_IS_DEFAULT));
                assertEquals("eng", ConvertJob.iso3(f.getString(MediaFormat.KEY_LANGUAGE)));
                assertEquals("application/pgs", f.getString(MediaFormat.KEY_CODECS_STRING));
            } finally {
                ex.release();
            }
        }
    }

    /** The times of track {@code t}'s packets as the demuxer reads them unparsed. */
    private static List<Long> rawTimes(File f, int t) throws Exception {
        MediaExtractorCompat ex = new MediaExtractorCompat(new DefaultExtractorsFactory().setTextTrackTranscodingEnabled(false),
                new DefaultDataSource.Factory(target()));
        ex.setDataSource(Uri.fromFile(f), 0);
        List<Long> out = new ArrayList<>();
        try {
            assertEquals("application/pgs", ex.getTrackFormat(t).getString(MediaFormat.KEY_MIME));
            ex.selectTrack(t);
            while (ex.getSampleTime() >= 0) {
                out.add(ex.getSampleTime());
                ex.advance();
            }
        } finally {
            ex.release();
        }
        return out;
    }

    /**
     * The mean luma of the box where the PGS track's sign shows (the lower middle of the frame) in the first frame at or
     * after {@code us}, decoded by MediaCodec.
     */
    private static int lumaInTheBox(File f, long us) throws Exception {
        MediaExtractorCompat ex = new MediaExtractorCompat(target());
        ex.setDataSource(Uri.fromFile(f), 0);
        int t = 0;
        while (!ex.getTrackFormat(t).getString(MediaFormat.KEY_MIME).startsWith("video/")) t++;
        MediaFormat fmt = ex.getTrackFormat(t);
        ex.selectTrack(t);
        MediaCodec c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
        c.configure(fmt, null, null, 0);
        c.start();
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
                if (o < 0) continue;
                if (info.size > 0 && info.presentationTimeUs >= us) {
                    android.media.Image img = c.getOutputImage(o);
                    assertNotNull(img);
                    android.media.Image.Plane y = img.getPlanes()[0];
                    ByteBuffer b = y.getBuffer();
                    int w = img.getWidth(), h = img.getHeight();
                    long sum = 0, n = 0;
                    for (int row = h * 153 / 180; row < h * 163 / 180; row++) {
                        for (int x = w * 135 / 320; x < w * 185 / 320; x++) {
                            sum += b.get(row * y.getRowStride() + x * y.getPixelStride()) & 0xff;
                            n++;
                        }
                    }
                    img.close();
                    c.releaseOutputBuffer(o, false);
                    return (int) (sum / n);
                }
                c.releaseOutputBuffer(o, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } finally {
            c.stop();
            c.release();
            ex.release();
        }
        throw new AssertionError("no frame at " + us);
    }

    @Test
    public void aForcedPictureTrackIsBurntInForATvThatShowsNone() throws Exception {
        ConvertJob.Probed p = probe("clip-subs.mkv");
        try (ConvertJob burnt = ConvertJob.prepare(target(), p, tv(), null, 0)) {
            assertNotNull(burnt);
            assertEquals(Convert.Way.VIDEO, burnt.plan.way);
            assertEquals(2, burnt.plan.burn);
            assertTrue(burnt.plan.why.toString(), burnt.plan.why.contains("subtitles application/pgs burnt in (the picture re-encoded)"));
            assertTrue(burnt.plan.pics.isEmpty());
            File withSign = whole(burnt, "clip-subs-burnt", "whole.mp4");
            try (ConvertJob plain = ConvertJob.start(target(), p, burnt.plan.withoutBurn(), tv(), ConvertJob.tools())) {
                plain.open(0);
                File without = whole(plain, "clip-subs-plain", "whole.mp4");
                int at2 = lumaInTheBox(withSign, 2_000_000), plain2 = lumaInTheBox(without, 2_000_000);
                int at5 = lumaInTheBox(withSign, 5_000_000), plain5 = lumaInTheBox(without, 5_000_000);
                Log.i(TAG, "luma in the box: burnt " + at2 + " at 2 s, " + at5 + " at 5 s; plain " + plain2 + ", " + plain5);
                // the PGS box is white (Y 235, SDR white, as luchd blends it), where the picture is blue and magenta
                assertTrue("the sign is in the picture at 2 s: " + at2 + " vs " + plain2, at2 >= 225 && plain2 < 150);
                assertTrue("and gone at 5 s: " + at5 + " vs " + plain5, Math.abs(at5 - plain5) < 8);
            }
        }
    }
}
