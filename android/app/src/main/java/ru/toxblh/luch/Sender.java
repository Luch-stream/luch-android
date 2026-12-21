// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Surface;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;

/**
 * This device showing its own screen on a receiver (a Steam Deck or a computer with luch-recv, a TV): the other direction
 * of Luch. The screen is captured with MediaProjection into a hardware encoder, and the access units go out as the packets
 * PROTOCOL.md section 4 describes. One session at a time; {@link #active()} also tells the receiving side to say "busy".
 */
final class Sender {
    /**
     * Outcomes the person is told of and the code has nothing to fix: the receiver or its person said no (Refused, an
     * error answer), or the network did not get there (the TV off, another network, a firewall). Not error reports.
     */
    static boolean expectedFailure(Throwable e) {
        return e instanceof Link.Refused || e instanceof Link.Failure || e instanceof LanRoute.InTheWay
                || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.ConnectException || e instanceof java.net.NoRouteToHostException
                || e instanceof java.net.UnknownHostException || e instanceof java.net.PortUnreachableException;
    }

    private static final String TAG = LuchService.TAG;
    static final int SHARD = 1376, HEADER = 24;
    /** DSCP in the TOS byte, as every Luch sender marks: CS5 for the picture, CS6 for the sound (Wi-Fi's video and
     *  voice queues; most phone Wi-Fi drivers take the queue from the top three bits). */
    static final int TOS_VIDEO = 40 << 2, TOS_AUDIO = 48 << 2;

    /** A socket for one kind of media, marked; the mark is a wish, the session goes on unmarked where it is refused. */
    static DatagramSocket media(int tos) throws java.net.SocketException {
        return media(tos, null);
    }

    /**
     * As {@link #media(int)}, bound to {@code local}, the control connection's own address (PROTOCOL.md 2): the
     * receiver takes media only from there, and a kernel's pick could be a temporary IPv6 address that rotates.
     */
    static DatagramSocket media(int tos, InetAddress local) throws java.net.SocketException {
        DatagramSocket s = local == null || local.isAnyLocalAddress() ? new DatagramSocket()
                : new DatagramSocket(new java.net.InetSocketAddress(local, 0));
        try {
            s.setTrafficClass(tos);
        } catch (java.net.SocketException e) {
            Log.w(TAG, "no traffic class " + tos + ": " + e);
        }
        return s;
    }
    private static final int MAX_LONG_SIDE = 1920;
    /**
     * An encoder that made frames and then none for this long is nudged (a still screen is repeated ten times only,
     * EncoderStall), again after each PROBE_MS with nothing; NUDGES unanswered with the screen on and it has broken.
     */
    private static final long STALL_MS = 5000, FIRST_MS = 3000, PROBE_MS = 2000;
    private static final int NUDGES = 3;
    /** How long a nudge leaves the display without its surface: none at all and it draws nothing. */
    static final long NUDGE_GAP_MS = 100;

    /** The mirror's figures of the last second, once a second to the receiver (protocol/schema/sender_stats.json). */
    static JSONObject senderStats(double rttMs, double hostMs, int fps, double mbps, String encoder, String res,
            String capture) throws JSONException {
        return new JSONObject().put("t", "sender_stats").put("rtt_ms", rttMs).put("host_ms", hostMs).put("fps", fps)
                .put("mbps", mbps).put("encoder", encoder).put("res", res).put("capture", capture);
    }

    /** A system property, through getprop, which every app may run: "" when unset. */
    static String getprop(String name) {
        try {
            Process p = new ProcessBuilder("getprop", name).redirectErrorStream(true).start();
            byte[] b = new byte[64];
            int n = p.getInputStream().read(b);
            p.destroy();
            return n <= 0 ? "" : new String(b, 0, n, "US-ASCII").trim();
        } catch (Exception e) {
            return "";
        }
    }

    static volatile Session current;

    private Sender() {
    }

    static boolean active() {
        Session s = current;
        return s != null && !s.ended;
    }

    /** The preference of "Watch the TV's heat"; off until chosen. */
    static final String WATCH_DEVICE = "watch_device";

    /** Whether a start asks the receiver for its heat badge (PROTOCOL.md 5). */
    static boolean watchDevice(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getBoolean(WATCH_DEVICE, false);
    }

    /** The sender's "Sound format": "auto", "opus" or "pcm" (chooseSound). */
    static final String SOUND_PREF = "sender_sound";

    static String soundPref(Context context) {
        return context.getSharedPreferences("luch", Context.MODE_PRIVATE).getString(SOUND_PREF, "auto");
    }

    /** Whether the receiver reads redundant copies of sound frames (hw.audio_red, PROTOCOL.md 4). */
    static boolean redundant(JSONObject welcome) {
        JSONObject hw = welcome == null ? null : welcome.optJSONObject("hw");
        return hw != null && hw.optBoolean("audio_red", false);
    }

    /**
     * The format of a session's sound ({@code pref} "auto", "opus" or "pcm"), or null for none: of the receiver's
     * hw.audio (PROTOCOL.md 5, best first; a receiver older than the list plays Opus), what this phone can send, raw
     * PCM always and Opus with an encoder ({@code opusEncoder}). Auto takes the first of them in the receiver's order;
     * a choice of the person is taken when the receiver plays it, else the other.
     */
    static String chooseSound(JSONObject welcome, String pref, boolean opusEncoder) {
        JSONObject hw = welcome.optJSONObject("hw");
        JSONArray list = hw == null ? null : hw.optJSONArray("audio");
        java.util.List<String> plays = new java.util.ArrayList<>();
        if (list == null) plays.add(MirrorSession.OPUS);
        for (int i = 0; list != null && i < list.length(); i++) {
            String f = list.optString(i);
            if (f.equals(MirrorSession.PCM) || f.equals(MirrorSession.OPUS) && opusEncoder) plays.add(f);
        }
        String asked = "opus".equals(pref) ? MirrorSession.OPUS : "pcm".equals(pref) ? MirrorSession.PCM : "";
        if (plays.contains(asked)) return asked;
        return plays.isEmpty() ? null : plays.get(0);
    }

    /** The figures of the last second, for the screen. */
    static final class Live {
        final String codec, res, encoder, peerName, peerAddress;
        final int fps, lost;
        final double mbps, rttMs, delayMs;
        final long sinceMs;

        Live(String codec, String res, String encoder, String peerName, String peerAddress, int fps, int lost, double mbps,
                double rttMs, double delayMs, long sinceMs) {
            this.codec = codec;
            this.res = res;
            this.encoder = encoder;
            this.peerName = peerName;
            this.peerAddress = peerAddress;
            this.fps = fps;
            this.lost = lost;
            this.mbps = mbps;
            this.rttMs = rttMs;
            this.delayMs = delayMs;
            this.sinceMs = sinceMs;
        }
    }

    /** Starts showing the screen on {@code to}; {@code codecPref} is "auto", "av1", "hevc" or "avc". */
    static synchronized Session begin(Context context, Luch.Receiver to, String codecPref, MediaProjection projection, boolean audio) {
        Session old = current;
        if (old != null) old.end("replaced");
        ScreenCapture.stopCurrent();   // the screen on a TV without Luch ends: one capture at a time
        Session s = new Session(context.getApplicationContext(), to, codecPref, projection, audio);
        current = s;
        Thread t = new Thread(s::run, "luch-sender");
        t.start();
        return s;
    }

    static void stop() {
        Session s = current;
        // the end message goes over the network: never on the thread that was clicked
        if (s != null) {
            Session next = s.movingTo;
            // a Stop during a move ends both sessions, and the move says nothing
            if (next != null && next.move != null) next.move.cancel();
            if (s.move != null) s.move.cancel();
            new Thread(() -> {
                if (next != null) next.end("stopped");
                s.end("stopped");
            }, "luch-sender-stop").start();
        }
    }

    /**
     * The kind of this phone's show on {@code receiverId} for "Move to" (Handover.moves, PROTOCOL.md 4p): "mirror"
     * (with its sound or not) while the screen is shown there, else null (nothing, still starting, or a move under
     * way).
     */
    static String movable(String receiverId) {
        Session s = current;
        if (s == null || s.ended || !s.letIn || s.movingTo != null || !s.to.id.equals(receiverId)) return null;
        return "mirror";
    }

