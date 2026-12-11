// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.text.style.UnderlineSpan;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.DataReader;
import androidx.media3.common.Effect;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.text.Cue;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.effect.BitmapOverlay;
import androidx.media3.effect.FrameDropEffect;
import androidx.media3.effect.OverlayEffect;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.TextureOverlay;
import androidx.media3.exoplayer.MediaExtractorCompat;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.text.CueDecoder;
import androidx.media3.extractor.text.CuesWithTiming;
import androidx.media3.transformer.Composition;
import androidx.media3.transformer.DefaultEncoderFactory;
import androidx.media3.transformer.EditedMediaItem;
import androidx.media3.transformer.EditedMediaItemSequence;
import androidx.media3.transformer.Effects;
import androidx.media3.transformer.ExportException;
import androidx.media3.transformer.ExportResult;
import androidx.media3.transformer.Transformer;
import androidx.media3.transformer.VideoEncoderSettings;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A file the TV cannot play as it is, converted as the TV asks for it (PROTOCOL.md 4b, "What the TV cannot play"):
 * {@link Convert} decides how far to go; this makes the pieces of an HLS playlist of fMP4 ({@link Fmp4}). Media3's
 * demuxers read the file (MediaExtractorCompat: MP4, Matroska, WebM, AVI, FLV, MPEG-TS and -PS, Ogg...), copied streams
 * go into the pieces as they are, a sound is decoded and encoded again by the phone's own codecs (MediaCodec: AAC
 * stereo), and a picture is re-encoded piece by piece by Media3 Transformer with the phone's encoders (hardware first,
 * H.264 on the processor), scaled, a halved rate's frames dropped, HDR kept or tone-mapped into SDR. Pieces are made on
 * a thread of their own, the one asked for first and a few ahead, as luchd's conv.rs does; {@link #serve} answers the
 * share server's requests for the playlists and pieces.
 */
// Media3's extractor and Transformer are marked unstable; this class is their only user and moves with them.
@OptIn(markerClass = UnstableApi.class)
final class ConvertJob implements Closeable {
    private static final String TAG = "LuchConvert";
    /** Pieces made ahead of the one asked for last. */
    private static final int AHEAD = 3;
    /** Pieces kept at most, and their bytes; older ones are made again if asked. */
    private static final int KEEP = 24;
    private static final long KEEP_BYTES = Math.min(192L << 20, Runtime.getRuntime().maxMemory() / 8);
    /** How long a request for a piece waits for it. */
    static final long WAIT_MS = 60_000;

    // ---- what is in a file ----

    /** A file's probe and where its tracks are for the demuxer. */
    static final class Probed {
        final Convert.Probe probe;
        final Uri uri;
        final long bytes;
        int video = -1, rotation;
        MediaFormat videoFormat;
        /** A picture whose parameter sets come in its key frames only (AVI): its first key frame, Annex B. */
        byte[] inBand;
        final List<Integer> audio = new ArrayList<>();
        final List<MediaFormat> audioFormats = new ArrayList<>();
        /** Each subtitle track of probe.s: its index for the demuxer, and its format (its configuration: csd-0). */
        final List<Integer> subs = new ArrayList<>();
        final List<MediaFormat> subFormats = new ArrayList<>();

        Probed(Convert.Probe probe, Uri uri, long bytes) {
            this.probe = probe;
            this.uri = uri;
            this.bytes = bytes;
        }
    }

    /** A container's MIME type as the protocol names it (media_types), from a share's type or a file's name. */
    static String container(String mime, String name) {
        String m = SharePlan.mimeOf(mime, name);
        switch (m) {
            case "video/avi": case "video/msvideo": case "video/x-avi": return "video/x-msvideo";
            case "video/mkv": case "video/x-mkv": return "video/x-matroska";
            case "video/x-ms-wmv": case "video/x-ms-asf": case "video/x-ms-wm": return "video/x-ms-asf";
            case "video/quicktime": return "video/quicktime";
            case "video/mpg": case "video/x-mpeg": case "video/mp2p": return "video/mpeg";
            case "audio/x-flac": return "audio/flac";
            case "audio/x-wav": case "audio/wave": return "audio/wav";
            default: return m;
        }
    }

    private static MediaExtractorCompat open(Context c, Uri uri) throws IOException {
        return open(c, uri, null);
    }

    /** {@code uri} opened by Media3's demuxers ({@code f}: through these; null: the default ones). */
    private static MediaExtractorCompat open(Context c, Uri uri, ExtractorsFactory f) throws IOException {
        MediaExtractorCompat ex = f == null ? new MediaExtractorCompat(c)
                : new MediaExtractorCompat(f, new DefaultDataSource.Factory(c));
        try {
            ex.setDataSource(uri, 0);
        } catch (IOException | RuntimeException e) {
            ex.release();
            throw new IOException("this phone cannot read the file: " + e.getMessage(), e);
        }
        return ex;
    }

    private static int intOf(MediaFormat f, String k, int otherwise) {
        if (f == null || !f.containsKey(k)) return otherwise;
        try {
            return f.getInteger(k);
        } catch (ClassCastException e) {
            try {
                return (int) f.getFloat(k);
            } catch (ClassCastException e2) {
                return otherwise;
            }
        }
    }

    private static double floatOf(MediaFormat f, String k) {
        if (f == null || !f.containsKey(k)) return 0;
        try {
            return f.getFloat(k);
        } catch (ClassCastException e) {
            try {
                return f.getInteger(k);
            } catch (ClassCastException e2) {
                return 0;
            }
        }
    }

    private static String stringOf(MediaFormat f, String k) {
        if (f == null || !f.containsKey(k)) return "";
        try {
            String s = f.getString(k);
            return s == null ? "" : s;
        } catch (ClassCastException e) {
            return "";
        }
    }

    static byte[] csd(MediaFormat f, int n) {
        ByteBuffer b = f == null ? null : f.getByteBuffer("csd-" + n);
        if (b == null) return null;
        ByteBuffer d = b.duplicate();
        d.rewind();
        byte[] out = new byte[d.remaining()];
        d.get(out);
        return out;
    }

