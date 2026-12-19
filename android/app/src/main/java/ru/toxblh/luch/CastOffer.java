// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The Cast Streaming session's setup on {@code urn:x-cast:com.google.cast.webrtc} (luchd's cast_stream/offer.rs; Open
 * Screen's {@code offer_messages.h}, {@code answer_messages.h}): the sender OFFERs every stream it could send, each
 * with its own SSRC, AES key and IV mask, codec, timebase and target playout delay; the receiver ANSWERs with the UDP
 * port to send to, the streams it takes ({@code sendIndexes}), their SSRCs on its side, and limits it wants kept
 * ({@code constraints}). Plain Java.
 */
final class CastOffer {
    static final String NS_WEBRTC = "urn:x-cast:com.google.cast.webrtc";
    /**
     * What Chrome sends whatever the codec, and what some Android TV receivers insist on (Open Screen's
     * {@code kVideoHackForAndroidTV}/{@code kAudioHackForAndroidTV}, crbug.com/631828).
     */
    static final int VIDEO_PAYLOAD_TYPE = 96, AUDIO_PAYLOAD_TYPE = 127;
    static final int VIDEO_CLOCK = 90_000, AUDIO_CLOCK = 48_000;
    /** Open Screen reads a targetDelay outside this as its default of 400 ms. */
    static final int MAX_DELAY_MS = 5000;
    static final String OPUS = "audio/opus", AAC = "audio/aac";
    /** The sound's bitrates offered (luch-proto's AUDIO_BPS for Opus, aac.rs's BPS). */
    static final int OPUS_BPS = 128_000, AAC_BPS = 128_000;

    private CastOffer() {
    }

    /** One stream we offer. */
    static final class Stream {
        final int index;
        /** The codec as Luch names it ("video/avc", ...), "audio/opus" or "audio/aac". */
        final String mime;
        /** 31 bits. */
        final long ssrc;
        final byte[] key, mask;

        Stream(int index, String mime, long ssrc, byte[] key, byte[] mask) {
            this.index = index;
            this.mime = mime;
            this.ssrc = ssrc;
            this.key = key;
            this.mask = mask;
        }

        boolean video() {
            return mime.startsWith("video/");
        }

        int payloadType() {
            return video() ? VIDEO_PAYLOAD_TYPE : AUDIO_PAYLOAD_TYPE;
        }

        int clock() {
            return video() ? VIDEO_CLOCK : AUDIO_CLOCK;
        }
    }