    /** The ways this phone shows its screen to: a Luch receiver, and a browser with Luch's web receiver. */
    static final java.util.List<String> MIRROR_WAYS = java.util.Arrays.asList("luch", "browser");

    /**
     * "Move to ▸ {@code to}" for the screen (PROTOCOL.md 4p). The phone captures the screen once (one MediaProjection,
     * whose display Android 14 lets it make only once), so it holds one session: the new one is started on {@code to},
     * and right after its start is accepted the old one ends and hands it the capture; the move is taken once the new
     * TV shows its first picture. A refusal before the start is accepted leaves the old show as it was ("Still on");
     * one after it says the words without (the old show is gone). False when there is nothing to move.
     */
    static synchronized boolean move(Context context, Luch.Receiver to) {
        Session old = current;
        if (old == null || movable(old.to.id) == null || old.to.id.equals(to.id) || OtherTvs.isOther(to.id)) return false;
        Session s = new Session(old.context, to, old.pref, old.projection, old.wantAudio);
        s.movedFrom = old;
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        Context app = context.getApplicationContext();
        s.move = new ShowMove(old.to.name, to.name, new ShowMove.Actions() {
            @Override
            public void stopOld() {
                old.end("moved");
            }

            @Override
            public void stopNew() {
                s.end("move failed");
            }

            @Override
            public void say(String text) {
                String words = MoveWords.local(app, text, to.name, old.to.name);
                main.post(() -> android.widget.Toast.makeText(app, words, android.widget.Toast.LENGTH_LONG).show());
            }
        });
        old.movingTo = s;
        main.post(Luch::notifyListeners);   // the screen says it is moving
        new Thread(s::run, "luch-sender-move").start();
        return true;
    }