    /**
     * What is in {@code uri}: its container ({@code container}, as {@link #container} names it), its picture (codec,
     * profile, bits, size upright, rate, HDR) and its sound tracks; {@code bytes} its length (-1 unknown).
     */
    static Probed probe(Context c, Uri uri, String container, long bytes) throws IOException {
        Map<String, String> labels = java.util.Collections.synchronizedMap(new HashMap<>());
        MediaExtractorCompat ex = open(c, uri, new Labelled(new DefaultExtractorsFactory(), labels));
        Convert.Probe p = new Convert.Probe();
        p.container = container;
        Probed out = new Probed(p, uri, bytes);
        try {
            long durUs = 0;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = stringOf(f, MediaFormat.KEY_MIME);
                if (f.containsKey(MediaFormat.KEY_DURATION)) durUs = Math.max(durUs, f.getLong(MediaFormat.KEY_DURATION));
                if (mime.startsWith("video/") && out.video < 0) {
                    out.video = i;
                    out.videoFormat = f;
                    p.v = videoTrack(f, mime);
                    out.rotation = intOf(f, "rotation-degrees", 0);
                    if (out.rotation == 90 || out.rotation == 270) {
                        int w = p.v.w;
                        p.v.w = p.v.h;
                        p.v.h = w;
                    }
                } else if (mime.startsWith("audio/")) {
                    Convert.SoundTrack s = new Convert.SoundTrack(mime, intOf(f, MediaFormat.KEY_CHANNEL_COUNT, 2));
                    s.lang = iso3(stringOf(f, MediaFormat.KEY_LANGUAGE));
                    p.a.add(s);
                    out.audio.add(i);
                    out.audioFormats.add(f);
                } else if (MimeTypes.getTrackType(mime) == C.TRACK_TYPE_TEXT) {
                    // Media3 reads a format it parses into its own cues, the format named in the codecs string
                    String codec = mime.equals(MimeTypes.APPLICATION_MEDIA3_CUES)
                            ? stringOf(f, MediaFormat.KEY_CODECS_STRING) : mime;
                    String label = f.containsKey(MediaFormat.KEY_TRACK_ID)
                            ? labels.get(String.valueOf(intOf(f, MediaFormat.KEY_TRACK_ID, -1))) : null;
                    p.s.add(new Convert.SubTrack(codec, iso3(stringOf(f, MediaFormat.KEY_LANGUAGE)),
                            label == null ? "" : label, intOf(f, MediaFormat.KEY_IS_DEFAULT, 0) != 0,
                            intOf(f, MediaFormat.KEY_IS_FORCED_SUBTITLE, 0) != 0));
                    out.subs.add(i);
                    out.subFormats.add(f);
                }
            }
            p.dur = durUs / 1e6;
        } finally {
            ex.release();
        }
        if (p.v != null && p.v.fps <= 0) p.v.fps = measuredFps(c, uri, out.video);
        if (p.v != null && csd(out.videoFormat, 0) == null && (p.v.codec.equals(Convert.AVC) || p.v.codec.equals(Convert.HEVC))) {
            byte[] key = firstKey(c, out);
            if (key != null) {
                out.inBand = Fmp4.annexB(key) ? key : null;
                if (out.inBand != null) {
                    MediaFormat f = new MediaFormat();
                    f.setString(MediaFormat.KEY_MIME, p.v.codec);
                    f.setByteBuffer("csd-0", ByteBuffer.wrap(key));
                    Convert.VideoTrack again = videoTrack(f, p.v.codec);
                    p.v.profile = again.profile;
                    p.v.bits = again.bits;
                }
            }
        }
        if (p.v == null && p.a.isEmpty()) throw new IOException("this phone finds no picture and no sound in the file");
        return out;
    }

    /**
     * A track's language in three letters (ISO 639-2), as files tag it: Media3's demuxers give two where there are
     * (ISO 639-1, "en"), which the mdhd of a piece cannot hold. "" for none or "und".
     */
    static String iso3(String lang) {
        if (lang == null || lang.isEmpty() || lang.equals("und")) return "";
        String base = lang.split("[-_]")[0].toLowerCase(Locale.ROOT);
        if (base.length() == 3) return base;
        try {
            String three = new Locale(base).getISO3Language();
            return three.length() == 3 ? three : "";
        } catch (java.util.MissingResourceException e) {
            return "";
        }
    }

    /** The first key frame of a picture, as the demuxer gives it: its parameter sets for a file that has no csd (AVI). */
    private static byte[] firstKey(Context c, Probed p) {
        MediaExtractorCompat ex = null;
        try {
            ex = open(c, p.uri);
            ex.selectTrack(p.video);
            ByteBuffer[] buf = new ByteBuffer[1];
            for (int i = 0; i < 300; i++) {
                Raw r = readRaw(ex, buf);
                if (r == null) return null;
                if (r.sync) return r.data;
            }
            return null;
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (ex != null) ex.release();
        }
    }

    private static Convert.VideoTrack videoTrack(MediaFormat f, String mime) {
        Convert.VideoTrack v = new Convert.VideoTrack();
        String codecs = stringOf(f, "codecs-string");
        v.codec = mime;
        v.w = intOf(f, MediaFormat.KEY_WIDTH, 0);
        v.h = intOf(f, MediaFormat.KEY_HEIGHT, 0);
        v.fps = floatOf(f, MediaFormat.KEY_FRAME_RATE);
        int transfer = intOf(f, MediaFormat.KEY_COLOR_TRANSFER, 0);
        if (transfer == MediaFormat.COLOR_TRANSFER_ST2084) v.hdr = "hdr10";
        else if (transfer == MediaFormat.COLOR_TRANSFER_HLG) v.hdr = "hlg";
        if (mime.equals("video/dolby-vision")) {
            // its base layer's codec; profile 5 has no HDR10 to fall back to
            String c = codecs.toLowerCase(Locale.ROOT);
            v.codec = c.startsWith("dvav") || c.startsWith("dva1") ? Convert.AVC
                    : c.startsWith("dav1") ? Convert.AV1 : Convert.HEVC;
            v.hdr = c.matches("dv[a-z0-9]{2}\\.0?5.*") ? "dv5" : "dv8";
        }
        byte[] c0 = csd(f, 0);
        switch (v.codec) {
            case Convert.AVC: {
                Object[] pb = c0 == null ? new Object[]{"", 8} : Fmp4.avcProfile(c0);
                v.profile = (String) pb[0];
                v.bits = (Integer) pb[1];
                break;
            }
            case Convert.HEVC: {
                Fmp4.HevcSps s = null;
                if (c0 != null) for (byte[] n : Fmp4.nals(c0)) if (n.length > 2 && ((n[0] >> 1) & 0x3f) == 33) s = Fmp4.hevcSps(n);
                if (s != null) {
                    v.bits = s.lumaBits;
                    v.profile = s.profile == 1 ? "main" : s.profile == 2 ? "main10" : s.profile == 4 ? "rext" : "";
                } else {
                    v.bits = codecs.contains(".2.") ? 10 : 8;
                }
                break;
            }
            case Convert.AV1:
                if (c0 != null && c0.length >= 3 && (c0[0] & 0xff) == 0x81) {
                    v.bits = (c0[2] & 0x40) != 0 ? ((c0[2] & 0x20) != 0 ? 12 : 10) : 8;
                    v.profile = v.bits > 8 ? "main10" : "main";
                }
                break;
            case Convert.VP9: {
                int profile = intOf(f, MediaFormat.KEY_PROFILE, -1);
                int n = profile == MediaCodecInfo.CodecProfileLevel.VP9Profile1 ? 1
                        : profile >= MediaCodecInfo.CodecProfileLevel.VP9Profile2 ? (profile & 0x8 | profile & 0x2000) != 0 ? 3 : 2 : 0;
                if (codecs.startsWith("vp09.") && codecs.length() >= 13) {
                    try {
                        n = Integer.parseInt(codecs.substring(5, 7));
                        v.bits = Integer.parseInt(codecs.substring(11, 13));
                    } catch (NumberFormatException ignored) {
                        // by the profile then
                    }
                }
                v.profile = String.valueOf(n);
                if (v.bits <= 0) v.bits = n >= 2 ? 10 : 8;
                break;
            }
            default:
                break;
        }
        if (v.bits <= 0) v.bits = 8;
        return v;
    }

    /** The picture's rate from its first samples' times, when the file says none (30 when they say nothing either). */
    private static double measuredFps(Context c, Uri uri, int track) {
        MediaExtractorCompat ex = null;
        try {
            ex = open(c, uri);
            ex.selectTrack(track);
            List<Long> t = new ArrayList<>();
            for (int i = 0; i < 90 && ex.getSampleTime() >= 0; i++) {
                t.add(ex.getSampleTime());
                if (!ex.advance()) break;
            }
            Collections.sort(t);
            List<Long> d = new ArrayList<>();
            for (int i = 1; i < t.size(); i++) if (t.get(i) > t.get(i - 1)) d.add(t.get(i) - t.get(i - 1));
            if (d.isEmpty()) return 30;
            Collections.sort(d);
            double fps = 1e6 / d.get(d.size() / 2);
            return Math.round(fps * 1000) / 1000.0;
        } catch (IOException | RuntimeException e) {
            return 30;
        } finally {
            if (ex != null) ex.release();
        }
    }

    // ---- the encoders here ----

    /** What this phone encodes: per video MIME type in hardware, those in 10 bits too, and whether it makes AC-3. */
    static final class Tools {
        final List<String> hw, tenBit;
        final boolean ac3;

        Tools(List<String> hw, List<String> tenBit, boolean ac3) {
            this.hw = hw;
            this.tenBit = tenBit;
            this.ac3 = ac3;
        }

        Convert.Encoders encoders() {
            return new Convert.Encoders(hw, tenBit);
        }

        Tools without(String codec, boolean onlyTenBit) {
            List<String> h = new ArrayList<>(hw), t = new ArrayList<>(tenBit);
            t.remove(codec);
            if (!onlyTenBit) h.remove(codec);
            return new Tools(h, t, ac3);
        }
    }

    private static volatile Tools tools;

    /** The phone's encoders, read once from MediaCodecList. */
    static Tools tools() {
        Tools t = tools;
        if (t != null) return t;
        List<String> hw = new ArrayList<>(), ten = new ArrayList<>();
        boolean ac3 = false;
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                for (String type : info.getSupportedTypes()) {
                    String m = type.toLowerCase(Locale.ROOT);
                    if (m.equals(Convert.AC3)) ac3 = true;
                    if (!(m.equals(Convert.AV1) || m.equals(Convert.HEVC) || m.equals(Convert.AVC))) continue;
                    if (!hardware(info)) continue;
                    if (!hw.contains(m)) hw.add(m);
                    // 10 bits: an HEVC or AV1 encoder with its Main10 profile, where Transformer keeps HDR (Android 13)
                    if (Build.VERSION.SDK_INT >= 33 && !m.equals(Convert.AVC) && !ten.contains(m)) {
                        int main10 = m.equals(Convert.HEVC) ? MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                                : MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10;
                        for (MediaCodecInfo.CodecProfileLevel pl : info.getCapabilitiesForType(type).profileLevels) {
                            if (pl.profile == main10) {
                                ten.add(m);
                                break;
                            }
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "the encoders could not be listed: " + e);
        }
        t = new Tools(hw, ten, ac3);
        Log.i(TAG, "encoders in hardware " + hw + ", 10 bits " + ten + (ac3 ? ", AC-3" : ""));
        tools = t;
        return t;
    }

    private static boolean hardware(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated() && !info.isAlias();
        String n = info.getName().toLowerCase(Locale.ROOT);
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw.") || n.endsWith(".sw"));
    }

    private static boolean hasDecoder(String mime) {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String t : info.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return true;
            }
        } catch (RuntimeException ignored) {
            // none then
        }
        return false;
    }

    // ---- the job ----

    private final Context context;
    final Probed probed;
    final Convert.Plan plan;
    /** Whether the pieces carry the picture, and which sound track (index into probe.a; -1: none). */
    private final boolean withVideo;
    private final int sound;
    /** What the sound becomes (null: copied), after what this phone can make. */
    final Convert.SoundOut soundOut;
    final List<Double> starts;
    private final double dur;
    /** The whole's subtitle tracks offered (text) and sent beside (pictures), read in one pass; null for none or a part. */
    private Subtitles subtitles;
    /** The receiver's welcome and the phone's tools: a film of several sound tracks offers each (parts). */
    private final android.util.Pair<org.json.JSONObject, Tools> alts;
    private final Map<String, ConvertJob> parts = new HashMap<>();
    private List<Convert.SoundOut> renditions;
    /** When the conversion was asked to open and when its first piece was made (the time a moved show lost). */
    long openedMs;

    private final Object lock = new Object();
    private final Map<Integer, byte[]> pieces = new HashMap<>();
    private byte[] init;
    private int asked = -1;
    private String failed;
    private volatile boolean stopped;
    private Thread worker;
    private final List<Lane> lanes = new ArrayList<>();
    private List<Fmp4.Track> tracks;
    private HandlerThread looper;

    private ConvertJob(Context context, Probed probed, Convert.Plan plan, boolean withVideo, int sound,
                       Convert.SoundOut soundOut, List<Double> starts, android.util.Pair<org.json.JSONObject, Tools> alts) {
        this.context = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        this.probed = probed;
        this.plan = plan;
        this.withVideo = withVideo && probed.probe.v != null;
        this.sound = sound;
        this.soundOut = soundOut;
        this.starts = starts;
        this.dur = probed.probe.dur;
        this.alts = alts;
    }

    /**
     * No subtitles offered nor sent beside (a TV given the media playlist alone: AirPlay, DLNA): their read stops.
     */
    void noSubtitles() {
        Subtitles st = subtitles;
        subtitles = null;
        if (st != null) st.stop();
    }

    /** The subtitle tracks the plan offers or sends beside, read from now on (the whole, not a part). */
    private void readSubtitles() {
        if (subtitles == null && (!plan.subs.isEmpty() || !plan.pics.isEmpty())) {
            subtitles = new Subtitles(context, probed, plan);
            subtitles.start();
        }
    }

    /**
     * The sound this phone makes for {@code s}: AAC stereo (MediaCodec's AAC encoder). luchd makes AC-3 5.1 for a TV
     * that takes it; the phone does not (few phones have an AC-3 encoder, and SoundMade makes AAC only).
     */
    private static Convert.SoundOut makeable(Convert.SoundOut s, Tools tools) {
        return s == null ? null : Convert.aac();
    }

    /**
     * The plan for {@code probed} on the receiver of {@code welcome} and the job that makes it, its first piece (where
     * the show starts, {@code start} s) made; null when the file plays as it is. {@code failed}: the codec the receiver
     * said it cannot decode. An encoder that will not make the picture is left for the next one down: 10 bits, then
     * the hardware ones, then H.264 on the processor, as luchd's conv::prepare.
     */
    static ConvertJob prepare(Context c, Probed probed, org.json.JSONObject welcome, String failed, double start)
            throws IOException {
        Tools left = tools();
        boolean burning = true;
        while (true) {
            Convert.Plan plan = Convert.plan(welcome, probed.probe, 0, left.encoders(), failed, burning);
            if (plan.way == Convert.Way.DIRECT) return null;
            if (plan.burn >= 0 && plan.video != null && plan.video.bits > 8 && !left.tenBit.isEmpty()) {
                // Media3 draws a bitmap over an HDR picture only as Ultra HDR (one with a gain map): a picture with
                // subtitles burnt in goes in 8 bits, tone-mapped
                Log.i(TAG, "subtitles burnt in: the picture in 8 bits");
                for (String ten : new ArrayList<>(left.tenBit)) left = left.without(ten, true);
                continue;
            }
            Log.i(TAG, "converting (" + plan.way.wire() + ": " + plan.why + ")" + (plan.video == null ? ""
                    : " to " + plan.video.codec + " " + plan.video.w + "x" + plan.video.h + "@" + plan.video.fps
                    + (plan.video.bits > 8 ? " in 10 bits" : "") + (plan.video.toneMap ? ", tone-mapped" : "")));
            try {
                canDecode(probed, plan);
            } catch (Unconvertible e) {
                if (plan.burn < 0) throw e;
                Log.w(TAG, "subtitles not burnt in: " + e.getMessage());
                burning = false;
                left = tools();
                continue;
            }
            ConvertJob job = start(c, probed, plan, welcome, left);
            try {
                try {
                    job.open(start);
                } catch (RuntimeException | OutOfMemoryError bug) {
                    throw new IOException("the conversion failed: " + bug, bug);
                }
                return job;
            } catch (IOException e) {
                job.close();
                String codec = plan.video == null ? null : plan.video.codec;
                if (codec != null && plan.video.bits > 8 && left.tenBit.contains(codec)) {
                    Log.w(TAG, codec + " in 10 bits did not work (" + e.getMessage() + "): in 8 bits");
                    left = left.without(codec, true);
                } else if (codec != null && left.hw.contains(codec)) {
                    Log.w(TAG, codec + " did not work (" + e.getMessage() + "): the next encoder");
                    left = left.without(codec, false);
                } else if (plan.burn >= 0) {
                    // the picture could not be re-encoded to burn the subtitles in: the film without them
                    Log.w(TAG, "subtitles not burnt in: " + e.getMessage());
                    burning = false;
                    left = tools();
                } else {
                    throw e;
                }
            }
        }
    }

    /** Says what this phone cannot decode of what the plan converts, before anything is tried. */
    private static void canDecode(Probed probed, Convert.Plan plan) throws IOException {
        if (plan.video != null && probed.videoFormat != null) {
            String m = stringOf(probed.videoFormat, MediaFormat.KEY_MIME);
            if (!hasDecoder(m) && !(m.equals("video/dolby-vision") && !"dv5".equals(probed.probe.v.hdr)
                    && hasDecoder(probed.probe.v.codec))) {
                throw new Unconvertible("this phone has no decoder for its picture (" + m + ")");
            }
            if (plan.video.toneMap && Build.VERSION.SDK_INT < 29) {
                throw new Unconvertible("this phone's Android (before 10) cannot tone-map HDR into SDR");
            }
        }
        if (plan.sound != null && !probed.audio.isEmpty()) {
            String m = probed.probe.a.get(0).codec;
            if (!hasDecoder(m)) throw new Unconvertible("this phone has no decoder for its sound (" + m + ")");
        }
    }

    /** The conversion cannot be made on this phone at all (no decoder, no tone map): the file goes as it is. */
    static final class Unconvertible extends IOException {
        Unconvertible(String why) {
            super(why);
        }
    }

    static ConvertJob start(Context c, Probed probed, Convert.Plan plan, org.json.JSONObject welcome, Tools tools)
            throws IOException {
        boolean copiedVideo = probed.probe.v != null && plan.video == null;
        List<Double> starts = copiedVideo ? keyStarts(c, probed) : Convert.starts(probed.probe.dur, null);
        boolean several = probed.probe.v != null && probed.probe.a.size() > 1;
        ConvertJob job = new ConvertJob(c, probed, plan, true, probed.probe.a.isEmpty() ? -1 : 0,
                makeable(plan.sound, tools), starts, several ? android.util.Pair.create(welcome, tools) : null);
        // begun now: by the time the TV asks for them, a local film's are read
        job.readSubtitles();
        return job;
    }

    /**
     * Where the pieces of a copied picture start: at the first key frame at least PIECE_S after the last start, found
     * by the demuxer's index; a file without one (it does not seek) is read through once for its key frames.
     */
    private static List<Double> keyStarts(Context c, Probed probed) throws IOException {
        MediaExtractorCompat ex = open(c, probed.uri);
        try {
            ex.selectTrack(probed.video);
            List<Double> out = new ArrayList<>();
            out.add(0.0);
            double last = 0;
            boolean seeks = true;
            while (seeks) {
                long want = (long) ((last + Convert.PIECE_S) * 1e6);
                ex.seekTo(want, MediaExtractorCompat.SEEK_TO_NEXT_SYNC);
                long t = ex.getSampleTime();
                if (t < 0) break;
                if (t < want - 500_000) {
                    seeks = false;   // it went back to where it can (no index): read through instead
                    break;
                }
                if ((ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) == 0) {
                    seeks = false;
                    break;
                }
                last = t / 1e6;
                out.add(last);
            }
            if (seeks) return out;
            ex.seekTo(0, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC);
            List<Double> keys = new ArrayList<>();
            do {
                long t = ex.getSampleTime();
                if (t < 0) break;
                if ((ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) keys.add(t / 1e6);
            } while (ex.advance());
            Collections.sort(keys);
            return Convert.starts(probed.probe.dur, keys);
        } finally {
            ex.release();
        }
    }

    /** Opens its lanes and makes the piece where the show starts ({@code start} s): an encoder that fails, fails here. */
    void open(double start) throws IOException {
        long t0 = SystemClock.elapsedRealtime();
        if (withVideo) {
            lanes.add(plan.video == null ? new VideoCopy(context, probed, tolerance())
                    : new VideoMade(this, context, probed, plan.video));
        }
        if (sound >= 0) {
            lanes.add(soundOut == null ? new SoundCopy(context, probed, sound)
                    : new SoundMade(context, probed, sound, soundOut));
        }
        int first = pieceAt(start);
        startAt = start;
        byte[] p = make(first, false);
        synchronized (lock) {
            pieces.put(first, p);
            asked = idle ? -1 : first;
            next = first + 1;
        }
        openedMs = SystemClock.elapsedRealtime() - t0;
        Log.i(TAG, "piece " + first + " of " + starts.size() + " made in " + openedMs + " ms (" + p.length + " bytes)");
        worker = new Thread(this::work, "luch-conv");
        worker.setDaemon(true);
        worker.start();
    }

    /** Half the shortest distance between key frames, at most a quarter second: where a copied picture is cut. */
    private double tolerance() {
        double gap = Double.MAX_VALUE;
        for (int i = 1; i < starts.size(); i++) gap = Math.min(gap, starts.get(i) - starts.get(i - 1));
        return gap == Double.MAX_VALUE ? 0.25 : Math.max(0.001, Math.min(0.25, gap / 2));
    }

    int pieceAt(double t) {
        int i = 0;
        while (i + 1 < starts.size() && starts.get(i + 1) <= t + 1e-6) i++;
        return i;
    }

    /** The next piece the current run makes (-1: none: a request starts one where it is). */
    private int next = -1;
    /** Where the show started (s): the parts of a film of several sound tracks open there too. */
    private volatile double startAt;
    /**
     * Makes nothing ahead before a piece is asked for: the whole a Cast TV does not fetch (it plays the master's parts),
     * whose pieces would only take the encoder from them.
     */
    private boolean idle;

    /** Makes nothing ahead until asked (a Cast TV given the master playlist of several sound tracks). */
    void idle() {
        synchronized (lock) {
            idle = true;
            if (asked >= 0 && pieces.containsKey(asked)) asked = -1;
        }
    }

    private long bytes() {
        long b = 0;
        for (byte[] x : pieces.values()) b += x.length;
        return b;
    }

    private void work() {
        while (true) {
            int i;
            boolean runOn;
            synchronized (lock) {
                while (true) {
                    if (stopped) return;
                    int missing = -1;
                    for (int k : new java.util.TreeSet<>(waiting.keySet())) {
                        if (!pieces.containsKey(k)) {
                            missing = k;
                            break;
                        }
                    }
                    if (missing < 0 && asked >= 0) {
                        // ahead only while the pieces fit in memory: the asked one and the next always
                        int ahead = AHEAD;
                        long b = bytes();
                        if (!pieces.isEmpty() && b > 0) {
                            long each = Math.max(1, b / pieces.size());
                            ahead = (int) Math.max(1, Math.min(AHEAD, KEEP_BYTES / each - 1));
                        }
                        for (int k = asked; k < Math.min(asked + ahead + 1, starts.size()); k++) {
                            if (!pieces.containsKey(k)) {
                                missing = k;
                                break;
                            }
                        }
                    }
                    if (missing >= 0) {
                        runOn = next >= 0 && next <= missing && missing <= next + 1;
                        i = runOn ? next : missing;
                        break;
                    }
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
            byte[] p;
            try {
                p = make(i, runOn);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                Log.w(TAG, "piece " + i + ": " + e);
                synchronized (lock) {
                    failed = String.valueOf(e.getMessage());
                    lock.notifyAll();
                }
                return;
            }
            synchronized (lock) {
                pieces.put(i, p);
                next = i + 1 < starts.size() ? i + 1 : -1;
                evict(i);
                lock.notifyAll();
            }
        }
    }

    /** Keeps the pieces around the one asked last, by count and by size; the ones behind it go first. */
    private void evict(int made) {
        long bytes = 0;
        for (byte[] b : pieces.values()) bytes += b.length;
        if (pieces.size() <= KEEP && bytes <= KEEP_BYTES) return;
        List<Integer> far = new ArrayList<>();
        for (int k : pieces.keySet()) if (k != made && k != asked && k != asked + 1) far.add(k);
        // those behind the asked one first, then the farthest ahead: the window just ahead goes last
        Collections.sort(far, (a, b) -> {
            boolean aa = a > asked, ba = b > asked;
            if (aa != ba) return aa ? 1 : -1;
            return Integer.compare(Math.abs(b - asked), Math.abs(a - asked));
        });
        for (int k : far) {
            if (pieces.size() <= KEEP && bytes <= KEEP_BYTES) break;
            byte[] b = pieces.remove(k);
            if (b != null) bytes -= b.length;
        }
    }

    /** Piece {@code i}: its lanes' samples in one moof; a run goes on from the piece before, else starts there. */
    private byte[] make(int i, boolean runOn) throws IOException {
        double from = starts.get(i), end = i + 1 < starts.size() ? starts.get(i + 1) : dur + 3600;
        boolean last = i + 1 >= starts.size();
        List<List<Fmp4.Sample>> samples = new ArrayList<>();
        for (Lane l : lanes) {
            if (!runOn) l.seek(from);
            samples.add(l.read(from, end, last));
        }
        synchronized (lock) {
            if (tracks == null) {
                List<Fmp4.Track> t = new ArrayList<>();
                for (Lane l : lanes) t.add(l.track());
                tracks = t;
                init = Fmp4.init(t);
                lock.notifyAll();
            }
        }
        return Fmp4.fragment(i + 1, tracks, samples);
    }

    /** Piece {@code i}, made if need be; waits for it up to {@code ms}. */
    byte[] piece(int i, long ms) throws IOException {
        if (i < 0 || i >= starts.size()) throw new IOException("no such piece");
        long until = SystemClock.elapsedRealtime() + ms;
        synchronized (lock) {
            asked = i;
            Integer w = waiting.get(i);
            waiting.put(i, w == null ? 1 : w + 1);
            lock.notifyAll();
            try {
                return waitFor(i, until);
            } finally {
                Integer w2 = waiting.get(i);
                if (w2 == null || w2 <= 1) waiting.remove(i);
                else waiting.put(i, w2 - 1);
            }
        }
    }

    /** Pieces requests wait for (a request for the one before the last asked is made too), by how many wait. */
    private final Map<Integer, Integer> waiting = new HashMap<>();

    private byte[] waitFor(int i, long until) throws IOException {
        synchronized (lock) {
            while (true) {
                byte[] p = pieces.get(i);
                if (p != null) return p;
                if (failed != null) throw new IOException(failed);
                if (stopped) throw new IOException("the conversion has ended");
                // a seek far from it since: it is not made, and its connection is wanted for others
                if (asked >= 0 && Math.abs(i - asked) > AHEAD + 1) throw new IOException("asked for elsewhere since");
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) throw new IOException("the piece took too long");
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    throw new IOException("interrupted");
                }
            }
        }
    }

    /** The init piece: known once the first piece is made. */
    byte[] init(long ms) throws IOException {
        long until = SystemClock.elapsedRealtime() + ms;
        synchronized (lock) {
            if (asked < 0) {
                asked = 0;
                lock.notifyAll();
            }
            while (init == null) {
                if (failed != null) throw new IOException(failed);
                if (stopped) throw new IOException("the conversion has ended");
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) throw new IOException("the conversion took too long to start");
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    throw new IOException("interrupted");
                }
            }
            return init;
        }
    }

    String playlist() {
        return Convert.playlist(starts, dur);
    }

    /** The peak rate in bits a second a master playlist says: what it is re-encoded at, else the file's own mean, more. */
    long bandwidth() {
        long snd = (soundOut == null ? 192 : Math.max(96, soundOut.kbps)) * 1000L;
        if (plan.video != null) return plan.video.kbps * 1000L + snd;
        if (dur > 0 && probed.bytes > 0) return (long) (probed.bytes * 8.0 / dur * 1.5);
        return 8_000_000;
    }

    int[] size() {
        if (!withVideo) return null;
        if (plan.video != null) return new int[]{plan.video.w, plan.video.h};
        return probed.probe.v == null ? null : new int[]{probed.probe.v.w, probed.probe.v.h};
    }

    /** A part of a film of several sound tracks: "v" the picture alone, "a<k>" sound track k alone; null when none. */
    ConvertJob part(String name) throws IOException {
        if (alts == null) return null;
        ConvertJob j;
        synchronized (parts) {
            if (stopped) throw new IOException("the conversion has ended");
            j = parts.get(name);
            if (j != null) return opened(name, j);
            if (renditions == null) {
                renditions = new ArrayList<>();
                for (Convert.SoundOut s : Convert.renditionSounds(alts.first, probed.probe, alts.second.encoders())) {
                    renditions.add(makeable(s, alts.second));
                }
                // every one of one codec: AC-3 the phone cannot make went AAC, so the others go AAC too
                java.util.Set<String> codecs = new java.util.HashSet<>();
                for (int k = 0; k < renditions.size(); k++) {
                    codecs.add(renditions.get(k) == null ? probed.probe.a.get(k).codec : renditions.get(k).codec);
                }
                if (codecs.size() > 1) for (int k = 0; k < renditions.size(); k++) renditions.set(k, Convert.aac());
            }
            if (name.equals("v")) {
                j = new ConvertJob(context, probed, plan, true, -1, null, starts, null);
            } else if (name.matches("a[0-9]{1,2}") && String.valueOf(Integer.parseInt(name.substring(1))).equals(name.substring(1))) {
                int k = Integer.parseInt(name.substring(1));
                if (k >= probed.probe.a.size()) return null;
                Convert.SoundOut s = renditions.get(k);
                j = new ConvertJob(context, probed, plan.withSound(s), false, k, s, starts, null);
            } else {
                return null;
            }
            parts.put(name, j);
        }
        return opened(name, j);
    }

    /** Part {@code j} opened where the show started (once, outside the parts' lock); dropped when it will not open. */
    private ConvertJob opened(String name, ConvertJob j) throws IOException {
        synchronized (j) {
            if (j.worker != null) return j;
            try {
                j.open(startAt);
                return j;
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                synchronized (parts) {
                    if (parts.get(name) == j) parts.remove(name);
                }
                j.close();
                throw e instanceof IOException ? (IOException) e : new IOException(String.valueOf(e), e);
            }
        }
    }

    /** The master playlist: the media playlist with its codecs, or the picture and each sound track as a rendition. */
    String master(long ms) throws IOException {
        return master(ms, false);
    }

    /**
     * The playlist a Luch receiver is sent: when the film offers subtitles, {@code subs.m3u8}, a master playlist of the
     * media playlist (the sound chosen in it, as without them) and the subtitle renditions; else the media playlist.
     */
    String entry() {
        return plan.subs.isEmpty() || subtitles == null ? "index.m3u8" : "subs.m3u8";
    }

    /** The subtitle renditions of the master playlist (PROTOCOL.md 4b). */
    private List<Convert.SubAlt> subAlts() {
        List<Convert.SubAlt> out = new ArrayList<>();
        if (subtitles == null) return out;
        int shown = Convert.shownSub(probed.probe);
        for (int k : plan.subs) {
            Convert.SubTrack t = probed.probe.s.get(k);
            out.add(new Convert.SubAlt(Convert.subName(t.title, t.lang, k + 1), t.lang, "s" + k + "/index.m3u8",
                    shown == k, t.forced));
        }
        return out;
    }

    /**
     * The picture subtitle tracks sent beside the conversion, as media's {@code subs} names them (PROTOCOL.md 4b):
     * {@code p<k>.mks} at {@code base}, the track's format, language and name as a rendition's, the one shown first
     * default, and the file's forced mark.
     */
    org.json.JSONArray picSubs(String base) throws org.json.JSONException {
        org.json.JSONArray out = new org.json.JSONArray();
        if (subtitles == null) return out;
        int shown = Convert.shownSub(probed.probe);
        for (int k : plan.pics) {
            Convert.SubTrack t = probed.probe.s.get(k);
            out.put(new org.json.JSONObject().put("id", "p" + k).put("url", base + "p" + k + ".mks").put("mime", t.codec)
                    .put("lang", t.lang).put("label", Convert.subName(t.title, t.lang, k + 1)).put("default", shown == k)
                    .put("forced", t.forced));
        }
        return out;
    }

    /**
     * The master playlist; {@code muxed}: its variant the media playlist with the sound chosen even with several
     * sound tracks (a Luch receiver's {@code subs.m3u8}).
     */
    String master(long ms, boolean muxed) throws IOException {
        if (alts == null || muxed) {
            return Convert.masterPlaylistSubs("index.m3u8", Convert.initCodecs(init(ms)), bandwidth(), size(),
                    Collections.<Convert.AudioAlt>emptyList(), subAlts());
        }
        List<String> codecs = new ArrayList<>();
        boolean named = true;
        List<String> one = Convert.initCodecs(part("v").init(ms));
        named &= !one.isEmpty();
        for (String c : one) if (!codecs.contains(c)) codecs.add(c);
        List<Convert.AudioAlt> list = new ArrayList<>();
        for (int k = 0; k < probed.probe.a.size(); k++) {
            ConvertJob a;
            try {
                a = part("a" + k);
                List<String> cs = Convert.initCodecs(a.init(ms));
                named &= !cs.isEmpty();
                for (String c : cs) if (!codecs.contains(c)) codecs.add(c);
            } catch (IOException e) {
                // a track that will not convert is left out; the chosen one is needed
                if (k == sound) throw e;
                Log.w(TAG, "sound track " + k + " left out: " + e.getMessage());
                continue;
            }
            Convert.SoundTrack t = probed.probe.a.get(k);
            int ch = a.soundOut == null ? t.ch : a.soundOut.ch;
            list.add(new Convert.AudioAlt(Convert.altName(t.title, t.lang, k + 1), t.lang, ch, "a" + k + "/index.m3u8",
                    k == Math.max(0, sound)));
        }
        if (!named) codecs.clear();
        return Convert.masterPlaylistSubs("v/index.m3u8", codecs, bandwidth(), size(), list, subAlts());
    }

    /** A file of the conversion by its path ("index.m3u8", "master.m3u8", "init.mp4", "3.m4s", "a1/2.m4s"). */
    byte[] serve(String path) throws IOException {
        int slash = path.indexOf('/');
        // a text subtitle track's rendition (s<k>/): its playlist, or its one WebVTT piece, read first if need be
        if (slash > 0 && path.charAt(0) == 's') {
            int k = place(path.substring(1, slash));
            String rest = path.substring(slash + 1);
            if (subtitles == null || k < 0 || !plan.subs.contains(k)) throw new IOException("no such subtitles");
            if (rest.equals("index.m3u8")) {
                return Convert.subsPlaylist(dur).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
            if (rest.equals("0.vtt")) return subtitles.file(k, WAIT_MS);
            throw new IOException("no such file");
        }
        // a picture subtitle track's Matroska file (p<k>.mks)
        if (slash < 0 && path.startsWith("p") && path.endsWith(".mks")) {
            int k = place(path.substring(1, path.length() - 4));
            if (subtitles == null || k < 0 || !plan.pics.contains(k)) throw new IOException("no such subtitles");
            return subtitles.file(k, WAIT_MS);
        }
        if (slash > 0) {
            ConvertJob p = part(path.substring(0, slash));
            if (p == null) throw new IOException("no such part");
            return p.serve(path.substring(slash + 1));
        }
        switch (path) {
            case "index.m3u8": return playlist().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            case "master.m3u8": return master(WAIT_MS).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            case "subs.m3u8":
                if (subtitles == null || plan.subs.isEmpty()) throw new IOException("no such file");
                return master(WAIT_MS, true).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            case "init.mp4": return init(WAIT_MS);
            default:
                if (path.matches("[0-9]{1,6}\\.m4s")) {
                    String n = path.substring(0, path.length() - 4);
                    if (String.valueOf(Integer.parseInt(n)).equals(n)) return piece(Integer.parseInt(n), WAIT_MS);
                }
                throw new IOException("no such file");
        }
    }

    /** A track's place from its one name ("2", not "02" nor "+2"); -1 for any other. */
    private static int place(String n) {
        if (!n.matches("[0-9]{1,3}") || !String.valueOf(Integer.parseInt(n)).equals(n)) return -1;
        return Integer.parseInt(n);
    }

    @Override
    public void close() {
        Subtitles st = subtitles;
        if (st != null) st.stop();
        synchronized (lock) {
            stopped = true;
            pieces.clear();
            lock.notifyAll();
        }
        Thread w = worker;
        if (w != null) {
            w.interrupt();
            try {
                w.join(5000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        for (Lane l : lanes) {
            try {
                l.close();
            } catch (IOException | RuntimeException ignored) {
                // gone already
            }
        }
        synchronized (parts) {
            for (ConvertJob p : parts.values()) p.close();
            parts.clear();
        }
        HandlerThread h = looper;
        if (h != null) h.quitSafely();
    }

    synchronized Handler handler() {
        if (looper == null) {
            looper = new HandlerThread("luch-conv-transformer");
            looper.start();
        }
        return new Handler(looper.getLooper());
    }

    // ---- lanes: one track of the pieces each ----

    interface Lane extends Closeable {
        /** Its track in the init piece; known once a piece was read. */
        Fmp4.Track track() throws IOException;

        /** A run starts at {@code t} s (a piece's start). */
        void seek(double t) throws IOException;

        /** The samples of [{@code from}, {@code end}) s; {@code last}: the last piece, to the end of the file. */
        List<Fmp4.Sample> read(double from, double end, boolean last) throws IOException;
    }

    /** A sample as the demuxer gives it. */
    private static final class Raw {
        final long us;
        final byte[] data;
        final boolean sync;

        Raw(long us, byte[] data, boolean sync) {
            this.us = us;
            this.data = data;
            this.sync = sync;
        }
    }

    private static Raw readRaw(MediaExtractorCompat ex, ByteBuffer[] buf) {
        long t = ex.getSampleTime();
        if (t < 0) return null;
        int size = (int) Math.max(ex.getSampleSize(), 0);
        if (buf[0] == null || buf[0].capacity() < size) buf[0] = ByteBuffer.allocate(Math.max(size, 1 << 16));
        buf[0].clear();
        int n = ex.readSampleData(buf[0], 0);
        byte[] d = new byte[Math.max(n, 0)];
        buf[0].position(0);
        buf[0].get(d, 0, d.length);
        Raw r = new Raw(t, d, (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0);
        ex.advance();
        return r;
    }

    /**
     * Video samples in decode order as fMP4 samples at 90 kHz: their decode times the sorted presentation times (so a
     * piece starts at its key frame's time), the composition offsets signed.
     */
    static List<Fmp4.Sample> videoSamples(List<long[]> timesUs, List<byte[]> data, List<Boolean> sync, double fps) {
        List<Fmp4.Sample> out = new ArrayList<>();
        int n = timesUs.size();
        if (n == 0) return out;
        long[] pts = new long[n], dts = new long[n];
        for (int i = 0; i < n; i++) pts[i] = Math.round(timesUs.get(i)[0] * 9 / 100.0);
        long[] sorted = pts.clone();
        Arrays.sort(sorted);
        System.arraycopy(sorted, 0, dts, 0, n);
        int frame = (int) Math.round(90000 / (fps > 0 ? fps : 30));
        for (int i = 0; i < n; i++) {
            long d = i + 1 < n ? dts[i + 1] - dts[i] : frame;
            out.add(new Fmp4.Sample(data.get(i), Math.max(0, dts[i]), (int) Math.max(1, d), (int) (pts[i] - dts[i]),
                    sync.get(i)));
        }
        return out;
    }

    /** The picture copied: its samples cut at the key frames where the pieces start. */
    private static final class VideoCopy implements Lane {
        private final MediaExtractorCompat ex;
        private final MediaFormat format;
        private final String mime;
        private final double tol, fps;
        private final Probed probed;
        private final ByteBuffer[] buf = new ByteBuffer[1];
        private Raw pending;

        VideoCopy(Context c, Probed probed, double tol) throws IOException {
            this.probed = probed;
            ex = open(c, probed.uri);
            ex.selectTrack(probed.video);
            format = probed.videoFormat;
            mime = probed.probe.v.codec;
            this.tol = tol;
            this.fps = probed.probe.v.fps;
        }

        @Override
        public Fmp4.Track track() throws IOException {
            Convert.VideoTrack v = probed.probe.v;
            byte[] c0 = csd(format, 0), c1 = csd(format, 1), config;
            String entry;
            switch (mime) {
                case Convert.AVC:
                    entry = "avc1";
                    config = c0 != null ? Fmp4.avcC(c0, c1) : probed.inBand != null ? Fmp4.avcC(probed.inBand, null) : null;
                    break;
                case Convert.HEVC:
                    entry = "hvc1";
                    config = c0 != null ? Fmp4.hvcC(c0, c1) : probed.inBand != null ? Fmp4.hvcC(probed.inBand) : null;
                    break;
                case Convert.AV1:
                    entry = "av01";
                    config = Fmp4.av1C(c0);
                    break;
                case Convert.VP9: {
                    entry = "vp09";
                    int[] col = colours(format);
                    int lvl = v.w * v.h > 2228224 ? 51 : v.w * v.h > 983040 ? 41 : 31;
                    config = Fmp4.vpcC(parse(v.profile), lvl, v.bits, col[0], col[1], col[2], col[3] == 1);
                    break;
                }
                default:
                    throw new IOException("its picture (" + mime + ") does not go into fMP4");
            }
            if (config == null) throw new IOException("its picture's configuration could not be read");
            boolean turned = probed.rotation == 90 || probed.rotation == 270;
            Fmp4.Track t = new Fmp4.Track(true, entry, config, turned ? v.h : v.w, turned ? v.w : v.h, 0, 0, 90000);
            int[] col = colours(format);
            if (col[0] != 2 || col[1] != 2) t.colr = Fmp4.colr(col[0], col[1], col[2], col[3] == 1);
            t.rotation = probed.rotation;
            return t;
        }

        private static int parse(String s) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        @Override
        public void seek(double t) {
            ex.seekTo((long) (t * 1e6), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC);
            pending = null;
        }

        @Override
        public List<Fmp4.Sample> read(double from, double end, boolean last) {
            List<long[]> times = new ArrayList<>();
            List<byte[]> data = new ArrayList<>();
            List<Boolean> sync = new ArrayList<>();
            boolean hevc = mime.equals(Convert.HEVC), nal = hevc || mime.equals(Convert.AVC);
            long fromUs = (long) ((from - tol) * 1e6), endUs = (long) ((end - tol) * 1e6);
            while (true) {
                Raw r = pending != null ? pending : readRaw(ex, buf);
                pending = null;
                if (r == null) break;
                // before this piece's key frame: what a seek to the one before (or no index) left
                if (times.isEmpty() && (!r.sync || r.us < fromUs)) continue;
                if (!times.isEmpty() && r.sync && r.us >= endUs && !last) {
                    pending = r;
                    break;
                }
                times.add(new long[]{r.us});
                data.add(nal ? Fmp4.lengthPrefixed(r.data, hevc) : r.data);
                sync.add(r.sync);
            }
            return videoSamples(times, data, sync, fps);
        }

        @Override
        public void close() {
            ex.release();
        }
    }

    /** ISO/IEC 23091-2's primaries, transfer and matrix of a MediaFormat's colours, and its full range (1); 2: unknown. */
    static int[] colours(MediaFormat f) {
        int std = intOf(f, MediaFormat.KEY_COLOR_STANDARD, 0), tr = intOf(f, MediaFormat.KEY_COLOR_TRANSFER, 0),
                range = intOf(f, MediaFormat.KEY_COLOR_RANGE, 0);
        int prim = 2, mat = 2, transfer = 2;
        if (std == MediaFormat.COLOR_STANDARD_BT709) {
            prim = 1;
            mat = 1;
        } else if (std == MediaFormat.COLOR_STANDARD_BT2020) {
            prim = 9;
            mat = 9;
        } else if (std == MediaFormat.COLOR_STANDARD_BT601_PAL) {
            prim = 5;
            mat = 6;
        } else if (std == MediaFormat.COLOR_STANDARD_BT601_NTSC) {
            prim = 6;
            mat = 6;
        }
        if (tr == MediaFormat.COLOR_TRANSFER_ST2084) transfer = 16;
        else if (tr == MediaFormat.COLOR_TRANSFER_HLG) transfer = 18;
        else if (tr == MediaFormat.COLOR_TRANSFER_SDR_VIDEO) transfer = 1;
        return new int[]{prim, transfer, mat, range == MediaFormat.COLOR_RANGE_FULL ? 1 : 0};
    }

    /** A sound track copied: its frames by their times. */
    private static final class SoundCopy implements Lane {
        private final MediaExtractorCompat ex;
        private final MediaFormat format;
        private final String mime;
        private final int rate, channels;
        private final ByteBuffer[] buf = new ByteBuffer[1];
        private final Probed probed;
        private final int index;
        private Raw pending;
        private byte[] first;
        private long lastDur = 1024;

        SoundCopy(Context c, Probed probed, int k) throws IOException {
            this.probed = probed;
            this.index = k;
            ex = open(c, probed.uri);
            ex.selectTrack(probed.audio.get(k));
            format = probed.audioFormats.get(k);
            mime = probed.probe.a.get(k).codec;
            rate = Math.max(1, intOf(format, MediaFormat.KEY_SAMPLE_RATE, 48000));
            channels = intOf(format, MediaFormat.KEY_CHANNEL_COUNT, 2);
        }

        @Override
        public Fmp4.Track track() throws IOException {
            byte[] c0 = csd(format, 0), config;
            String entry;
            switch (mime) {
                case Convert.AAC:
                    entry = "mp4a";
                    config = Fmp4.esds(0x40, c0, 192000);
                    break;
                case "audio/mpeg":
                    entry = "mp4a";
                    config = Fmp4.esds(0x6b, null, 320000);
                    break;
                case Convert.AC3:
                    entry = "ac-3";
                    config = Fmp4.dac3(first);
                    break;
                case "audio/eac3":
                case "audio/eac3-joc":
                    entry = "ec-3";
                    config = Fmp4.dec3(first, rate);
                    break;
                case "audio/opus":
                    entry = "Opus";
                    config = Fmp4.dOps(c0);
                    break;
                case "audio/flac":
                    entry = "fLaC";
                    config = Fmp4.dfLa(c0);
                    break;
                case "audio/alac":
                    entry = "alac";
                    config = Fmp4.alac(c0);
                    break;
                default:
                    throw new IOException("its sound (" + mime + ") does not go into fMP4");
            }
            if (config == null) throw new IOException("its sound's configuration could not be read");
            Fmp4.Track t = new Fmp4.Track(false, entry, config, 0, 0, channels, mime.equals("audio/opus") ? 48000 : rate,
                    mime.equals("audio/opus") ? 48000 : rate);
            t.lang = probed.probe.a.get(index).lang;
            return t;
        }

        @Override
        public void seek(double t) {
            ex.seekTo((long) (t * 1e6), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC);
            pending = null;
        }

        @Override
        public List<Fmp4.Sample> read(double from, double end, boolean last) {
            int scale = mime.equals("audio/opus") ? 48000 : rate;
            List<Raw> got = new ArrayList<>();
            long half = 1_000_000L * lastDur / scale / 2;
            long fromUs = (long) (from * 1e6) - half, endUs = (long) (end * 1e6) - half;
            while (true) {
                Raw r = pending != null ? pending : readRaw(ex, buf);
                pending = null;
                if (r == null) break;
                if (r.us < fromUs) continue;
                if (r.us >= endUs && !last) {
                    pending = r;
                    break;
                }
                if (first == null) first = r.data;
                got.add(r);
            }
            List<Fmp4.Sample> out = new ArrayList<>();
            for (int i = 0; i < got.size(); i++) {
                long t = Math.round(got.get(i).us * (double) scale / 1e6);
                long d = i + 1 < got.size() ? Math.round(got.get(i + 1).us * (double) scale / 1e6) - t : lastDur;
                if (d > 0) lastDur = d;
                out.add(new Fmp4.Sample(got.get(i).data, Math.max(0, t), (int) Math.max(1, d), 0, true));
            }
            return out;
        }

        @Override
        public void close() {
            ex.release();
        }
    }

    /**
     * A sound track converted on the phone: decoded (MediaCodec), down to stereo, to a rate AAC takes, and encoded in
     * AAC-LC (MediaCodec), in runs: the encoder goes on from piece to piece, and starts again where a seek lands.
     */
    private static final class SoundMade implements Lane {
        private final Context context;
        private final Probed probed;
        private final int index;
        private final Convert.SoundOut out;
        private MediaExtractorCompat ex;
        private MediaCodec dec, enc;
        private final ByteBuffer[] buf = new ByteBuffer[1];
        private byte[] asc;
        private int inRate, inChannels, pcmEncoding = 2, outRate;
        private long runStartUs, framesIn, framesOut, skipUs;
        private boolean inputDone, decodedDone, encodedDone;
        private final List<Fmp4.Sample> made = new ArrayList<>();
        private final Resample resample = new Resample();

        SoundMade(Context c, Probed probed, int k, Convert.SoundOut out) {
            this.context = c;
            this.probed = probed;
            this.index = k;
            this.out = out;
        }

        @Override
        public Fmp4.Track track() throws IOException {
            if (asc == null) throw new IOException("the sound encoder said no configuration");
            Fmp4.Track t = new Fmp4.Track(false, "mp4a", Fmp4.esds(0x40, asc, out.kbps * 1000), 0, 0, 2, outRate, outRate);
            t.lang = probed.probe.a.get(index).lang;
            return t;
        }

        private void release() {
            if (dec != null) {
                try {
                    dec.stop();
                } catch (RuntimeException ignored) {
                    // released anyway
                }
                dec.release();
                dec = null;
            }
            if (enc != null) {
                try {
                    enc.stop();
                } catch (RuntimeException ignored) {
                    // released anyway
                }
                enc.release();
                enc = null;
            }
            if (ex != null) {
                ex.release();
                ex = null;
            }
        }

        @Override
        public void seek(double t) throws IOException {
            release();
            ex = open(context, probed.uri);
            ex.selectTrack(probed.audio.get(index));
            MediaFormat f = probed.audioFormats.get(index);
            String mime = probed.probe.a.get(index).codec;
            try {
                dec = MediaCodec.createDecoderByType(mime);
                dec.configure(f, null, null, 0);
                dec.start();
            } catch (IOException | RuntimeException e) {
                release();
                throw new IOException("this phone cannot decode " + mime + ": " + e.getMessage());
            }
            inRate = Math.max(1, intOf(f, MediaFormat.KEY_SAMPLE_RATE, 48000));
            inChannels = Math.max(1, intOf(f, MediaFormat.KEY_CHANNEL_COUNT, 2));
            outRate = Resample.outRate(inRate);
            if (enc == null) startEncoder();
            ex.seekTo((long) (t * 1e6), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC);
            runStartUs = (long) (t * 1e6);
            skipUs = runStartUs;
            framesIn = framesOut = 0;
            inputDone = decodedDone = encodedDone = false;
            made.clear();
            resample.reset(inRate, outRate);
        }

        private void startEncoder() throws IOException {
            MediaFormat ef = MediaFormat.createAudioFormat(Convert.AAC, outRate, 2);
            ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, out.kbps * 1000);
            ef.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 16);
            try {
                enc = MediaCodec.createEncoderByType(Convert.AAC);
                enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();
            } catch (IOException | RuntimeException e) {
                release();
                throw new IOException("the AAC encoder did not open: " + e.getMessage());
            }
        }

        @Override
        public List<Fmp4.Sample> read(double from, double end, boolean last) throws IOException {
            if (dec == null) seek(from);
            long endTicks = Math.round((end - runStartUs / 1e6) * outRate);
            List<Fmp4.Sample> got = new ArrayList<>();
            long guard = SystemClock.elapsedRealtime() + 60_000;
            while (true) {
                // the frames made so far that start before the end are this piece's
                while (!made.isEmpty()) {
                    Fmp4.Sample s = made.get(0);
                    if (!last && s.dts - Math.round(runStartUs / 1e6 * outRate) + 512 >= endTicks) break;
                    got.add(made.remove(0));
                }
                if (!made.isEmpty() || encodedDone) break;
                if (SystemClock.elapsedRealtime() > guard) throw new IOException("the sound took too long");
                step();
            }
            return got;
        }

        /** One turn: the demuxer into the decoder, the decoder into the encoder, the encoder's frames out. */
        private void step() throws IOException {
            try {
                if (!inputDone) {
                    int i = dec.dequeueInputBuffer(2000);
                    if (i >= 0) {
                        ByteBuffer b = dec.getInputBuffer(i);
                        long t = ex.getSampleTime();
                        int n = t < 0 ? -1 : ex.readSampleData(b, 0);
                        if (n < 0) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            dec.queueInputBuffer(i, 0, n, t, 0);
                            ex.advance();
                        }
                    }
                }
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                if (!decodedDone) {
                    int o = dec.dequeueOutputBuffer(info, 2000);
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat f = dec.getOutputFormat();
                        inChannels = Math.max(1, intOf(f, MediaFormat.KEY_CHANNEL_COUNT, inChannels));
                        int r = intOf(f, MediaFormat.KEY_SAMPLE_RATE, inRate);
                        pcmEncoding = intOf(f, "pcm-encoding", 2);
                        if (r != inRate) {
                            inRate = r;
                            resample.reset(inRate, outRate);
                        }
                    } else if (o >= 0) {
                        ByteBuffer b = dec.getOutputBuffer(o);
                        short[] stereo = stereo(b, info, inChannels, pcmEncoding);
                        dec.releaseOutputBuffer(o, false);
                        if (stereo != null) feed(resample.run(stereo));
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            decodedDone = true;
                            queue(new short[0], true);
                        }
                    }
                }
                drain();
                if (!waiting.isEmpty() || eosQueued) queue(null, false);
            } catch (IllegalStateException e) {
                throw new IOException("the sound's codec failed: " + e.getMessage());
            }
        }

        /** Decoded PCM down to 16-bit stereo, what lies before the run's start cut off; null when all of it does. */
        private short[] stereo(ByteBuffer b, MediaCodec.BufferInfo info, int ch, int encoding) {
            b.position(info.offset);
            b.limit(info.offset + info.size);
            ByteBuffer d = b.slice().order(ByteOrder.nativeOrder());
            boolean flt = encoding == 4;
            int bytes = flt ? 4 : 2;
            int frames = info.size / (bytes * ch);
            int skip = 0;
            if (info.presentationTimeUs < skipUs) {
                skip = (int) Math.min(frames, (skipUs - info.presentationTimeUs) * inRate / 1_000_000L);
            }
            if (skip >= frames) return null;
            short[] out = new short[(frames - skip) * 2];
            float[] f = new float[ch];
            for (int i = skip; i < frames; i++) {
                for (int c = 0; c < ch; c++) {
                    f[c] = flt ? d.getFloat((i * ch + c) * 4) : d.getShort((i * ch + c) * 2) / 32768f;
                }
                float[] lr = Downmix.stereo(f, ch);
                out[(i - skip) * 2] = clip(lr[0]);
                out[(i - skip) * 2 + 1] = clip(lr[1]);
            }
            return out;
        }

        private static short clip(float v) {
            float x = v * 32767f;
            return (short) Math.max(-32768, Math.min(32767, Math.round(x)));
        }

        private final java.util.ArrayDeque<short[]> waiting = new java.util.ArrayDeque<>();
        private boolean eosQueued;

        private void feed(short[] pcm) throws IOException {
            if (pcm.length > 0) waiting.add(pcm);
            queue(null, false);
        }

        /** What waits goes into the encoder as its input buffers come free; {@code eos} after the last. */
        private void queue(short[] none, boolean eos) {
            if (eos) eosQueued = true;
            while (!waiting.isEmpty()) {
                int i = enc.dequeueInputBuffer(eos ? 10_000 : 0);
                if (i < 0) {
                    drain();
                    i = enc.dequeueInputBuffer(5_000);
                    if (i < 0) return;
                }
                ByteBuffer b = enc.getInputBuffer(i);
                short[] p = waiting.peek();
                int fit = Math.min(p.length, b.remaining() / 2) & ~1;
                b.order(ByteOrder.nativeOrder()).asShortBuffer().put(p, 0, fit);
                long t = runStartUs + framesIn * 1_000_000L / outRate;
                enc.queueInputBuffer(i, 0, fit * 2, t, 0);
                framesIn += fit / 2;
                waiting.poll();
                if (fit < p.length) waiting.addFirst(Arrays.copyOfRange(p, fit, p.length));
            }
            if (eosQueued && waiting.isEmpty()) {
                int i = enc.dequeueInputBuffer(10_000);
                if (i >= 0) {
                    enc.queueInputBuffer(i, 0, 0, runStartUs + framesIn * 1_000_000L / outRate,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    eosQueued = false;
                }
            }
        }

        private void drain() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                int o = enc.dequeueOutputBuffer(info, 0);
                if (o < 0) return;
                ByteBuffer b = enc.getOutputBuffer(o);
                byte[] d = new byte[info.size];
                b.position(info.offset);
                b.get(d);
                enc.releaseOutputBuffer(o, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    asc = d;
                } else if (d.length > 0) {
                    long start = Math.round(runStartUs / 1e6 * outRate);
                    made.add(new Fmp4.Sample(d, start + framesOut * 1024, 1024, 0, true));
                    framesOut++;
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    encodedDone = true;
                    return;
                }
            }
        }

        @Override
        public void close() {
            release();
        }
    }

    /** n channels to stereo: the centre and the surrounds into both sides at -3 dB, the LFE left out, kept in range. */
    static final class Downmix {
        private Downmix() {
        }

        private static final float H = 0.70710677f;

        static float[] stereo(float[] f, int ch) {
            float l, r;
            switch (ch) {
                case 1: return new float[]{f[0], f[0]};
                case 2: return new float[]{f[0], f[1]};
                case 3: l = f[0] + H * f[2]; r = f[1] + H * f[2]; return norm(l, r, 1 + H);
                case 4: l = f[0] + H * f[2]; r = f[1] + H * f[3]; return norm(l, r, 1 + H);
                case 5: l = f[0] + H * f[2] + H * f[3]; r = f[1] + H * f[2] + H * f[4]; return norm(l, r, 1 + 2 * H);
                case 6: l = f[0] + H * f[2] + H * f[4]; r = f[1] + H * f[2] + H * f[5]; return norm(l, r, 1 + 2 * H);
                case 7: l = f[0] + H * f[2] + H * f[4] + H * f[5]; r = f[1] + H * f[2] + H * f[4] + H * f[6];
                    return norm(l, r, 1 + 3 * H);
                default: l = f[0] + H * f[2] + H * f[4] + H * f[6]; r = f[1] + H * f[2] + H * f[5] + H * f[7];
                    return norm(l, r, 1 + 3 * H);
            }
        }

        private static float[] norm(float l, float r, float k) {
            return new float[]{l / k, r / k};
        }
    }

    /** Stereo 16-bit PCM to a rate AAC takes (linear between samples), the position carried from buffer to buffer. */
    static final class Resample {
        private int in, out;
        private double pos;
        private short lastL, lastR;
        private boolean primed;

        /** The rate AAC is made at: the source's where AAC takes it, else 48 kHz (44.1 kHz for its multiples). */
        static int outRate(int in) {
            int[] ok = {8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000};
            for (int r : ok) if (r == in) return in;
            return in % 44100 == 0 ? 44100 : 48000;
        }

        void reset(int in, int out) {
            this.in = in;
            this.out = out;
            pos = 0;
            primed = false;
        }

        short[] run(short[] s) {
            if (in == out || s.length == 0) return s;
            int n = s.length / 2;
            double stepIn = (double) in / out;
            List<Short> o = new ArrayList<>();
            // positions in this buffer, -1 being the last sample of the one before
            while (pos < n - 1) {
                int i = (int) Math.floor(pos);
                double f = pos - i;
                short l0 = i < 0 ? lastL : s[i * 2], r0 = i < 0 ? lastR : s[i * 2 + 1];
                short l1 = s[(i + 1) * 2], r1 = s[(i + 1) * 2 + 1];
                if (i < 0 && !primed) {
                    l0 = l1;
                    r0 = r1;
                }
                o.add((short) Math.round(l0 + (l1 - l0) * f));
                o.add((short) Math.round(r0 + (r1 - r0) * f));
                pos += stepIn;
            }
            pos -= n;
            lastL = s[(n - 1) * 2];
            lastR = s[(n - 1) * 2 + 1];
            primed = true;
            short[] r = new short[o.size()];
            for (int i = 0; i < r.length; i++) r[i] = o.get(i);
            return r;
        }
    }

    /**
     * The picture re-encoded piece by piece by Media3 Transformer (the phone's encoder; scaled to the plan's size, a
     * halved rate's frames dropped; HDR kept in 10 bits or tone-mapped into SDR by OpenGL), each piece an MP4 of its
     * own read back here: its frames at the piece's place, its parameter sets in the init piece (and before the key
     * frame of a piece whose encoder said others).
     */
    private static final class VideoMade implements Lane {
        private final ConvertJob job;
        private final Context context;
        private final Probed probed;
        private final Convert.VideoOut v;
        private Fmp4.Track track;
        private byte[] params;
        private final ByteBuffer[] buf = new ByteBuffer[1];
        private final File dir;

        /** The picture subtitle track burnt in (the plan's burn); null: none. */
        private final Burn burn;

        VideoMade(ConvertJob job, Context c, Probed probed, Convert.VideoOut v) {
            this.job = job;
            this.context = c;
            this.probed = probed;
            this.v = v;
            dir = new File(c.getCacheDir(), "convert");
            int k = job.plan.burn;
            burn = k >= 0 && k < probed.subs.size() ? new Burn(c, probed, k) : null;
        }

        @Override
        public Fmp4.Track track() throws IOException {
            if (track == null) throw new IOException("no picture was made");
            return track;
        }

        @Override
        public void seek(double t) {
            // every piece is made on its own
        }

        @Override
        public List<Fmp4.Sample> read(double from, double end, boolean last) throws IOException {
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no room for the conversion");
            // past the end of the picture (a sound longer than it): nothing of it in this piece
            long vdurUs = probed.videoFormat != null && probed.videoFormat.containsKey(MediaFormat.KEY_DURATION)
                    ? probed.videoFormat.getLong(MediaFormat.KEY_DURATION) : 0;
            if (vdurUs > 0 && from >= vdurUs / 1e6 - 0.05) return new ArrayList<>();
            File out = new File(dir, Integer.toHexString(System.identityHashCode(this)) + "-" + Math.round(from * 1000) + ".mp4");
            File staged = staging() ? new File(dir, out.getName().replace(".mp4", "-in.mp4")) : null;
            try {
                Uri in = probed.uri;
                double at = from, to = last ? -1 : end;
                if (staged != null) {
                    double key = stage(from, last ? -1 : end, staged);
                    in = Uri.fromFile(staged);
                    at = from - key;
                    to = last ? -1 : end - key;
                }
                if (burn != null) burn.cover(from, last ? Double.MAX_VALUE : end);
                transform(in, at, to, out, from);
                return readBack(out, from);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                out.delete();
                //noinspection ResultOfMethodCallIgnored
                if (staged != null) staged.delete();
            }
        }

        /**
         * Whether the piece's picture is first copied out into an MP4 of its own: from a container Media3 clips badly
         * (an AVI or FLV does not seek where a clip starts: the export waits for samples that never come), so that
         * Transformer clips an MP4 instead.
         */
        private boolean staging() {
            String c = probed.probe.container;
            return !(c.equals("video/mp4") || c.equals("video/quicktime") || c.equals("video/x-matroska")
                    || c.equals("video/webm") || c.equals("audio/mp4"));
        }

        /**
         * The picture from the key frame at or before {@code from} to past {@code end} s (below 0: to the end), copied
         * into {@code into} (MediaMuxer), its times from that key frame; that key frame's time, s.
         */
        private double stage(double from, double end, File into) throws IOException {
            if (Build.VERSION.SDK_INT < 25) {
                // MediaMuxer takes frames out of order (B-frames) from Android 7.1 on
                throw new IOException("before Android 7.1 this phone cannot re-encode the picture of this kind of file");
            }
            MediaExtractorCompat ex = open(context, probed.uri);
            android.media.MediaMuxer mux = null;
            boolean started = false;
            try {
                ex.selectTrack(probed.video);
                ex.seekTo((long) (from * 1e6), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC);
                MediaFormat f = new MediaFormat();
                String mime = stringOf(probed.videoFormat, MediaFormat.KEY_MIME);
                f.setString(MediaFormat.KEY_MIME, mime);
                f.setInteger(MediaFormat.KEY_WIDTH, intOf(probed.videoFormat, MediaFormat.KEY_WIDTH, probed.probe.v.w));
                f.setInteger(MediaFormat.KEY_HEIGHT, intOf(probed.videoFormat, MediaFormat.KEY_HEIGHT, probed.probe.v.h));
                for (int k = 0; k < 3; k++) {
                    byte[] c = csd(probed.videoFormat, k);
                    if (c != null) f.setByteBuffer("csd-" + k, ByteBuffer.wrap(c));
                }
                if (!f.containsKey("csd-0") && probed.inBand != null) {
                    // the parameter sets of its first key frame: SPS in csd-0 and PPS in csd-1 (H.264), all in csd-0 (HEVC)
                    List<byte[]> sps = new ArrayList<>(), pps = new ArrayList<>();
                    boolean hevc = mime.equals(Convert.HEVC);
                    for (byte[] n : Fmp4.nals(probed.inBand)) {
                        if (n.length == 0) continue;
                        int t = hevc ? (n[0] >> 1) & 0x3f : n[0] & 0x1f;
                        if (hevc ? t >= 32 && t <= 34 : t == 7) sps.add(n);
                        else if (!hevc && t == 8) pps.add(n);
                    }
                    f.setByteBuffer("csd-0", ByteBuffer.wrap(startCodes(sps)));
                    if (!pps.isEmpty()) f.setByteBuffer("csd-1", ByteBuffer.wrap(startCodes(pps)));
                }
                for (String k : new String[]{MediaFormat.KEY_COLOR_STANDARD, MediaFormat.KEY_COLOR_TRANSFER,
                        MediaFormat.KEY_COLOR_RANGE}) {
                    int v = intOf(probed.videoFormat, k, 0);
                    if (v != 0) f.setInteger(k, v);
                }
                mux = new android.media.MediaMuxer(into.getPath(), android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                int track = mux.addTrack(f);
                if (probed.rotation != 0) mux.setOrientationHint(probed.rotation);
                mux.start();
                started = true;
                ByteBuffer b = ByteBuffer.allocate(1 << 20);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long key = -1, endUs = end < 0 ? Long.MAX_VALUE : (long) ((end + 1) * 1e6);
                while (true) {
                    long t = ex.getSampleTime();
                    if (t < 0) break;
                    boolean sync = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0;
                    if (key < 0 && !sync) {
                        ex.advance();
                        continue;
                    }
                    if (key < 0) key = t;
                    if (sync && t >= endUs) break;
                    int size = (int) Math.max(ex.getSampleSize(), 0);
                    if (b.capacity() < size) b = ByteBuffer.allocate(size);
                    b.clear();
                    int n = ex.readSampleData(b, 0);
                    if (n > 0 && t >= key) {
                        info.set(0, n, t - key, sync ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                        mux.writeSampleData(track, b, info);
                    }
                    ex.advance();
                }
                if (key < 0) throw new IOException("no key frame where the piece starts");
                return key / 1e6;
            } catch (RuntimeException e) {
                throw new IOException("its picture could not be copied out for re-encoding: " + e.getMessage(), e);
            } finally {
                ex.release();
                if (mux != null) {
                    try {
                        if (started) mux.stop();
                    } catch (RuntimeException ignored) {
                        // nothing was written
                    }
                    mux.release();
                }
            }
        }

        private static byte[] startCodes(List<byte[]> nals) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            for (byte[] n : nals) {
                o.write(0);
                o.write(0);
                o.write(0);
                o.write(1);
                o.write(n, 0, n.length);
            }
            return o.toByteArray();
        }

        /** The piece from {@code from} to {@code end} s of {@code in}, made into {@code out}; its film time {@code film} s. */
        private void transform(Uri in, double from, double end, File out, double film) throws IOException {
            MediaItem.ClippingConfiguration.Builder clip = new MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(Math.round(from * 1000));
            if (end > 0) clip.setEndPositionMs(Math.round(end * 1000));
            MediaItem item = new MediaItem.Builder().setUri(in).setClippingConfiguration(clip.build()).build();
            List<Effect> fx = new ArrayList<>();
            fx.add(Presentation.createForWidthAndHeight(v.w, v.h, Presentation.LAYOUT_SCALE_TO_FIT));
            double src = probed.probe.v.fps;
            if (src > 0 && v.fps < src * 0.75) fx.add(FrameDropEffect.createDefaultFrameDropEffect((float) v.fps));
            // the subtitles burnt in, scaled with the picture: drawn over it once it has its size
            if (burn != null) {
                fx.add(new OverlayEffect(Collections.<TextureOverlay>singletonList(
                        new BurnOverlay(burn, Math.round(film * 1e6), v.w, v.h))));
            }
            EditedMediaItem edited = new EditedMediaItem.Builder(item).setRemoveAudio(true)
                    .setEffects(new Effects(Collections.emptyList(), fx)).build();
            int hdr = v.toneMap ? Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL : Composition.HDR_MODE_KEEP_HDR;
            Composition comp = new Composition.Builder(new EditedMediaItemSequence.Builder(edited).build())
                    .setHdrMode(hdr).build();
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<String> error = new AtomicReference<>();
            AtomicReference<Transformer> running = new AtomicReference<>();
            Handler h = job.handler();
            h.post(() -> {
                try {
                    Transformer t = new Transformer.Builder(context)
                            .setLooper(h.getLooper())
                            .setVideoMimeType(v.codec)
                            .setPortraitEncodingEnabled(v.h > v.w)
                            .setEncoderFactory(new DefaultEncoderFactory.Builder(context)
                                    .setRequestedVideoEncoderSettings(new VideoEncoderSettings.Builder()
                                            .setBitrate(v.kbps * 1000).build())
                                    .setEnableFallback(true).build())
                            .addListener(new Transformer.Listener() {
                                @Override
                                public void onCompleted(Composition c, ExportResult r) {
                                    done.countDown();
                                }

                                @Override
                                public void onError(Composition c, ExportResult r, ExportException e) {
                                    error.set(e.getErrorCodeName() + ": " + e.getMessage());
                                    done.countDown();
                                }
                            }).build();
                    running.set(t);
                    t.start(comp, out.getPath());
                } catch (RuntimeException e) {
                    error.set(String.valueOf(e.getMessage()));
                    done.countDown();
                }
            });
            try {
                if (!done.await(120, TimeUnit.SECONDS)) {
                    h.post(() -> {
                        Transformer t = running.get();
                        if (t != null) t.cancel();
                    });
                    throw new IOException("the picture took too long to make");
                }
            } catch (InterruptedException e) {
                h.post(() -> {
                    Transformer t = running.get();
                    if (t != null) t.cancel();
                });
                throw new IOException("interrupted");
            }
            if (error.get() != null) throw new IOException("the picture could not be made: " + error.get());
        }

        private List<Fmp4.Sample> readBack(File f, double from) throws IOException {
            MediaExtractorCompat ex = new MediaExtractorCompat(context);
            try {
                ex.setDataSource(Uri.fromFile(f), 0);
                int vt = -1;
                for (int i = 0; i < ex.getTrackCount(); i++) {
                    if (stringOf(ex.getTrackFormat(i), MediaFormat.KEY_MIME).startsWith("video/")) vt = i;
                }
                if (vt < 0) throw new IOException("the made piece has no picture");
                MediaFormat fmt = ex.getTrackFormat(vt);
                ex.selectTrack(vt);
                String mime = stringOf(fmt, MediaFormat.KEY_MIME);
                byte[] c0 = csd(fmt, 0), c1 = csd(fmt, 1);
                byte[] mine = Fmp4.concat(c0 == null ? new byte[0] : c0, c1 == null ? new byte[0] : c1);
                boolean hevc = mime.equals(Convert.HEVC), nal = hevc || mime.equals(Convert.AVC);
                if (track == null) {
                    byte[] config;
                    String entry;
                    if (hevc) {
                        entry = "hvc1";
                        config = Fmp4.hvcC(c0, c1);
                    } else if (mime.equals(Convert.AVC)) {
                        entry = "avc1";
                        config = Fmp4.avcC(c0, c1);
                    } else if (mime.equals(Convert.AV1)) {
                        entry = "av01";
                        config = Fmp4.av1C(c0);
                    } else {
                        throw new IOException("the encoder made " + mime);
                    }
                    if (config == null) throw new IOException("the encoder's configuration could not be read");
                    int w = intOf(fmt, MediaFormat.KEY_WIDTH, v.w), hgt = intOf(fmt, MediaFormat.KEY_HEIGHT, v.h);
                    int rot = intOf(fmt, "rotation-degrees", 0);
                    Fmp4.Track t = new Fmp4.Track(true, entry, config, rot % 180 != 0 ? hgt : w, rot % 180 != 0 ? w : hgt,
                            0, 0, 90000);
                    t.rotation = rot;
                    int[] col = colours(fmt);
                    if (col[0] != 2 || col[1] != 2) t.colr = Fmp4.colr(col[0], col[1], col[2], col[3] == 1);
                    track = t;
                    params = mine;
                    Log.i(TAG, "made " + mime + " " + w + "x" + hgt + (col[1] == 16 || col[1] == 18 ? ", HDR" : ""));
                }
                // another encoder session's parameter sets: said before its key frame, in-band
                byte[] inBand = nal && !Arrays.equals(mine, params) ? mine : null;
                List<long[]> times = new ArrayList<>();
                List<byte[]> data = new ArrayList<>();
                List<Boolean> sync = new ArrayList<>();
                long base = (long) (from * 1e6);
                Raw r;
                while ((r = readRaw(ex, buf)) != null) {
                    byte[] d = r.data;
                    if (inBand != null && r.sync && times.isEmpty()) d = Fmp4.concat(inBand, Fmp4.annexB(d) ? d : toAnnexB(d));
                    times.add(new long[]{base + r.us});
                    data.add(nal ? Fmp4.lengthPrefixed(d, hevc) : d);
                    sync.add(r.sync);
                }
                return videoSamples(times, data, sync, v.fps);
            } finally {
                ex.release();
            }
        }

        private static byte[] toAnnexB(byte[] lp) {
            java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
            int i = 0;
            while (i + 4 <= lp.length) {
                int n = ((lp[i] & 0xff) << 24) | ((lp[i + 1] & 0xff) << 16) | ((lp[i + 2] & 0xff) << 8) | (lp[i + 3] & 0xff);
                i += 4;
                if (n < 0 || i + n > lp.length) break;
                o.write(0);
                o.write(0);
                o.write(0);
                o.write(1);
                o.write(lp, i, n);
                i += n;
            }
            return o.toByteArray();
        }

        @Override
        public void close() {
            if (burn != null) burn.close();
        }
    }

    // ---- subtitles (PROTOCOL.md 4b, "Subtitles of a converted film") ----

    /**
     * Media3's demuxers with each track's label (its title) told: MediaExtractorCompat's formats leave it out. By the
     * track's id (Format.id, MediaFormat's track-id).
     */
    private static final class Labelled implements ExtractorsFactory {
        private final ExtractorsFactory of;
        private final Map<String, String> labels;

        Labelled(ExtractorsFactory of, Map<String, String> labels) {
            this.of = of;
            this.labels = labels;
        }

        @Override
        public Extractor[] createExtractors() {
            return wrap(of.createExtractors());
        }

        @Override
        public Extractor[] createExtractors(Uri uri, Map<String, List<String>> headers) {
            return wrap(of.createExtractors(uri, headers));
        }

        private Extractor[] wrap(Extractor[] in) {
            Extractor[] out = new Extractor[in.length];
            for (int i = 0; i < in.length; i++) out[i] = new Told(in[i]);
            return out;
        }

        private final class Told implements Extractor {
            private final Extractor e;

            Told(Extractor e) {
                this.e = e;
            }

            @Override
            public boolean sniff(ExtractorInput input) throws IOException {
                return e.sniff(input);
            }

            @Override
            public void init(ExtractorOutput output) {
                e.init(new ExtractorOutput() {
                    @Override
                    public TrackOutput track(int id, int type) {
                        TrackOutput t = output.track(id, type);
                        return new TrackOutput() {
                            @Override
                            public void format(Format f) {
                                if (f.id != null && f.label != null) labels.put(f.id, f.label);
                                t.format(f);
                            }

                            @Override
                            public int sampleData(DataReader input, int length, boolean allowEnd, int part)
                                    throws IOException {
                                return t.sampleData(input, length, allowEnd, part);
                            }

                            @Override
                            public void sampleData(ParsableByteArray data, int length, int part) {
                                t.sampleData(data, length, part);
                            }

                            @Override
                            public void sampleMetadata(long timeUs, int flags, int size, int offset, CryptoData c) {
                                t.sampleMetadata(timeUs, flags, size, offset, c);
                            }

                            @Override
                            public void durationUs(long durationUs) {
                                t.durationUs(durationUs);
                            }
                        };
                    }

                    @Override
                    public void endTracks() {
                        output.endTracks();
                    }

                    @Override
                    public void seekMap(SeekMap seekMap) {
                        output.seekMap(seekMap);
                    }
                });
            }

            @Override
            public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
                return e.read(input, seekPosition);
            }

            @Override
            public void seek(long position, long timeUs) {
                e.seek(position, timeUs);
            }

            @Override
            public void release() {
                e.release();
            }

            @Override
            public Extractor getUnderlyingImplementation() {
                return e.getUnderlyingImplementation();
            }
        }
    }

    /** A text cue's text in WebVTT's markup: its bold, italic and underline as tags, the rest as text. */
    static String vttMarkup(CharSequence text) {
        if (!(text instanceof Spanned)) return Convert.vttEscape(String.valueOf(text));
        Spanned sp = (Spanned) text;
        StringBuilder out = new StringBuilder();
        int n = sp.length();
        String open = "";
        for (int i = 0; i <= n; i++) {
            // the tags that hold at character i, in one order: closed and opened where they change
            String want = "";
            if (i < n) {
                boolean b = false, it = false, u = false;
                for (Object o : sp.getSpans(i, i + 1, Object.class)) {
                    if (o instanceof StyleSpan) {
                        int st = ((StyleSpan) o).getStyle();
                        b |= (st & android.graphics.Typeface.BOLD) != 0;
                        it |= (st & android.graphics.Typeface.ITALIC) != 0;
                    } else if (o instanceof UnderlineSpan) {
                        u = true;
                    }
                }
                want = (b ? "b" : "") + (it ? "i" : "") + (u ? "u" : "");
            }
            if (!want.equals(open)) {
                for (int k = open.length() - 1; k >= 0; k--) out.append("</").append(open.charAt(k)).append('>');
                for (int k = 0; k < want.length(); k++) out.append('<').append(want.charAt(k)).append('>');
                open = want;
            }
            if (i < n) out.append(Convert.vttEscape(String.valueOf(sp.charAt(i))));
        }
        return out.toString();
    }

    /**
     * The subtitle tracks a conversion offers (text, as WebVTT) and sends beside it (pictures, each a Matroska file of
     * it alone), read in one pass over the film on a thread of their own, begun with the conversion; a read that
     * failed is begun again when next asked for.
     */
    private static final class Subtitles {
        private final Context context;
        private final Probed probed;
        private final Convert.Plan plan;
        private final Object lock = new Object();
        /** Each track's file by its place among the subtitle tracks; null: nothing in it (no file). */
        private Map<Integer, byte[]> made;
        private String failed;
        private boolean reading;
        private volatile boolean stopped;

        Subtitles(Context c, Probed probed, Convert.Plan plan) {
            this.context = c;
            this.probed = probed;
            this.plan = plan;
        }

        void start() {
            synchronized (lock) {
                if (reading || made != null || stopped) return;
                reading = true;
                failed = null;
            }
            Thread t = new Thread(() -> {
                Map<Integer, byte[]> got = null;
                String why = null;
                try {
                    got = read();
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    why = String.valueOf(e.getMessage());
                    Log.w(TAG, "subtitles not read: " + e);
                }
                synchronized (lock) {
                    made = got;
                    failed = why;
                    reading = false;
                    lock.notifyAll();
                }
            }, "luch-conv-subs");
            t.setDaemon(true);
            t.start();
        }

        void stop() {
            stopped = true;
        }

        /** Track {@code k}'s file, waiting up to {@code ms} for the read; NotYet when it is not read yet. */
        byte[] file(int k, long ms) throws IOException {
            if (stopped) throw new IOException("the conversion has ended");
            boolean again;
            synchronized (lock) {
                again = made == null && !reading;
            }
            if (again) start();
            long until = SystemClock.elapsedRealtime() + ms;
            synchronized (lock) {
                while (made == null) {
                    if (!reading && failed != null) throw new ShareServer.NotYet("the subtitles were not read: " + failed);
                    long left = until - SystemClock.elapsedRealtime();
                    if (left <= 0) throw new ShareServer.NotYet("the subtitles took too long to read");
                    try {
                        lock.wait(left);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
                byte[] b = made.get(k);
                if (b == null) throw new IOException("no such subtitles");
                return b;
            }
        }

        private Map<Integer, byte[]> read() throws IOException {
            Map<Integer, byte[]> out = new HashMap<>();
            if (!plan.subs.isEmpty()) texts(out);
            if (!plan.pics.isEmpty()) {
                try {
                    pictures(out);
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    // the picture tracks are no files; the text ones stay
                    if (stopped) throw e instanceof IOException ? (IOException) e : new IOException(e);
                    Log.w(TAG, "picture subtitles not read: " + e);
                }
            }
            return out;
        }

        /** Every offered text track as cues (Media3's own, parsed by its demuxers), then as WebVTT. */
        private void texts(Map<Integer, byte[]> out) throws IOException {
            MediaExtractorCompat ex = open(context, probed.uri);
            try {
                Map<Integer, Integer> byIndex = new HashMap<>();
                Map<Integer, List<Convert.TextCue>> cues = new HashMap<>();
                for (int k : plan.subs) {
                    int i = probed.subs.get(k);
                    ex.selectTrack(i);
                    byIndex.put(i, k);
                    cues.put(k, new ArrayList<>());
                }
                CueDecoder dec = new CueDecoder();
                ByteBuffer b = ByteBuffer.allocate(1 << 16);
                while (!stopped) {
                    long t = ex.getSampleTime();
                    if (t < 0) break;
                    Integer k = byIndex.get(ex.getSampleTrackIndex());
                    int size = (int) Math.max(ex.getSampleSize(), 0);
                    if (b.capacity() < size) b = ByteBuffer.allocate(size);
                    b.clear();
                    int n = ex.readSampleData(b, 0);
                    if (k != null && n > 0) {
                        byte[] d = new byte[n];
                        b.position(0);
                        b.get(d);
                        CuesWithTiming c;
                        try {
                            c = dec.decode(t, d, 0, n);
                        } catch (RuntimeException e) {
                            ex.advance();
                            continue;
                        }
                        StringBuilder text = new StringBuilder();
                        for (Cue cue : c.cues) {
                            if (cue.text == null) continue;
                            if (text.length() > 0) text.append('\n');
                            text.append(vttMarkup(cue.text));
                        }
                        long end = c.durationUs == C.TIME_UNSET || c.durationUs <= 0 ? -1 : c.startTimeUs + c.durationUs;
                        cues.get(k).add(new Convert.TextCue(c.startTimeUs, end, text.toString()));
                    }
                    ex.advance();
                }
                if (stopped) throw new IOException("the conversion has ended");
                for (Map.Entry<Integer, List<Convert.TextCue>> e : cues.entrySet()) {
                    out.put(e.getKey(), Convert.webvtt(e.getValue()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
            } finally {
                ex.release();
            }
        }

        /**
         * Every picture track sent beside, its packets as they are (the demuxers' own, unparsed) into a Matroska file
         * of it alone; one with nothing in it is no file.
         */
        private void pictures(Map<Integer, byte[]> out) throws IOException {
            MediaExtractorCompat ex = open(context, probed.uri,
                    new DefaultExtractorsFactory().setTextTrackTranscodingEnabled(false));
            try {
                Map<Integer, Integer> byIndex = new HashMap<>();
                Map<Integer, Mks> files = new HashMap<>();
                for (int k : plan.pics) {
                    int i = probed.subs.get(k);
                    MediaFormat f = ex.getTrackFormat(i);
                    Convert.SubTrack t = probed.probe.s.get(k);
                    if (!t.codec.equals(stringOf(f, MediaFormat.KEY_MIME))) {
                        Log.w(TAG, "subtitle track " + k + " is " + stringOf(f, MediaFormat.KEY_MIME) + " unparsed");
                        continue;
                    }
                    ex.selectTrack(i);
                    byIndex.put(i, k);
                    files.put(k, new Mks(t.codec, csd(f, 0), t.lang, t.title, t.isDefault, t.forced));
                }
                ByteBuffer b = ByteBuffer.allocate(1 << 16);
                while (!stopped && !files.isEmpty()) {
                    long t = ex.getSampleTime();
                    if (t < 0) break;
                    Integer k = byIndex.get(ex.getSampleTrackIndex());
                    int size = (int) Math.max(ex.getSampleSize(), 0);
                    if (b.capacity() < size) b = ByteBuffer.allocate(size);
                    b.clear();
                    int n = ex.readSampleData(b, 0);
                    if (k != null && n > 0) {
                        byte[] d = new byte[n];
                        b.position(0);
                        b.get(d);
                        files.get(k).add(t, d);
                    }
                    ex.advance();
                }
                if (stopped) throw new IOException("the conversion has ended");
                for (Map.Entry<Integer, Mks> e : files.entrySet()) {
                    if (e.getValue().size() == 0) continue;
                    try {
                        out.put(e.getKey(), e.getValue().bytes(Math.round(probed.probe.dur * 1e6)));
                    } catch (RuntimeException | OutOfMemoryError x) {
                        // one that could not be written is no file (404)
                        Log.w(TAG, "subtitle track " + e.getKey() + " not written: " + x);
                    }
                    e.setValue(new Mks(probed.probe.s.get(e.getKey()).codec, null, "", "", false, false));
                }
            } finally {
                ex.release();
            }
        }
    }

    /**
     * The picture subtitle track burnt into a re-encoded picture: its display sets read on a thread of their own (a
     * demuxer going on through the film, begun where the first piece is asked for, starting again a little before a
     * piece far from it), kept as Media3's encoded cues (their bitmaps compressed) by time. A piece waits a while for
     * what shows in it, then is made with what is known.
     */
    static final class Burn {
        /** How long a piece waits for its display sets. */
        private static final long WAIT_MS = 20_000;
        private final Context context;
        private final Probed probed;
        private final int index;
        /** Its format: PGS's colours want widening (BurnOverlay). */
        final String codec;
        /** What shows from each time on (an empty list clears), and until when where its packet says. */
        private final TreeMap<Long, byte[]> shown = new TreeMap<>();
        private final Map<Long, Long> until = new HashMap<>();
        /** What is read: from {@code lo} to {@code hi} us; the read's end; where it is asked to start again. */
        private long lo = -1, hi = -1, jump = -1;
        private boolean ended, closed;
        private Thread reader;

        Burn(Context c, Probed probed, int k) {
            this.context = c;
            this.probed = probed;
            this.index = probed.subs.get(k);
            this.codec = probed.probe.s.get(k).codec;
        }

        /** Waits (a while) until what shows from {@code from} to {@code end} s is read. */
        void cover(double from, double end) throws IOException {
            long fromUs = (long) (from * 1e6), endUs = end >= Double.MAX_VALUE / 2 ? Long.MAX_VALUE : (long) (end * 1e6);
            long untilMs = SystemClock.elapsedRealtime() + WAIT_MS;
            synchronized (this) {
                if (reader == null || lo < 0 || fromUs < lo || fromUs > hi + 30_000_000L) {
                    // a piece away from what is read: read from a little before it, what came before forgotten
                    jump = Math.max(0, fromUs - 10_000_000L);
                    lo = -1;
                    if (reader == null) {
                        reader = new Thread(this::read, "luch-conv-burn");
                        reader.setDaemon(true);
                        reader.start();
                    }
                    notifyAll();
                }
                // what is long past is not shown again this run
                while (!shown.isEmpty() && shown.firstKey() < fromUs - 60_000_000L && shown.higherKey(shown.firstKey()) != null
                        && shown.higherKey(shown.firstKey()) <= fromUs) {
                    until.remove(shown.pollFirstEntry().getKey());
                }
                while (!closed && !(lo >= 0 && lo <= fromUs && (hi > endUs || ended))) {
                    long left = untilMs - SystemClock.elapsedRealtime();
                    if (left <= 0) {
                        Log.w(TAG, "subtitles to burn in not read in time at " + from + " s: the piece without some");
                        return;
                    }
                    try {
                        wait(left);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted");
                    }
                }
            }
        }

        private void read() {
            MediaExtractorCompat ex = null;
            ByteBuffer b = ByteBuffer.allocate(1 << 16);
            try {
                while (true) {
                    long to;
                    synchronized (this) {
                        while (!closed && jump < 0 && ended) wait();
                        if (closed) return;
                        to = jump;
                        jump = -1;
                    }
                    if (to >= 0) {
                        if (ex != null) ex.release();
                        ex = open(context, probed.uri);
                        ex.selectTrack(index);
                        if (to > 0) ex.seekTo(to, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC);
                        synchronized (this) {
                            shown.clear();
                            until.clear();
                            lo = to;
                            hi = to;
                            ended = false;
                        }
                    }
                    long t = ex.getSampleTime();
                    if (t < 0) {
                        synchronized (this) {
                            ended = true;
                            notifyAll();
                        }
                        continue;
                    }
                    int size = (int) Math.max(ex.getSampleSize(), 0);
                    if (b.capacity() < size) b = ByteBuffer.allocate(size);
                    b.clear();
                    int n = ex.readSampleData(b, 0);
                    Long end = null;
                    byte[] d = null;
                    if (n > 0) {
                        d = new byte[n];
                        b.position(0);
                        b.get(d);
                        try {
                            CuesWithTiming c = new CueDecoder().decode(t, d, 0, n);
                            if (c.durationUs != C.TIME_UNSET && c.durationUs > 0) end = t + c.durationUs;
                        } catch (RuntimeException ignored) {
                            // read when drawn: nothing then
                        }
                    }
                    ex.advance();
                    synchronized (this) {
                        if (jump >= 0) continue;
                        if (d != null) {
                            shown.put(t, d);
                            if (end != null) until.put(t, end);
                        }
                        hi = Math.max(hi, t);
                        notifyAll();
                    }
                }
            } catch (IOException | RuntimeException | InterruptedException e) {
                Log.w(TAG, "subtitles to burn in not read: " + e);
                synchronized (this) {
                    ended = true;
                    notifyAll();
                }
            } finally {
                if (ex != null) ex.release();
            }
        }

        /** The packet whose cues show at {@code us} (its time, null when none) and their bytes. */
        synchronized Map.Entry<Long, byte[]> at(long us) {
            Map.Entry<Long, byte[]> e = shown.floorEntry(us);
            if (e == null || lo < 0 || e.getKey() < lo) return null;
            Long end = until.get(e.getKey());
            if (end != null && us >= end) return null;
            return e;
        }

        synchronized void close() {
            closed = true;
            notifyAll();
        }
    }

    /**
     * The burnt-in track drawn over each frame of a piece: its bitmaps where their cues put them, scaled to the frame
     * (made, after Presentation, {@code w}x{@code h}), as Media3's own subtitle view does; a frame of the piece starting
     * at {@code film} us of the film is at {@code film} plus its own time.
     */
    static final class BurnOverlay extends BitmapOverlay {
        private final Burn burn;
        private final long film;
        private final int w, h;
        private Bitmap blank, drawn;
        private long drawnFor = Long.MIN_VALUE;

        /**
         * PGS's palette is in video range (white Y 235), which Media3's parser turns into RGB as if in full range
         * (white 235, a grey): widened back, so that its white is the picture's (as luchd blends it).
         */
        private static android.graphics.ColorMatrixColorFilter pgsRange() {
            float k = 255f / 219f, off = -16f * 255f / 219f;
            return new android.graphics.ColorMatrixColorFilter(new float[]{
                    k, 0, 0, 0, off,
                    0, k, 0, 0, off,
                    0, 0, k, 0, off,
                    0, 0, 0, 1, 0});
        }

        BurnOverlay(Burn burn, long film, int w, int h) {
            this.burn = burn;
            this.film = film;
            this.w = Math.max(2, w);
            this.h = Math.max(2, h);
        }

        @Override
        public void release() throws androidx.media3.common.VideoFrameProcessingException {
            super.release();
            if (blank != null) blank.recycle();
            if (drawn != null) drawn.recycle();
            blank = null;
            drawn = null;
        }

        @Override
        public Bitmap getBitmap(long presentationTimeUs) {
            if (blank == null) blank = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Map.Entry<Long, byte[]> e = burn.at(film + presentationTimeUs);
            if (e == null) return blank;
            if (drawn != null && drawnFor == e.getKey()) return drawn;
            List<Cue> cues;
            try {
                cues = new CueDecoder().decode(e.getKey(), e.getValue(), 0, e.getValue().length).cues;
            } catch (RuntimeException ex) {
                return blank;
            }
            if (cues.isEmpty()) return blank;
            if (drawn == null) drawn = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            drawn.eraseColor(0);
            Canvas canvas = new Canvas(drawn);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
            if (burn.codec.equals("application/pgs")) paint.setColorFilter(pgsRange());
            for (Cue c : cues) {
                if (c.bitmap == null) continue;
                Rect r = place(c, w, h);
                if (r != null) canvas.drawBitmap(c.bitmap, null, r, paint);
            }
            drawnFor = e.getKey();
            return drawn;
        }
    }

    /** Where a bitmap cue goes on a {@code w}x{@code h} frame, as Media3's SubtitlePainter puts it; null: nowhere. */
    static Rect place(Cue c, int w, int h) {
        int bw = c.bitmap.getWidth(), bh = c.bitmap.getHeight();
        if (bw <= 0 || bh <= 0) return null;
        float size = c.size != Cue.DIMEN_UNSET ? c.size : (float) bw / w;
        int width = Math.round(w * size);
        int height = c.bitmapHeight != Cue.DIMEN_UNSET ? Math.round(h * c.bitmapHeight)
                : Math.round(width * ((float) bh / bw));
        float ax = w * (c.position != Cue.DIMEN_UNSET ? c.position : 0.5f);
        float ay = h * (c.line != Cue.DIMEN_UNSET && c.lineType == Cue.LINE_TYPE_FRACTION ? c.line : 0.9f);
        int pa = c.position != Cue.DIMEN_UNSET ? c.positionAnchor : Cue.ANCHOR_TYPE_MIDDLE;
        int la = c.line != Cue.DIMEN_UNSET && c.lineType == Cue.LINE_TYPE_FRACTION ? c.lineAnchor : Cue.ANCHOR_TYPE_END;
        int x = Math.round(pa == Cue.ANCHOR_TYPE_END ? ax - width : pa == Cue.ANCHOR_TYPE_MIDDLE ? ax - width / 2f : ax);
        int y = Math.round(la == Cue.ANCHOR_TYPE_END ? ay - height : la == Cue.ANCHOR_TYPE_MIDDLE ? ay - height / 2f : ay);
        return new Rect(x, y, x + width, y + height);
    }
}