    /** Cast's name of a codec, null for one it has none for. */
    static String codecName(String mime) {
        switch (mime) {
            case "video/avc": return "h264";
            case "video/hevc": return "hevc";
            case "video/av01": return "av1";
            case "video/x-vnd.on2.vp9":
            case "video/vp9": return "vp9";
            case OPUS: return "opus";
            case AAC: return "aac";
            default: return null;
        }
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(java.util.Locale.ROOT, "%02x", x & 0xff));
        return s.toString();
    }

    /** The OFFER: {@code streams} (video ones {@code width}x{@code height}), each played {@code delayMs} after capture. */
    static JSONObject offer(long seq, List<Stream> streams, int width, int height, int fps, int kbps, int delayMs) {
        try {
            JSONArray supported = new JSONArray();
            for (Stream s : streams) {
                JSONObject v = new JSONObject()
                        .put("index", s.index).put("rtpProfile", "cast").put("rtpPayloadType", s.payloadType())
                        .put("ssrc", s.ssrc).put("targetDelay", Math.min(delayMs, MAX_DELAY_MS))
                        .put("aesKey", hex(s.key)).put("aesIvMask", hex(s.mask)).put("timeBase", "1/" + s.clock())
                        .put("codecName", codecName(s.mime) == null ? "" : codecName(s.mime))
                        .put("receiverRtcpEventLog", false)
                        .put("rtpExtensions", new JSONArray().put("adaptive_playout_delay"));
                if (s.video()) {
                    v.put("type", "video_source").put("maxFrameRate", fps + "000/1000").put("maxBitRate", kbps * 1000L)
                            .put("resolutions", new JSONArray().put(new JSONObject().put("width", width).put("height", height)));
                } else {
                    v.put("type", "audio_source").put("bitRate", AAC.equals(s.mime) ? AAC_BPS : OPUS_BPS)
                            .put("sampleRate", AUDIO_CLOCK).put("channels", 2);
                }
                supported.put(v);
            }
            return new JSONObject().put("type", "OFFER").put("seqNum", seq).put("offer", new JSONObject()
                    .put("castMode", "mirroring").put("receiverGetStatus", false).put("supportedStreams", supported));
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What the receiver took. */
    static final class Answer {
        int udpPort;
        /** Our stream indexes it takes, with its own SSRC for each (0 when it gives none): {index, ssrc}. */
        final List<long[]> taken = new ArrayList<>();
        /** The most it wants of the picture (bits per second, width, height) and of the delay; 0 for no limit. */
        long maxBps;
        int maxWidth, maxHeight, maxDelayMs;
        /** The receiver's refusal, null for an answer. */
        String refused;

        boolean takes(int index) {
            for (long[] t : taken) if (t[0] == index) return true;
            return false;
        }
    }

    /** The ANSWER to OFFER {@code seq}: null for any other message; {@link Answer#refused} set when it refused. */
    static Answer answer(JSONObject v, long seq) {
        if (!"ANSWER".equals(v.optString("type")) || v.optLong("seqNum", -1) != seq) return null;
        Answer a = new Answer();
        if (!"ok".equals(v.optString("result"))) {
            JSONObject e = v.optJSONObject("error");
            String why = e != null ? e.optString("description", "") : v.optString("error", "");
            a.refused = "the TV refused the stream: " + (why.isEmpty() ? "no reason given" : why);
            return a;
        }
        JSONObject an = v.optJSONObject("answer");
        if (an == null) an = new JSONObject();
        long port = an.optLong("udpPort", 0);
        if (port < 1 || port > 65535) {
            a.refused = "an ANSWER without a UDP port";
            return a;
        }
        a.udpPort = (int) port;
        JSONArray idx = an.optJSONArray("sendIndexes"), ssrcs = an.optJSONArray("ssrcs");
        for (int i = 0; idx != null && i < idx.length(); i++) {
            if (idx.opt(i) instanceof Number) {
                a.taken.add(new long[]{idx.optLong(i), ssrcs != null && i < ssrcs.length() ? ssrcs.optLong(i) : 0});
            }
        }
        JSONObject c = an.optJSONObject("constraints");
        JSONObject video = c == null ? null : c.optJSONObject("video");
        JSONObject audio = c == null ? null : c.optJSONObject("audio");
        if (video != null) {
            a.maxBps = Math.max(0, video.optLong("maxBitRate", 0));
            JSONObject d = video.optJSONObject("maxDimensions");
            if (d != null && d.has("width") && d.has("height")) {
                a.maxWidth = d.optInt("width");
                a.maxHeight = d.optInt("height");
            }
        }
        long delay = video != null && video.has("maxDelay") ? video.optLong("maxDelay")
                : audio != null && audio.has("maxDelay") ? audio.optLong("maxDelay") : 0;
        a.maxDelayMs = (int) Math.min(Math.max(0, delay), MAX_DELAY_MS);
        return a;
    }

    /** The biggest even size inside {@code maxW}x{@code maxH} (0: no limit) with the shape of {@code w}x{@code h}. */
    static int[] fit(int w, int h, int maxW, int maxH) {
        if (maxW > 0 && maxH > 0 && (w > maxW || h > maxH)) {
            double s = Math.min(maxW / (double) w, maxH / (double) h);
            return new int[]{Math.max(2, ((int) (w * s)) & ~1), Math.max(2, ((int) (h * s)) & ~1)};
        }
        return new int[]{w, h};
    }

    /**
     * The sound's codecs offered, best first, as luchd's {@code sound_offer}: Opus, then AAC; each only where the
     * phone has its encoder ({@code opus}, {@code aac}).
     */
    static List<String> soundOffer(boolean audio, boolean opus, boolean aac) {
        List<String> out = new ArrayList<>();
        if (!audio) return out;
        if (opus) out.add(OPUS);
        if (aac) out.add(AAC);
        return out;
    }

    /**
     * The picture's codecs offered: H.264 first, which every Cast receiver decodes, then HEVC where the phone encodes
     * it (ScreenSink's two; luchd offers AV1 too, from a computer's GPU).
     */
    static List<String> videoOffer(java.util.Collection<String> mimes) {
        List<String> out = new ArrayList<>();
        if (mimes.contains("video/avc")) out.add("video/avc");
        if (mimes.contains("video/hevc")) out.add("video/hevc");
        return out;
    }

    /** luch-proto's {@code kbps_for}: 20 Mbit/s at 1920x1080, growing with the square root of the pixels, never less. */
    static int kbpsFor(int w, int h) {
        double ratio = (w * (double) h) / (1920.0 * 1080.0);
        return (int) Math.max(20_000, 20_000 * Math.sqrt(ratio));
    }
}