    /**
     * The encoder to use for {@code mime}, null for none: a hardware one first. AV1 only in hardware: Android's own AV1
     * encoder is software, far too slow for a screen at 60 frames a second.
     */
    static String encoderFor(String mime) {
        String any = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) continue;
            boolean types = false;
            for (String type : info.getSupportedTypes()) types |= type.equalsIgnoreCase(mime);
            if (!types) continue;
            if (Build.VERSION.SDK_INT >= 29) {
                if (info.isHardwareAccelerated() && !info.isSoftwareOnly()) return info.getName();
            }
            if (any == null) any = info.getName();
        }
        return Av1.MIME.equals(mime) ? null : any;
    }

    /** A software encoder for {@code mime} (Android's own, c2.android / OMX.google), null for none. */
    static String softwareEncoderFor(String mime) {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder()) continue;
            boolean types = false;
            for (String type : info.getSupportedTypes()) types |= type.equalsIgnoreCase(mime);
            if (!types) continue;
            String n = info.getName();
            boolean soft = Build.VERSION.SDK_INT >= 29 ? info.isSoftwareOnly()
                    : n.startsWith("OMX.google.") || n.startsWith("c2.android.");
            if (soft) return n;
        }
        return null;
    }

    private static volatile Boolean av1Encoder;

    /** Whether this phone has a hardware AV1 encoder; looked up once (the status screen asks at every redraw). */
    static boolean canSendAv1() {
        Boolean b = av1Encoder;
        if (b == null) av1Encoder = b = encoderFor(Av1.MIME) != null;
        return b;
    }

    /** What the receiver is sent in each choice: AV1 first, the most compression for the bits. */
    private static final String[] CODECS = {Av1.MIME, "video/hevc", "video/avc"};

    /**
     * The codec of a session ({@code pref} "auto", "av1", "hevc" or "avc"), of those both ends have: the receiver's
     * hardware decoders ("decoders" in its welcome; an older receiver without the list takes H.264) and this phone's
     * encoders ({@code encodable}). Auto: the receiver's measured best (bench "prefer", PROTOCOL.md 5), else AV1, HEVC,
     * H.264 in that order.
     */
    static String chooseCodec(JSONObject welcome, String pref, java.util.Set<String> encodable) {
        JSONArray dec = welcome.optJSONArray("decoders");
        java.util.Set<String> both = new java.util.HashSet<>();
        for (String m : CODECS) {
            boolean rx = false;
            for (int i = 0; dec != null && i < dec.length(); i++) rx |= m.equals(dec.optString(i));
            if (dec == null && m.equals("video/avc")) rx = true;
            if (rx && encodable.contains(m)) both.add(m);
        }
        String asked = "av1".equals(pref) ? Av1.MIME : "hevc".equals(pref) ? "video/hevc" : "avc".equals(pref) ? "video/avc" : "";
        if (both.contains(asked)) return asked;
        JSONObject bench = welcome.optJSONObject("bench");
        String prefer = bench == null ? "" : bench.optString("prefer");
        if (both.contains(prefer)) return prefer;
        for (String m : CODECS) if (both.contains(m)) return m;
        return "video/avc";
    }

    /** The codecs both ends have (see {@link #chooseCodec}), in {@link #CODECS} order: where a refused encoder falls back. */
    static java.util.List<String> usable(JSONObject welcome, java.util.Set<String> encodable) {
        JSONArray dec = welcome.optJSONArray("decoders");
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String m : CODECS) {
            boolean rx = dec == null && m.equals("video/avc");
            for (int i = 0; dec != null && i < dec.length(); i++) rx |= m.equals(dec.optString(i));
            if (rx && encodable.contains(m)) out.add(m);
        }
        return out;
    }

    /** One way to make the encoder: a codec, a size, and whether the optional keys go in ({@link #makeEncoder}). */
    static final class Plan {
        final String mime;
        final int w, h;
        final boolean extras;
        /** The colour keys (BT.709, limited range) go in too: a step of their own, so one an encoder refuses does not
         * take CBR and the low-latency keys with it. */
        final boolean color;
        /** Android's own encoder, not the phone's hardware one. */
        final boolean software;
        /** Pictures a second (FrameRate.pick, by {@link #rated}): 60 until rated. */
        int fps = FrameRate.DEFAULT;
        /** The most a second the encoder is given when the screen draws faster than {@link #fps}; 0: as it draws. */
        int cap;

        Plan(String mime, int w, int h, boolean extras) {
            this(mime, w, h, extras, false, false);
        }

        Plan(String mime, int w, int h, boolean extras, boolean color, boolean software) {
            this.mime = mime;
            this.w = w;
            this.h = h;
            this.extras = extras;
            this.color = color;
            this.software = software;
        }

        @Override
        public String toString() {
            return mime + " " + w + "x" + h + (software ? " in software" : !extras ? " without the optional keys"
                    : color ? "" : " without the colour keys");
        }
    }

    /**
     * What to try, in order, until an encoder takes it: some refuse a format with no word of why (a Samsung S20 FE's
     * HEVC encoder, IllegalArgumentException). The codec chosen first, then the same without the optional keys, then
     * smaller; then each other codec of {@code usable} the same way; only when every hardware way failed, H.264 in
     * Android's own software encoder, at the smaller size (slow, but the screen is shown).
     */
    static java.util.List<Plan> ladder(String first, java.util.List<String> usable, int w, int h) {
        java.util.List<String> codecs = new java.util.ArrayList<>();
        codecs.add(first);
        for (String m : usable) if (!codecs.contains(m)) codecs.add(m);
        int[] small = shrink(w, h, 1280);
        java.util.List<Plan> out = new java.util.ArrayList<>();
        for (String m : codecs) {
            out.add(new Plan(m, w, h, true, true, false));
            out.add(new Plan(m, w, h, true));
            out.add(new Plan(m, w, h, false));
            if (small[0] != w || small[1] != h) out.add(new Plan(m, small[0], small[1], false));
        }
        if (codecs.contains("video/avc")) out.add(new Plan("video/avc", small[0], small[1], false, false, true));
        return out;
    }

    /**
     * {@code plans} with each one's rate (PROTOCOL.md 5, "Frame rate"): what the receiver of {@code welcome}, this
     * phone's screen ({@code screenHz}, 0: unknown), the plan's encoder ({@code encoderMax}) and the person
     * ({@code chosen}, 0: Auto) all go at; the encoder is held to it when the screen draws faster.
     */
    static java.util.List<Plan> rated(java.util.List<Plan> plans, JSONObject welcome, int screenHz, int chosen,
                                      EncoderMax encoderMax) {
        for (Plan p : plans) {
            p.fps = FrameRate.pick(welcome, p.mime, p.w, p.h, screenHz, encoderMax.of(p), chosen);
            p.cap = screenHz > p.fps ? p.fps : 0;
        }
        return plans;
    }

    /** The most a second a plan's encoder makes (FrameRate.encoderMax on a phone, a number in the tests). */
    interface EncoderMax {
        int of(Plan p);
    }

    /** A size with the same proportions, the long side at most {@code longSide}, both sides a multiple of 16. */
    static int[] shrink(int w, int h, int longSide) {
        double k = Math.min(1.0, longSide / (double) Math.max(w, h));
        return new int[] {Math.max(16, ((int) (w * k)) / 16 * 16), Math.max(16, ((int) (h * k)) / 16 * 16)};
    }

    /** What an encoder says it takes, for the log when it refuses a format: sizes, alignment, rates, bit rates, CBR. */
    static String caps(String name, String mime) {
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.getName().equals(name)) continue;
                MediaCodecInfo.CodecCapabilities c = info.getCapabilitiesForType(mime);
                MediaCodecInfo.VideoCapabilities v = c.getVideoCapabilities();
                MediaCodecInfo.EncoderCapabilities e = c.getEncoderCapabilities();
                return "widths " + v.getSupportedWidths() + ", heights " + v.getSupportedHeights() + ", align "
                        + v.getWidthAlignment() + "x" + v.getHeightAlignment() + ", fps " + v.getSupportedFrameRates()
                        + ", bit rates " + v.getBitrateRange() + ", CBR "
                        + e.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            }
        } catch (RuntimeException ignored) {
        }
        return "no capabilities";
    }

    /** The codecs this phone can send, for {@link #chooseCodec}. */
    static java.util.Set<String> encodable() {
        java.util.Set<String> out = new java.util.HashSet<>();
        for (String m : CODECS) if (encoderFor(m) != null) out.add(m);
        return out;
    }

    /**
     * An encoder's output as the frame that goes out (PROTOCOL.md 4, video): a key frame carries what the decoder
     * starts from, H.264's and HEVC's parameter sets or AV1's sequence header, taken from the codec-config buffer
     * ({@code config}) when the encoder did not put it in the frame itself.
     */
    static byte[] accessUnit(String mime, byte[] data, boolean key, byte[] config) {
        if (!key || config == null) return data;
        if (Av1.MIME.equals(mime)) return Av1.withSequenceHeader(data, Av1.configObus(config));
        return startsWithParameterSets(data, mime) ? data : concat(config, data);
    }

    /** An access unit that already opens with a parameter set (H.264 SPS = 7, HEVC VPS = 32). */
    private static boolean startsWithParameterSets(byte[] d, String mime) {
        int i = d.length > 4 && d[2] == 0 ? 4 : 3;
        if (d.length <= i) return false;
        return mime.equals("video/hevc") ? ((d[i] >> 1) & 0x3F) == 32 : (d[i] & 0x1F) == 7;
    }

    /**
     * The picture's colour for the start (PROTOCOL.md 4, the rule all senders share): a phone's screen comes from
     * MediaProjection in SDR, so BT.709 always.
     */
    static JSONObject color(JSONObject welcome, String mime) {
        return StreamColor.choose(welcome, mime, java.util.Collections.<String>emptyList(),
                java.util.Collections.<String>emptyList()).color.json();
    }

    /**
     * A mirror start, the first or a later one (a new size, a step down the ladder), before its sound: the codec and
     * size an encoder took, the rate, the colour.
     */
    static JSONObject mirrorStart(Plan p, JSONObject welcome) throws org.json.JSONException {
        return new JSONObject().put("t", "start").put("mode", "mirror").put("video", new JSONObject()
                .put("codec", p.mime).put("width", p.w).put("height", p.h).put("fps", p.fps)
                .put("color", color(welcome, p.mime)));
    }

    /**
     * A frame's timestamp, never at or before the last one sent: an encoder taking over with no new start goes on
     * in the same stream, and its timestamps come from the same screen clock, but nothing may go backwards.
     */
    static long laterPts(long last, long pts) {
        return pts > last ? pts : last + 1;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    /**
     * The encoder of a session, configured, not started: a screen's frames from a Surface, CBR, an IDR only when the
     * receiver asks for one (a minute's interval otherwise), the low-latency keys. Null when this phone has none.
     */
    static MediaCodec makeEncoder(String mime, int w, int h, int fps) throws IOException {
        String name = encoderFor(mime);
        return name == null ? null : makeEncoder(name, mime, w, h, fps);
    }

    /** As {@link #makeEncoder(String, int, int, int)} with the encoder {@code name}. */
    static MediaCodec makeEncoder(String name, String mime, int w, int h, int fps) throws IOException {
        return makeEncoder(name, mime, w, h, fps, true, true);
    }

    /**
     * As {@link #makeEncoder(String, String, int, int, int)}; without {@code extras}, only what every encoder takes:
     * no CBR, no low-latency, priority or parameter-set keys, which some encoders refuse; {@code color}: the colour
     * keys (BT.709, limited range, Android 7+), tried on their own so a refusal costs only them.
     */
    static MediaCodec makeEncoder(String name, String mime, int w, int h, int fps, boolean extras, boolean color)
            throws IOException {
        return makeEncoder(name, mime, w, h, fps, extras, color, null, 0, 0);
    }

    /**
     * As {@link #makeEncoder(String, String, int, int, int, boolean, boolean)}, for a TV without Luch that was promised
     * an H.264 profile ({@code avcProfile}, {@link ScreenProfile}; null: the encoder's own) and wants a key frame at
     * least every {@code keyEveryMs} (0: only when asked).
     */
    static MediaCodec makeEncoder(String name, String mime, int w, int h, int fps, boolean extras, boolean color,
                                  String avcProfile, int keyEveryMs) throws IOException {
        return makeEncoder(name, mime, w, h, fps, extras, color, avcProfile, keyEveryMs, 0);
    }

    /**
     * As {@link #makeEncoder(String, String, int, int, int, boolean, boolean, String, int)}, given at most
     * {@code capFps} pictures a second (Android 10+; 0: every one the screen draws): a 120 Hz screen for a 60 Hz TV.
     */
    static MediaCodec makeEncoder(String name, String mime, int w, int h, int fps, boolean extras, boolean color,
                                  String avcProfile, int keyEveryMs, int capFps) throws IOException {
        MediaFormat f = format(mime, w, h, fps, capFps, Build.VERSION.SDK_INT);
        // an IDR when the receiver asks, not on a timer (a minute), unless the TV wants them in time: in seconds, so
        // the same at any rate
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, keyFrameSeconds(keyEveryMs));
        int[] pl = MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)
                ? avcProfileLevel(avcProfile, w, h, fps, Build.VERSION.SDK_INT) : null;
        if (pl != null && Build.VERSION.SDK_INT >= 23) {
            f.setInteger(MediaFormat.KEY_PROFILE, pl[0]);
            f.setInteger(MediaFormat.KEY_LEVEL, pl[1]);
        }
        f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);   // a still screen still sends something
        // AV1: no frames held back for later (hidden reference frames), as "no B-frames" for the others
        if (Build.VERSION.SDK_INT >= 29 && Av1.MIME.equals(mime)) f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        if (extras) {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            // AV1 encoders refuse the key (configure fails on Android's own): accessUnit puts the sequence header in
            if (!Av1.MIME.equals(mime)) f.setInteger("prepend-sps-pps-to-idr-frames", 1);
            if (Build.VERSION.SDK_INT >= 23) f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        // The screen is SDR (MediaProjection): BT.709, limited range, said in the stream's VUI as in the start.
        if (color && Build.VERSION.SDK_INT >= 24) {
            for (java.util.Map.Entry<String, Integer> k : StreamColor.SDR.formatKeys().entrySet()) {
                f.setInteger(k.getKey(), k.getValue());
            }
        }
        MediaCodec e = MediaCodec.createByCodecName(name);
        try {
            e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        } catch (RuntimeException failed) {
            e.release();
            throw failed;
        }
        return e;
    }

    /**
     * The format's rate keys: the bit rate (12 Mbit/s, more above 60 a second: FrameRate.bitRateAt), the rate, and
     * on Android 10+ the most pictures the encoder is given ({@code capFps}, 0: none).
     */
    static MediaFormat format(String mime, int w, int h, int fps, int capFps, int sdk) {
        MediaFormat f = MediaFormat.createVideoFormat(mime, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, FrameRate.bitRateAt(12_000_000, fps));
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        if (capFps > 0 && sdk >= 29) f.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, capFps);
        return f;
    }

    /** KEY_I_FRAME_INTERVAL for a key frame at least every {@code everyMs} (whole seconds, at least 1); 60 for 0. */
    static int keyFrameSeconds(int everyMs) {
        return everyMs > 0 ? Math.max(1, everyMs / 1000) : 60;
    }

    /**
     * KEY_PROFILE and KEY_LEVEL for a {@link ScreenProfile}'s H.264 profile at this size and rate: the lowest level
     * that holds them (H.264 Table A-1, frame size and macroblocks a second, from 3.1). Null: none set (no profile or
     * one not known here, or before Android 6, which has no KEY_LEVEL). Constrained Baseline has its own value from
     * Android 8.1; before, Baseline, which Android's encoders make without its extra tools anyway.
     */
    static int[] avcProfileLevel(String profile, int w, int h, int fps, int sdk) {
        if (profile == null || sdk < 23) return null;
        int p;
        if ("high".equals(profile)) p = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
        else if ("constrained_baseline".equals(profile)) {
            p = sdk >= 27 ? MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline
                    : MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
        } else return null;
        long fs = (long) ((w + 15) / 16) * ((h + 15) / 16), mbps = fs * Math.max(1, fps);
        long[][] table = {
                {3600, 108_000, MediaCodecInfo.CodecProfileLevel.AVCLevel31},
                {5120, 216_000, MediaCodecInfo.CodecProfileLevel.AVCLevel32},
                {8192, 245_760, MediaCodecInfo.CodecProfileLevel.AVCLevel4},
                {8704, 522_240, MediaCodecInfo.CodecProfileLevel.AVCLevel42},
                {22_080, 589_824, MediaCodecInfo.CodecProfileLevel.AVCLevel5},
                {36_864, 983_040, MediaCodecInfo.CodecProfileLevel.AVCLevel51},
        };
        int level = MediaCodecInfo.CodecProfileLevel.AVCLevel52;
        for (long[] t : table) {
            if (fs <= t[0] && mbps <= t[1]) {
                level = (int) t[2];
                break;
            }
        }
        return new int[] {p, level};
    }

    /** Where {@link #frame} puts each packet: the first {@code length} bytes of its buffer. */
    interface Packets {
        void send(int length) throws IOException;
    }

    /**
     * One access unit as the packets of PROTOCOL.md 4, each built in {@code packet} (HEADER + SHARD bytes) and handed
     * to {@code out}; over TLS ({@code c}) the frame is sealed as a whole first, the tag at its end.
     */
    static void frame(byte[] packet, MediaCrypt c, int seq, boolean key, long pts, int host, byte[] data, Packets out)
            throws IOException {
        int len = c == null ? data.length : data.length + MediaCrypt.TAG_BYTES;
        int shards = Math.max(1, (len + SHARD - 1) / SHARD);
        ByteBuffer.wrap(packet).put((byte) 1).put((byte) (key ? 1 : 0)).putShort((short) 0).putShort((short) shards)
                .putShort((short) 0).putInt(seq).putInt((int) (pts & 0xFFFFFFFFL)).putInt(len).putShort((short) host)
                .putShort((short) 0);
        byte[] wire = data;
        if (c != null) {
            try {
                wire = c.seal(1, seq & 0xFFFFFFFFL, MediaCrypt.aad(packet, 0), data);
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException(e);
            }
        }
        for (int k = 0; k < shards; k++) {
            int off = k * SHARD, n = Math.min(SHARD, wire.length - off);
            ByteBuffer.wrap(packet).putShort(2, (short) k);
            System.arraycopy(wire, off, packet, HEADER, n);
            out.send(HEADER + n);
        }
    }

    static final class Session {
        private final Context context;
        final Luch.Receiver to;
        private final String pref;
        private final MediaProjection projection;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final long startedAt = SystemClock.elapsedRealtime();
        volatile boolean ended;
        volatile Live live;
        volatile String error = "";
        /** The receiver's welcome, and whether it let this connection in (it answered the start): a report asks it then. */
        volatile JSONObject welcome;
        volatile boolean letIn;
        /** The "logs" and "error" lines while a report waits for the receiver's log; null otherwise. */
        private volatile java.util.concurrent.BlockingQueue<JSONObject> logLines;
        private final Object logLock = new Object();

        /** The control connection: paired over TLS when the receiver can, so the TV asks only once (Link). */
        private volatile Link control;
        /** The media key of the session over TLS (PROTOCOL.md 4, sealed media); null on the plain port. */
        private volatile MediaCrypt crypt;
        /** The receiver's input (PROTOCOL.md 4i), from the welcome on; null before. */
        private volatile SenderInput input;
        private volatile InetAddress peer;
        /** The picture's socket, and the sound's own: each with its class, so Wi-Fi queues them apart. */
        private DatagramSocket udp, soundUdp;
        /** The radio out of power save while the phone sends (WifiHold). */
        private volatile WifiHold wifi;
        private VirtualDisplay display;
        private MediaCodec encoder;
        /** The input of {@link #encoder}, where the virtual display draws. */
        private Surface encoderInput;
        private volatile boolean wantKey;
        private volatile double rtt;
        /** The show's round trips, ms (its pings over the control connection), for what is said after it. */
        private final java.util.List<Double> rtts = new java.util.ArrayList<>();
        /** The VPN when the control connection was made, and whether that connection is on its tunnel (VpnPath). */
        private volatile VpnPath.State vpn = VpnPath.NONE;
        private volatile boolean throughVpn;
        private volatile int rxLost;
        private volatile double rxDecodeMs;
        private long pingSentAt;
        private int pingN;
        private int seq;
        /** The last frame's timestamp sent (laterPts), -1 before the first. */
        private long lastPts = -1;
        private byte[] config;
        private volatile int readyPort;
        private final boolean wantAudio;
        /** The session's sound format (chooseSound), null for none. */
        private volatile String sound;
        private volatile int audioPort;
        private AudioFeed feed;
        private volatile int[] pendingSize;
        private int[] currentSize;
        /** The show's encoders, down its ladder: the codec chosen and the others both ends have (talk). */
        private EncoderLadder<Opened> encoders;
        private String chosen;
        private java.util.List<String> codecs;
        /** A debug build's test switch (EncoderLadder.failAfter): each encoder breaks after so many frames. */
        private int failAfter = -1;
        private int dpi;
        private DisplayManager.DisplayListener rotation;
        /**
         * Android 14+: the person shared one app, and it is not on the phone's screen now (MediaProjection's
         * onCapturedContentVisibilityChanged): nothing new is drawn, the sound goes on. The TV is told in sender_stats.
         */
        private volatile boolean contentHidden;
        /** When the shared app last left the screen (uptime ms), 0 while it is shown. */
        private volatile long hiddenAt;
        /** A move of this show to another TV under way (PROTOCOL.md 4p): the session to that TV. */
        volatile Session movingTo;
        /** A session moved here from {@code movedFrom}, and the move; null for a show started here. */
        private Session movedFrom;
        private ShowMove move;
        /** What tells this session the capture ended; taken back when it hands the capture over. */
        private MediaProjection.Callback projectionEnd;
        /** This session gave its capture to the one it moved to: the capture and the service go on. */
        private volatile boolean handedOver;
        /** A moved session took the capture over: from then on it is this session's to stop. */
        private volatile boolean tookOver;

        Session(Context context, Luch.Receiver to, String pref, MediaProjection projection, boolean audio) {
            this.wantAudio = audio && AudioFeed.possible(context);
            this.context = context;
            this.to = to;
            this.pref = pref;
            this.projection = projection;
        }

        void end(String why) {
            synchronized (this) {
                if (ended) return;
                ended = true;
            }
            ShowMove m = move;
            // a move that ends before the new TV showed a picture: the move's words (4p)
            if (m != null && !m.over()) m.failed(null);
            Session next = movingTo;
            if (next != null && next.move != null) {
                // ended before the hand-over: the capture goes with it, so the move cannot go on (no "Still on")
                next.move.oldGone();
                next.end("the old show ended");
            }
            // the projection and the buttons call this on the main thread; the goodbye goes over the network
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                new Thread(() -> finish(why), "luch-sender-end").start();
            } else {
                finish(why);
            }
        }

        private void finish(String why) {
            Log.i(TAG, "sender ended: " + why);
            if (!handedOver) afterShow();
            ShowMove m = move;
            try {
                // a TV that refused a move's start never took it: a stop would end what it shows for someone else (4p)
                if (ShowMove.stopOnEnd(m)) send(new JSONObject().put("t", "stop"));
                send(new JSONObject().put("t", "bye"));
            } catch (JSONException | IOException ignored) {
            }
            // handed over, the phone stays quiet: the next session's sound goes on to the new TV
            if (feed != null) feed.stop(!handedOver);
            SenderInput in = input;
            if (in != null) in.stop();
            Link l = control;
            if (l != null) l.close();
            if (udp != null) udp.close();
            if (soundUdp != null) soundUdp.close();
            WifiHold w = wifi;
            if (w != null) w.release();
            if (rotation != null) {
                ((DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(rotation);
            }
            VirtualDisplay d;
            synchronized (this) {
                d = display;
                display = null;
            }
            try {
                if (d != null) d.release();
            } catch (RuntimeException ignored) {
            }
            MediaCodec e = encoder;
            if (e != null) {
                try {
                    e.stop();
                } catch (RuntimeException ignored) {
                }
                e.release();
            }
            if (handedOver) {
                // the capture is the next session's now: it goes on, and so does the service
                MediaProjection.Callback cb = projectionEnd;
                if (cb != null) {
                    try {
                        projection.unregisterCallback(cb);
                    } catch (RuntimeException ignored) {
                    }
                }
                main.post(Luch::notifyListeners);
                return;
            }
            Session from = movedFrom;
            if (from != null && !tookOver) {
                // a move that did not take over: the capture stays the old session's, which may be moved again
                if (from.movingTo == this) from.movingTo = null;
                main.post(Luch::notifyListeners);
                return;
            }
            try {
                projection.stop();
            } catch (RuntimeException ignored) {
            }
            main.post(() -> {
                // a show started meanwhile (another session, a TV without Luch) runs in the same service
                if (!Sender.active() && !ScreenCapture.active()) {
                    context.stopService(new android.content.Intent(context, SenderService.class));
                }
                Luch.notifyListeners();
            });
        }

        /**
         * Gives this session's capture to {@code next}, the session the show moved to, once the new TV accepted its
         * start: the old TV is told stop and this session ends, keeping the projection and the service; its virtual
         * display (null when there was none) now draws for {@code next}.
         */
        private VirtualDisplay handOver(Session next) throws IOException {
            VirtualDisplay d;
            synchronized (this) {
                // at once with the end: a session that ended on its own meanwhile has nothing to give
                if (ended) throw new IOException("the old show ended meanwhile");
                ended = true;
                handedOver = true;
                d = display;
                display = null;
            }
            if (d != null) {
                try {
                    d.setSurface(null);
                } catch (RuntimeException broken) {
                    // released under it: the next session makes its own
                    try {
                        d.release();
                    } catch (RuntimeException ignored) {
                    }
                    d = null;
                }
            }
            finish("moved to " + next.to.name);
            return d;
        }

        private void send(JSONObject o) throws IOException {
            Link l = control;
            if (l != null) l.send(o);
        }

        private void run() {
            try {
                talk();
            } catch (Exception e) {
                ShowMove m = move;
                if (m != null && !m.over() && !ended) {
                    // the move's words, not a show's failure: the old show as it was while it still is (4p)
                    Log.i(TAG, "sender move to " + to.name + " failed: " + e);
                    m.failed(e instanceof Link.Failure ? ((Link.Failure) e).detail
                            : e instanceof Link.Refused ? e.getMessage() : null);
                    end("move failed");
                    return;
                }
                if (ended) {
                    // Ended meanwhile (Stop, the projection's end): the encoder and socket released under this
                    // thread throw, which is the end itself, not a failure (LUCH-11, LUCH-21, LUCH-1U, LUCH-1O).
                    Log.i(TAG, "sender: after the end: " + e);
                    return;
                }
                error = String.valueOf(e.getMessage());
                // the VPN's failure on the screen, not only in the log (the show ends with nothing else to see)
                if (e instanceof LanRoute.InTheWay) VpnNotes.say(context, e.getMessage());
                if (expectedFailure(e)) {
                    Log.i(TAG, "sender: " + e);   // the person is told; nothing in the code to fix
                } else {
                    Log.w(TAG, "sender failed", e);
                    Reports.error(context, "sender failed", e, null);
                }
                end("failed");
            }
        }

        private void talk() throws Exception {
            Link link = Link.open(context, to);
            control = link;
            // what the socket is on, not a guess: its own address on the VPN's tunnel (VpnPath.through)
            InetAddress local = link.localAddress();
            vpn = LanRoute.vpn(context);
            throughVpn = VpnPath.through(vpn, local, LanRoute.ifaceOf(local));
            if (throughVpn) Log.i(TAG, "sender: the connection to " + to.name + " goes through the VPN (" + vpn.iface + ")");
            if (ended) {
                link.close();
                return;
            }
            JSONObject welcome = link.hello(Link.helloFrom(context, SenderInput.want(android.os.Build.VERSION.SDK_INT)), to.id,
                    Link.pins(context), pairUi());
            this.welcome = welcome;
            SenderInput in = new SenderInput(context, to, this::send);
            in.welcome(welcome);
            input = in;
            java.util.Set<String> encodable = encodable();
            chosen = chooseCodec(welcome, pref, encodable);
            codecs = usable(welcome, encodable);
            int[] wanted = chooseSize();
            encoders = new EncoderLadder<>(p -> p.software ? softwareEncoderFor(p.mime) : encoderFor(p.mime),
                    Session::openOne);
            if (BuildConfig.DEBUG) failAfter = EncoderLadder.failAfter(getprop("debug.luch.encoder"));
            // The encoder before the start: the receiver is told the codec and size that one took.
            java.util.List<Plan> plans = rate(ladder(chosen, codecs, wanted[0], wanted[1]));
            Plan took = openEncoder(plans);
            String mime = took.mime;
            int[] size = {took.w, took.h};
            Log.i(TAG, "sender codec " + mime + " (" + pref + ", encoder " + encoder.getName() + ") " + size[0] + "x"
                    + size[1] + " at " + took.fps + " fps" + (took.cap > 0 ? " (the screen draws faster)" : ""));
            DisplayMetrics dm = metrics();
            JSONObject start = mirrorStart(took, welcome);
            // The sound in a format the receiver plays: none when it plays nothing this phone sends.
            sound = wantAudio ? chooseSound(welcome, soundPref(context), encoderFor(MirrorSession.OPUS) != null) : null;
            if (sound != null) start.put("audio", audioSpec(sound));
            Log.i(TAG, "sender sound " + (sound == null ? "none" : sound));
            if (watchDevice(context)) start.put("watch_device", true);
            JSONObject ready = link.request(start, "ready", pairUi());
            VirtualDisplay taken = null;
            if (movedFrom != null) {
                // the new TV accepted the start: from here it is told to stop if the move fails; the old session ends
                // and its capture comes here (4p)
                Session old = movedFrom;
                taken = move.accepted(() -> old.handOver(this));
                move.oldGone();
                tookOver = true;
                movedFrom = null;
                // the capture's state comes with it: Android tells visibility on a change, not to a new callback
                contentHidden = old.contentHidden;
                synchronized (Sender.class) {
                    if (current == old) current = this;
                }
                main.postDelayed(() -> {
                    ShowMove m = move;
                    if (m != null && !m.over()) {
                        m.timeout();
                        end("move timed out");
                    }
                }, move.timeoutMs);
                SenderService.moved(context, to);
                if (!same(took, plans.get(0))) {
                    // the old session's encoder may have kept this one off the hardware: the best rung again, now
                    // that it is free, as a resize does; the new TV told the codec and size with a new start
                    releaseEncoder();
                    Plan best = openEncoder(plans);
                    if (!same(best, took)) {
                        Log.i(TAG, EncoderLadder.againLine(best, "after the move"));
                        took = best;
                        mime = took.mime;
                        size = new int[] {took.w, took.h};
                        JSONObject again = mirrorStart(took, welcome);
                        if (sound != null) again.put("audio", audioSpec(sound));
                        if (watchDevice(context)) again.put("watch_device", true);
                        ready = link.request(again, "ready", pairUi());
                    }
                }
            }
            int port = ready.getInt("video_port");
            audioPort = ready.optInt("audio_port");
            crypt = crypt(ready);
            // the control connection's own peer: the same address, an IPv6 link-local one with its scope
            InetAddress peer = link.peerAddress();
            this.peer = peer;
            udp = media(TOS_VIDEO, link.localAddress());
            LanRoute.bind(context, udp, peer);
            input.started(udp, peer, port, ready.optString("key"));
            wifi = WifiHold.take(context, "luch-send");
            dpi = dm.densityDpi;
            currentSize = wanted;   // as the rotation watch measures it, also when an encoder took a smaller size
            Surface input = encoderInput;
            projectionEnd = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    // Some phones (HONOR's MagicOS, LUCH-9G) end an app's share as soon as the app leaves the screen,
                    // before the hidden app's words are said: the person sees the share vanish, so why is said here.
                    if (stoppedWithAppHidden(hiddenAt, android.os.SystemClock.uptimeMillis()) && !ended) {
                        main.post(() -> android.widget.Toast.makeText(context,
                                context.getString(R.string.cast_app_hidden_stopped, to.name),
                                android.widget.Toast.LENGTH_LONG).show());
                    }
                    end("projection");
                }

                @Override
                public void onCapturedContentVisibilityChanged(boolean visible) {
                    contentHidden(!visible);
                }
            };
            projection.registerCallback(projectionEnd, main);
            if (taken != null) {
                taken.resize(size[0], size[1], dpi);
                taken.setSurface(input);
                display = taken;
            } else {
                display = projection.createVirtualDisplay("luch", size[0], size[1], dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, input, null, null);
            }
            watchRotation();
            if (sound != null && audioPort > 0) {
                // the sound goes to the receiver and the phone itself goes quiet while it does
                soundUdp = media(TOS_AUDIO, link.localAddress());
                LanRoute.bind(context, soundUdp, peer);
                feed = new AudioFeed(context, projection, soundUdp, peer, audioPort, true, MirrorSession.PCM.equals(sound),
                        redundant(welcome));
                feed.setCrypt(crypt(ready));   // a cipher of its own: the sound has a thread of its own
                if (!feed.start()) {
                    if (feed.refused) {
                        // The phone gives no app its sound (LUCH-3O): the picture goes on, the person knows why it is silent.
                        Log.i(TAG, "sender sound: this phone refused the capture, the screen goes without sound");
                        main.post(() -> android.widget.Toast.makeText(context, R.string.cast_no_sound,
                                android.widget.Toast.LENGTH_LONG).show());
                    }
                    feed = null;
                }
            }
            link.passPongs = true;   // this side's pings measure the round trip
            Thread reader = new Thread(this::read, "luch-sender-read");
            reader.start();
            letIn = true;
            pump(peer, port, mime, size);
        }

        /**
         * A show that went through a VPN's tunnel is told so once it ends, with its measured round trip, against this
         * TV's last show off the VPN; said once for one VPN (VpnPath.afterShow). A show off the VPN keeps its round
         * trip for that comparison.
         */
        private void afterShow() {
            if (!letIn) return;
            java.util.List<Double> got;
            synchronized (rtts) {
                got = new java.util.ArrayList<>(rtts);
            }
            android.content.SharedPreferences p = context.getSharedPreferences("luch_rtt", Context.MODE_PRIVATE);
            if (!vpn.on) VpnNotes.saidAfterShowFor = null;   // the VPN went off: a new one is told again
            if (!throughVpn) {
                double m = VpnPath.median(got);
                if (m > 0) p.edit().putFloat(to.id, (float) m).apply();
                return;
            }
            VpnPath.Note n = VpnPath.afterShow(vpn, true, got, p.getFloat(to.id, -1), VpnNotes.saidAfterShowFor);
            if (n == null) return;
            VpnNotes.saidAfterShowFor = n.key;
            Log.i(TAG, "sender: the show went through the VPN, round trip " + n.rttMs + " ms (off it " + n.lanMs + ")");
            VpnNotes.say(context, VpnNotes.afterShowText(context, n));
        }

        /** Two rungs of the ladder are the same encoder setting. */
        private static boolean same(Plan a, Plan b) {
            return a.mime.equals(b.mime) && a.w == b.w && a.h == b.h && a.extras == b.extras && a.color == b.color
                    && a.software == b.software;
        }

        /** The session's key from a ready: sealed media over TLS, nothing on the plain port. */
        private static MediaCrypt crypt(JSONObject ready) throws java.security.GeneralSecurityException {
            String key = ready.optString("key");
            return key.isEmpty() ? null : new MediaCrypt(android.util.Base64.decode(key, android.util.Base64.NO_WRAP));
        }

        /** What a connection asks of the person: the TV's Allow is said here, the pairing code typed in PairCode. */
        private Link.Ui pairUi() {
            return new Link.Ui() {
                @Override
                public void allowOnTv() {
                    main.post(() -> android.widget.Toast.makeText(context, context.getString(R.string.cast_allow, to.name),
                            android.widget.Toast.LENGTH_LONG).show());
                }

                @Override
                public String code() throws InterruptedException {
                    return PairCode.ask(context, to.name);
                }
            };
        }

        /** What {@link AudioFeed} makes, 48 kHz stereo: Opus in 20 ms packets, or raw PCM in 5 ms frames. */
        private JSONObject audioSpec(String codec) throws JSONException {
            return new JSONObject().put("codec", codec).put("rate", AudioFeed.RATE).put("channels", AudioFeed.CHANNELS)
                    .put("frame_ms", AudioFeed.chunkMs(MirrorSession.PCM.equals(codec))).put("sync", false);
        }

        private DisplayMetrics metrics() {
            DisplayMetrics dm = new DisplayMetrics();
            WindowManager wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
            wm.getDefaultDisplay().getRealMetrics(dm);
            return dm;
        }

        /** The screen's own proportions, the long side cut to 1920, both sides a multiple of 16. */
        private int[] chooseSize() {
            DisplayMetrics dm = metrics();
            double k = Math.min(1.0, MAX_LONG_SIDE / (double) Math.max(dm.widthPixels, dm.heightPixels));
            int w = Math.max(16, ((int) (dm.widthPixels * k)) / 16 * 16);
            int h = Math.max(16, ((int) (dm.heightPixels * k)) / 16 * 16);
            return new int[] {w, h};
        }

        /** An encoder at work and the surface the virtual display draws into. */
        static final class Opened {
            final MediaCodec codec;
            final Surface input;

            Opened(MediaCodec codec, Surface input) {
                this.codec = codec;
                this.input = input;
            }
        }

        /** The ladder's plans rated for this receiver, this phone's screen and the person's choice. */
        private java.util.List<Plan> rate(java.util.List<Plan> plans) {
            android.view.Display d = ((DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE))
                    .getDisplay(android.view.Display.DEFAULT_DISPLAY);
            return rated(plans, welcome, FrameRate.screenHz(d), FrameRate.chosen(context),
                    p -> FrameRate.encoderMax(p.software ? softwareEncoderFor(p.mime) : encoderFor(p.mime), p.mime,
                            p.w, p.h, p.software));
        }

        /** {@code name} made for {@code p} and started; when it refuses, what it says it takes goes to the log. */
        private static Opened openOne(Plan p, String name) throws IOException {
            MediaCodec e = Sender.makeEncoder(name, p.mime, p.w, p.h, p.fps, p.extras, p.color, null, 0, p.cap);
            try {
                Surface input = e.createInputSurface();
                e.start();
                return new Opened(e, input);
            } catch (RuntimeException failed) {
                e.release();
                Log.w(TAG, "sender encoder " + name + " takes " + caps(name, p.mime));
                throw failed;
            }
        }

        /** The ladder's lines, in the log (PROTOCOL.md 4 quotes them). */
        private void logLadder() {
            for (String line : encoders.drain()) Log.w(TAG, line);
        }

        /**
         * The first of {@code plans} an encoder takes (none that broke this session), started, as the session's
         * {@link #encoder} with its input in {@link #encoderInput}; when none takes any, the error lists them all.
         */
        private Plan openEncoder(java.util.List<Plan> plans) throws IOException {
            try {
                EncoderLadder.Rung<Opened> r = encoders.start(plans);
                use(r);
                return r.plan;
            } finally {
                logLadder();
            }
        }

        private void use(EncoderLadder.Rung<Opened> r) {
            encoder = r.encoder.codec;
            encoderInput = r.encoder.input;
            config = null;
        }

        /**
         * The screen has been still long enough that nothing more goes into the encoder: the display is given its
         * surface again, which draws the screen into it once more, and the frame made of it is a key frame.
         */
        private void nudge() {
            // the key frame asked for first, so that the frame the redraw brings is one
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            encoder.setParameters(b);
            if (display != null && encoderInput != null) {
                // given back at once it is no change and draws nothing (StillScreenNudgeTest): a moment without first
                display.setSurface(null);
                SystemClock.sleep(NUDGE_GAP_MS);
                display.setSurface(encoderInput);
            }
        }

        /**
         * The one shared app went off the phone's screen, or came back: the person is told when it goes, since the TV
         * then gets the sound alone (LUCH-3: a car's TV played sound and showed nothing).
         */
        private void contentHidden(boolean hidden) {
            if (contentHidden == hidden) return;
            contentHidden = hidden;
            hiddenAt = hidden ? android.os.SystemClock.uptimeMillis() : 0;
            Log.i(TAG, "sender capture: the shared app is " + (hidden ? "hidden: no picture, the sound goes on" : "shown again"));
            if (hidden && !ended) {
                // a moment's hiding (the share's own start, switching apps) is not said: still hidden a second later is
                main.postDelayed(() -> {
                    if (contentHidden && !ended) {
                        android.widget.Toast.makeText(context, context.getString(R.string.cast_app_hidden, to.name),
                                android.widget.Toast.LENGTH_LONG).show();
                    }
                }, 1000);
            }
        }

        /** What the capture shows now, for sender_stats (PROTOCOL.md 4): app_hidden, screen_off or screen. */
        private String capture() {
            return contentHidden ? "app_hidden" : screenOn() ? "screen" : "screen_off";
        }

        /** The phone's own screen is on and drawn (not off, not dozing): only then does a still screen mean quiet. */
        private boolean screenOn() {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm == null ? null : dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            return d == null || d.getState() == android.view.Display.STATE_ON;
        }

        /** Lets go of the encoder at work, which the virtual display no longer draws into. */
        private void releaseEncoder() {
            MediaCodec old = encoder;
            encoder = null;
            if (old == null) return;
            try {
                old.stop();
            } catch (RuntimeException ignored) {
            }
            try {
                old.release();
            } catch (RuntimeException ignored) {
            }
        }

        /**
         * The encoder that worked broke in the middle of the show ({@code why}): the next rung of the ladder takes
         * over, at the screen's size now. Another codec or size is a new start; the same codec and size goes on at
         * the next keyframe. Nothing left ends the show with every failure named.
         */
        private Plan stepDown(String why) throws Exception {
            String was = encoder == null ? "?" : encoder.getName();
            // The display lets go of the broken encoder first: a phone may have room for one hardware encoder only.
            if (display != null) display.setSurface(null);
            releaseEncoder();
            EncoderLadder.Step<Opened> step = encoders.broke(why, rate(ladder(chosen, codecs, currentSize[0], currentSize[1])));
            logLadder();
            Reports.error(context, "encoder broke mid-show", new IllegalStateException(was + ": " + why), null);
            if (step.next == null) throw new IOException(step.words);
            use(step.next);
            Plan p = step.next.plan;
            if (step.newStart) {
                tell(p, encoders.brokeWhy(step));
            } else {
                display.setSurface(encoderInput);
                wantKey = true;
            }
            return p;
        }

        /** The phone turned: the picture is made again at the new size, and the receiver is told with a new start. */
        private void watchRotation() {
            DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
            rotation = new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int id) {
                }

                @Override
                public void onDisplayRemoved(int id) {
                }

                @Override
                public void onDisplayChanged(int id) {
                    if (id != android.view.Display.DEFAULT_DISPLAY || ended) return;
                    int[] now = chooseSize();
                    if (now[0] != currentSize[0] || now[1] != currentSize[1]) pendingSize = now;
                }
            };
            dm.registerDisplayListener(rotation, main);
        }

        /** Same session, new size: stop the encoder, say start again with the new size, resize the display onto a new encoder. */
        private Plan resize(String mime, int[] wanted) throws Exception {
            if (display != null) display.setSurface(null);
            releaseEncoder();
            // the same codec (the receiver's session goes on in it), the size an encoder takes
            Plan took = openEncoder(rate(ladder(mime, java.util.Collections.singletonList(mime), wanted[0], wanted[1])));
            tell(took, "new size");
            // the rotation watch compares with the size asked for, not a smaller one an encoder took
            currentSize = wanted;
            return took;
        }

        /**
         * A later start of the session, in {@code p}'s codec and size ({@code why}: for the log): the receiver answers
         * ready with new ports, and the virtual display draws at the new size into the new encoder.
         */
        private void tell(Plan p, String why) throws Exception {
            Log.i(TAG, EncoderLadder.againLine(p, why));
            readyPort = 0;
            JSONObject again = mirrorStart(p, welcome);
            if (feed != null && sound != null) again.put("audio", audioSpec(sound));
            if (watchDevice(context)) again.put("watch_device", true);
            send(again);
            long until = SystemClock.elapsedRealtime() + 4000;
            while (readyPort == 0 && !ended && SystemClock.elapsedRealtime() < until) SystemClock.sleep(20);
            if (readyPort == 0) throw new IOException("the receiver did not answer the new start");
            if (feed != null && audioPort > 0) feed.setPort(audioPort); // the new session has new sockets
            display.resize(p.w, p.h, dpi);
            display.setSurface(encoderInput);
        }

        /** What the receiver says: pong, keyframe, stats, stop, error; pings are answered by the link. */
        private void read() {
            try {
                while (!ended) {
                    JSONObject m;
                    try {
                        m = control.next(Integer.MAX_VALUE);
                    } catch (java.io.EOFException closed) {
                        break;
                    }
                    TvLevels.heard(to.id, m);   // the TVs page shows its volume and battery (4e)
                    switch (m.optString("t")) {
                        case "ready":
                            // a new size is a new session on the receiver: new ports, and over TLS a new key
                            crypt = crypt(m);
                            if (feed != null) feed.setCrypt(crypt(m));
                            audioPort = m.optInt("audio_port");
                            readyPort = m.optInt("video_port");
                            SenderInput in = input;
                            if (in != null && peer != null) in.started(udp, peer, readyPort, m.optString("key"));
                            break;
                        case "input_request": {
                            SenderInput in2 = input;
                            if (in2 != null) in2.handle(m);
                            break;
                        }
                        case "keyframe":
                            wantKey = true;
                            break;
                        case "pong":
                            if (m.optInt("n") == pingN) {
                                rtt = (SystemClock.elapsedRealtimeNanos() - pingSentAt) / 1e6;
                                synchronized (rtts) {
                                    if (rtts.size() < 4000) rtts.add(rtt);
                                }
                            }
                            break;
                        case "stats": {
                            ShowMove mv = move;
                            // the new TV's first picture shown: the move is taken (4p); an older receiver says no seq
                            if (mv != null && !mv.over() && m.optLong("shown_seq", 1) > 0) mv.playing();
                            rxLost = m.optInt("lost");
                            rxDecodeMs = m.optDouble("decode_ms", 0);
                            break;
                        }
                        case "stop":
                            if ("stopped_elsewhere".equals(m.optString("reason"))) {
                                // Another paired device stopped it (PROTOCOL.md 4o): the person is told who.
                                String who = m.optString("who");
                                main.post(() -> android.widget.Toast.makeText(context, context.getString(
                                        R.string.cast_stopped_elsewhere, who.isEmpty() ? "Another device" : who),
                                        android.widget.Toast.LENGTH_LONG).show());
                            }
                            end("receiver " + m.optString("reason"));
                            return;
                        case LogShare.MODE: {
                            java.util.concurrent.BlockingQueue<JSONObject> q = logLines;
                            if (q != null) q.offer(m);
                            break;
                        }
                        case "error": {
                            java.util.concurrent.BlockingQueue<JSONObject> q = logLines;
                            if (q != null && LogShare.MODE.equals(m.optString("for"))) {
                                q.offer(m);   // the report's, not the session's
                                break;
                            }
                            error = m.optString("code");
                            Log.w(TAG, "receiver says: " + m);
                            break;
                        }
                        default:
                            break;
                    }
                }
            } catch (IOException | java.security.GeneralSecurityException e) {
                if (!ended) end("connection lost");
                return;
            }
            if (!ended) end("receiver closed");
        }

        /**
         * The receiver's log for a problem report, over this session's connection, which it has already let in: a new
         * one from this phone would be a plain one, asked about on the TV (PROTOCOL.md 6a).
         */
        String receiverLog(int maxKb) throws ReceiverLogs.Failure {
            if (ended || !letIn) throw new ReceiverLogs.Failure("the session is not on");
            if (!ReceiverLogs.offered(welcome)) {
                throw new ReceiverLogs.Failure("its Luch cannot hand over its log yet (update it)");
            }
            // not the session's own lock: send() takes that, and the picture must not wait for a report
            synchronized (logLock) {
                java.util.concurrent.BlockingQueue<JSONObject> q = new java.util.concurrent.LinkedBlockingQueue<>();
                logLines = q;
                try {
                    return ReceiverLogs.fetch(logChannel(q), maxKb, ReceiverLogs.TIMEOUT_MS);
                } finally {
                    logLines = null;
                }
            }
        }

        private ReceiverLogs.Channel logChannel(java.util.concurrent.BlockingQueue<JSONObject> q) {
            return new ReceiverLogs.Channel() {
                @Override
                public void send(JSONObject message) throws IOException {
                    Session.this.send(message);
                }

                @Override
                public JSONObject next(long timeoutMs) throws IOException, InterruptedException {
                    // the reader stops at the end of the session: no use waiting out the timeout then
                    long until = SystemClock.elapsedRealtime() + timeoutMs;
                    while (!ended) {
                        long left = until - SystemClock.elapsedRealtime();
                        if (left <= 0) return null;
                        JSONObject m = q.poll(Math.min(left, 250), java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (m != null) return m;
                    }
                    throw new IOException("the session ended");
                }
            };
        }

        private void pump(InetAddress peer, int firstPort, String mime, int[] firstSize) throws Exception {
            int port = firstPort;
            int[] size = firstSize;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] packet = new byte[HEADER + SHARD];
            long second = SystemClock.elapsedRealtime(), lastPing = 0;
            int frames = 0;
            long bytes = 0, hostSum = 0;
            String name = encoder.getName();
            String codec = MirrorSession.codecName(mime);
            String res = size[0] + "x" + size[1];
            // Frames out of the encoder at work: one quiet for STALL_MS after its first is nudged, and broken only if
            // the nudge brings nothing either (EncoderStall: a still screen stops being repeated after ten frames).
            int made = 0;
            EncoderStall stall = new EncoderStall(STALL_MS, FIRST_MS, PROBE_MS, NUDGES, SystemClock.elapsedRealtime());
            while (!ended) {
                int[] want = pendingSize;
                Plan moved = null;
                if (want != null) {
                    pendingSize = null;
                    moved = resize(mime, want);
                }
                byte[] data = null;
                int flags = 0;
                long pts = 0;
                try {
                    if (wantKey) {
                        wantKey = false;
                        Bundle b = new Bundle();
                        b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                        encoder.setParameters(b);
                    }
                    int i = encoder.dequeueOutputBuffer(info, 100_000);
                    if (i >= 0) {
                        ByteBuffer buf = encoder.getOutputBuffer(i);
                        data = new byte[info.size];
                        buf.position(info.offset);
                        buf.get(data, 0, info.size);
                        flags = info.flags;
                        pts = info.presentationTimeUs;
                        encoder.releaseOutputBuffer(i, false);
                        // the parameter sets are not a picture: an encoder that gives them and no frame is quiet
                        if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            made++;
                            stall.frame(SystemClock.elapsedRealtime());
                        }
                        if (failAfter >= 0 && made > failAfter) {
                            throw new IllegalStateException("the test switch: fail-after:" + failAfter);
                        }
                    } else {
                        EncoderStall.Verdict v = stall.quiet(SystemClock.elapsedRealtime(), screenOn() && !contentHidden);
                        if (v == EncoderStall.Verdict.NUDGE) {
                            nudge();
                        } else if (v == EncoderStall.Verdict.BROKEN) {
                            throw new IllegalStateException((made == 0
                                    ? "no first frame in " + (FIRST_MS + NUDGES * PROBE_MS) / 1000
                                    : "no frame for " + (STALL_MS + NUDGES * PROBE_MS) / 1000)
                                    + " s with the screen on, " + NUDGES + " redraws asked for brought none");
                        }
                    }
                } catch (IllegalStateException broke) {   // MediaCodec.CodecException is one
                    if (ended) throw broke;
                    moved = stepDown(String.valueOf(broke.getMessage()));
                    data = null;
                }
                if (moved != null) {
                    mime = moved.mime;
                    size = new int[] {moved.w, moved.h};
                    port = readyPort == 0 ? port : readyPort;
                    res = size[0] + "x" + size[1];
                    name = encoder.getName();
                    codec = MirrorSession.codecName(mime);
                    made = 0;
                    stall.reset(SystemClock.elapsedRealtime());
                }
                if (data != null) {
                    if ((flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = data;
                        continue;
                    }
                    boolean key = (flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    data = accessUnit(mime, data, key, config);
                    long host = Math.max(0, Math.min(6500, (System.nanoTime() / 1000 - pts) / 100));
                    sendFrame(packet, peer, port, data, key, pts, (int) host);
                    frames++;
                    bytes += data.length;
                    hostSum += host;
                }
                long now = SystemClock.elapsedRealtime();
                if (now - lastPing >= 2000) {
                    lastPing = now;
                    pingN++;
                    pingSentAt = SystemClock.elapsedRealtimeNanos();
                    send(new JSONObject().put("t", "ping").put("n", pingN));
                }
                if (now - second >= 1000) {
                    double secs = (now - second) / 1000.0;
                    double mbps = bytes * 8 / secs / 1e6;
                    double hostMs = frames == 0 ? 0 : hostSum / (double) frames / 10.0;
                    int fps = (int) Math.round(frames / secs);
                    send(senderStats(rtt, hostMs, fps, mbps, name, res, capture()));
                    live = new Live(codec, res, name.replaceFirst("^c2\\.", "").replaceFirst("\\.encoder$", ""), to.name, to.address, fps, rxLost, mbps, rtt,
                            hostMs + rtt / 2 + rxDecodeMs, now - startedAt);
                    Luch.notifyListeners();
                    second = now;
                    frames = 0;
                    bytes = 0;
                    hostSum = 0;
                }
            }
        }

        private void sendFrame(byte[] packet, InetAddress peer, int port, byte[] data, boolean key, long pts, int host)
                throws IOException {
            lastPts = laterPts(lastPts, pts);
            frame(packet, crypt, seq++, key, lastPts, host, data, n -> udp.send(new DatagramPacket(packet, n, peer, port)));
        }
    }

    /**
     * Whether a share the system ended at {@code now} was ended by the shared app leaving the screen ({@code hiddenAt},
     * 0 when it is shown): within {@link #STOP_AFTER_HIDDEN_MS} of it.
     */
    static boolean stoppedWithAppHidden(long hiddenAt, long now) {
        return hiddenAt > 0 && now - hiddenAt <= STOP_AFTER_HIDDEN_MS;
    }

    static final long STOP_AFTER_HIDDEN_MS = 3000;
}
