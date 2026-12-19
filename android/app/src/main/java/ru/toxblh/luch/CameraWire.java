// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The messages of a phone's camera and microphone for a computer (PROTOCOL.md 4q), and the choices the phone makes
 * from them: which lens, which size, which codec. Plain Java with a JVM test against protocol/examples; what it
 * builds validates against protocol/schema ({@code camera_state}, the welcome's {@code camera}).
 */
final class CameraWire {
    static final String START = "camera_start", STATE = "camera_state", SET = "camera_set", STOP = "camera_stop";
    static final String OPUS = "audio/opus", PCM = "audio/pcm";
    /** A microphone's sound: one channel at 48 kHz; PCM in frames of 5 ms, Opus in the encoder's 20 ms. */
    static final int RATE = 48000, CHANNELS = 1, PCM_MS = 5, OPUS_MS = 20;
    /** What a camera_start without a size gets. */
    static final int WIDTH = 1280, HEIGHT = 720, FPS = 30;

    private CameraWire() {
    }

    /** A lens of this phone, as the welcome lists it. */
    static final class Lens {
        final String id;
        /** "front", "back" or "external". */
        final String facing;
        /** The sizes it is sent at, on their side (width the longer). */
        final List<int[]> sizes;
        final List<Integer> fps;
        final boolean torch;
        final float zoom;
        /** Degrees clockwise the sensor's picture is turned from the device's natural way up. */
        final int sensor;

        Lens(String id, String facing, List<int[]> sizes, List<Integer> fps, boolean torch, float zoom, int sensor) {
            this.id = id;
            this.facing = facing;
            this.sizes = sizes;
            this.fps = fps;
            this.torch = torch;
            this.zoom = Math.max(1f, zoom);
            this.sensor = sensor;
        }

        /** The largest size, by its pixels; null without one. */
        int[] max() {
            int[] best = null;
            for (int[] s : sizes) if (best == null || (long) s[0] * s[1] > (long) best[0] * best[1]) best = s;
            return best;
        }
    }

    /** The welcome's {@code camera}: null when this phone has neither a lens nor a microphone to give. */
    static JSONObject welcome(List<Lens> lenses, List<String> video, List<String> audio) throws JSONException {
        if ((lenses.isEmpty() || video.isEmpty()) && audio.isEmpty()) return null;
        JSONArray l = new JSONArray();
        if (!video.isEmpty()) {
            for (Lens x : lenses) {
                JSONObject o = new JSONObject().put("id", x.id).put("facing", x.facing);
                int[] max = x.max();
                if (max != null) o.put("max", max[0] + "x" + max[1]);
                o.put("fps", new JSONArray(x.fps)).put("torch", x.torch).put("zoom", (double) x.zoom);
                l.put(o);
            }
        }
        JSONObject c = new JSONObject().put("v", 1).put("lenses", l);
        if (l.length() > 0) c.put("video", new JSONArray(video));
        if (!audio.isEmpty()) c.put("audio", new JSONArray(audio));
        return c;
    }

    /** A camera_start that cannot be taken: the reason and words for {@code camera_state} off. */
    static final class Refused extends Exception {
        final String reason;

        Refused(String reason, String detail) {
            super(detail);
            this.reason = reason;
        }
    }

    /** What a camera_start asks for. */
    static final class Ask {
        boolean video, audio;
        /** A lens id or a facing; null: the phone's choice. */
        String lens;
        int width = WIDTH, height = HEIGHT, fps = FPS;
        List<String> videoCodecs = new ArrayList<>(), audioCodecs = new ArrayList<>();
        int videoPort, audioPort;
        byte[] key;
    }

    /** Reads a camera_start; lenient field by field, but nothing goes out without a key and a port. */
    static Ask parse(JSONObject msg) throws Refused {
        Ask a = new Ask();
        JSONObject v = msg.optJSONObject("video"), s = msg.optJSONObject("audio");
        a.videoPort = msg.optInt("video_port");
        a.audioPort = msg.optInt("audio_port");
        a.video = v != null && port(a.videoPort);
        a.audio = s != null && port(a.audioPort);
        if (!a.video && !a.audio) throw new Refused("failed", "neither a camera nor a microphone asked for");
        if (!"aes-128-gcm".equals(msg.optString("crypt"))) throw new Refused("failed", "media must be sealed");
        a.key = base64(msg.optString("key"));
        if (a.key == null || a.key.length != MediaCrypt.KEY_BYTES) throw new Refused("failed", "no media key");
        if (a.video) {
            String lens = v.optString("lens", "");
            a.lens = lens.isEmpty() ? null : lens;
            int w = v.optInt("width"), h = v.optInt("height"), fps = v.optInt("fps");
            if (w >= 16 && h >= 16) {
                a.width = Math.max(w, h);
                a.height = Math.min(w, h);
            }
            if (fps >= 1) a.fps = fps;
            a.videoCodecs = strings(v.optJSONArray("codecs"));
        }
        if (a.audio) a.audioCodecs = strings(s.optJSONArray("codecs"));
        return a;
    }

    /** Standard base64 (java.util.Base64 is Android 8+, android.util.Base64 is not in the JVM tests); null when it is none. */
    static byte[] base64(String s) {
        final String abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int bits = 0, n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            int v = abc.indexOf(c);
            if (v < 0) return null;
            bits = bits << 6 | v;
            n += 6;
            if (n >= 8) {
                n -= 8;
                out.write(bits >> n & 0xFF);
            }
        }
        return out.toByteArray();
    }

    private static boolean port(int p) {
        return p >= 1 && p <= 65535;
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        for (int i = 0; a != null && i < a.length(); i++) {
            String s = a.optString(i, "");
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    /** The first of the computer's video codecs this phone encodes in hardware; null for none. */
    static String pickVideo(List<String> wanted, Set<String> encodable) {
        for (String m : wanted) if (encodable.contains(m)) return m;
        return null;
    }

    /** The first of the computer's sound formats this phone makes: PCM always, Opus with an encoder. */
    static String pickSound(List<String> wanted, boolean opusEncoder) {
        for (String m : wanted) {
            if (PCM.equals(m) || (OPUS.equals(m) && opusEncoder)) return m;
        }
        return null;
    }

    /**
     * The lens for {@code want}: an id, a facing, "next" (the one after {@code current}), or null (the one last
     * used, {@code current}, else the back one, else the first). Null when this phone has none that fits.
     */
    static Lens pickLens(String want, List<Lens> lenses, String current) {
        if (lenses.isEmpty()) return null;
        if (want == null) {
            for (Lens l : lenses) if (l.id.equals(current)) return l;
            for (Lens l : lenses) if ("back".equals(l.facing)) return l;
            return lenses.get(0);
        }
        if ("next".equals(want)) {
            for (int i = 0; i < lenses.size(); i++) {
                if (lenses.get(i).id.equals(current)) return lenses.get((i + 1) % lenses.size());
            }
            return lenses.get(0);
        }
        for (Lens l : lenses) if (l.id.equals(want)) return l;
        if ("front".equals(want) || "back".equals(want) || "external".equals(want)) {
            // the other one of that facing when the lens in use already faces so (a wide and a tele back camera)
            for (Lens l : lenses) if (l.facing.equals(want)) return l;
        }
        return null;
    }

    /**
     * The size sent for a wish of {@code w}x{@code h}: of the lens's sizes no larger than it either way, the one with
     * the most pixels, its shape nearest the wish among equals; without one that small, the lens's smallest.
     */
    static int[] fitSize(int w, int h, List<int[]> sizes) {
        int[] best = null, smallest = null;
        for (int[] s : sizes) {
            if (smallest == null || (long) s[0] * s[1] < (long) smallest[0] * smallest[1]) smallest = s;
            if (s[0] > w || s[1] > h) continue;
            if (best == null || better(s, best, w, h)) best = s;
        }
        return best != null ? best : smallest;
    }

    private static boolean better(int[] s, int[] best, int w, int h) {
        long a = (long) s[0] * s[1], b = (long) best[0] * best[1];
        // the wish's own shape first: 1280x720 for a wish of 1280x720, though 1280x960 would not fit anyway
        boolean shapeS = (long) s[0] * h == (long) s[1] * w, shapeB = (long) best[0] * h == (long) best[1] * w;
        if (shapeS != shapeB) return shapeS && a * 2 >= b;
        return a > b;
    }

    /** The rate sent for a wish of {@code fps}: the lens's highest that is no more; its lowest when all are more. */
    static int fitFps(int fps, List<Integer> rates) {
        int best = 0, lowest = 0;
        for (int r : rates) {
            if (lowest == 0 || r < lowest) lowest = r;
            if (r <= fps && r > best) best = r;
        }
        return best != 0 ? best : lowest != 0 ? lowest : Math.min(fps, FPS);
    }

    /**
     * Degrees the sensor's frames are to be turned clockwise to stand upright: {@code sensor} is the lens's
     * orientation, {@code device} how far the phone is turned clockwise from its natural way up (0, 90, 180, 270).
     */
    static int rotation(int sensor, int device, boolean front) {
        int d = ((device % 360) + 360) % 360;
        return front ? ((sensor - d) % 360 + 360) % 360 : (sensor + d) % 360;
    }

    /** An accelerometer's angle (0..359, -1 unknown) as the nearest quarter turn; {@code last} near a boundary. */
    static int quarter(int degrees, int last) {
        if (degrees < 0) return last;
        int q = ((degrees + 45) / 90 * 90) % 360;
        // 10 degrees of hysteresis around 45, 135...: a phone held at an angle does not flip back and forth
        int off = Math.abs(((degrees - last) % 360 + 540) % 360 - 180);
        return off < 55 ? last : q;
    }

    /**
     * A frame's capture time (µs) on the clock the sound's pts are on (System.nanoTime): the sensor's timestamp when
     * it is on that clock or on the elapsed-realtime one, else, or when it is off by more than a second, now.
     */
    static long capturePts(long sensorUs, long nowUs, long nowRealtimeUs, boolean realtimeSource) {
        long pts = realtimeSource ? sensorUs + (nowUs - nowRealtimeUs) : sensorUs;
        return Math.abs(nowUs - pts) > 1_000_000 ? nowUs : pts;
    }

    /** Capture to send in the header's 0.1 ms. */
    static int host(long ptsUs, long nowUs) {
        return (int) Math.max(0, Math.min(65535, (nowUs - ptsUs) / 100));
    }

    /** About what a camera's picture needs, bits a second: 4 Mbit/s for 1280x720 at 30, growing slower than the pixels. */
    static int bitrate(int w, int h, int fps) {
        double px = (double) w * h / (1280.0 * 720.0);
        return (int) Math.max(500_000, Math.min(20_000_000, 4_000_000 * Math.pow(px, 0.75) * Math.sqrt(fps / 30.0)));
    }

    /** The picture as it is sent, for camera_state. */
    static final class Video {
        String codec, lens, facing, encoder;
        int width, height, fps, rotation;
        boolean torch;
        float zoom = 1f;

        JSONObject json() throws JSONException {
            JSONObject o = new JSONObject().put("codec", codec).put("width", width).put("height", height).put("fps", fps)
                    .put("lens", lens).put("facing", facing).put("torch", torch).put("zoom", (double) zoom)
                    .put("rotation", rotation).put("mirrored", "front".equals(facing));
            if (encoder != null) o.put("encoder", encoder);
            return o;
        }
    }

    /** The sound as it is sent. */
    static JSONObject audio(String codec) throws JSONException {
        return new JSONObject().put("codec", codec).put("rate", RATE).put("channels", CHANNELS)
                .put("frame_ms", PCM.equals(codec) ? PCM_MS : OPUS_MS);
    }

    static JSONObject asking() {
        return state("asking");
    }

    static JSONObject on(Video video, String audioCodec, boolean remembered) {
        try {
            JSONObject o = state("on");
            if (remembered) o.put("remembered", true);
            if (video != null) o.put("video", video.json());
            if (audioCodec != null) o.put("audio", audio(audioCodec));
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static JSONObject off(String reason, String detail) {
        try {
            JSONObject o = state("off").put("reason", reason);
            if (detail != null && !detail.isEmpty()) o.put("detail", detail);
            return o;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject state(String s) {
        try {
            return new JSONObject().put("t", STATE).put("state", s);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A sound packet of PROTOCOL.md 4 built in {@code packet}: the 24-byte header (kind 2, one shard), then the frame,
     * sealed under {@code c}. An OpusHead ({@code config}) takes a sequence number of its own from the top half, as
     * every sender's does ({@code configSeq}). Returns the datagram's length.
     */
    static int sound(byte[] packet, MediaCrypt c, int seq, boolean config, long pts, byte[] data)
            throws java.io.IOException {
        int len = c == null ? data.length : data.length + MediaCrypt.TAG_BYTES;
        int s = config ? 0x80000000 | seq : seq;
        java.nio.ByteBuffer.wrap(packet).put((byte) 2).put((byte) (config ? 2 : 0)).putShort((short) 0)
                .putShort((short) 1).putShort((short) 0).putInt(s).putInt((int) (pts & 0xFFFFFFFFL)).putInt(len)
                .putShort((short) 0).putShort((short) 0);
        byte[] wire = data;
        if (c != null) {
            try {
                wire = c.seal(2, s & 0xFFFFFFFFL, MediaCrypt.aad(packet, 0), data);
            } catch (java.security.GeneralSecurityException e) {
                throw new java.io.IOException(e);
            }
        }
        System.arraycopy(wire, 0, packet, Sender.HEADER, wire.length);
        return Sender.HEADER + wire.length;
    }

    /** The 19-byte OpusHead of a microphone's stream: one channel, 48 kHz, the encoder's 6.5 ms of lead-in. */
    static byte[] opusHead() {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(19).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.put(new byte[] {'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'}).put((byte) 1).put((byte) CHANNELS)
                .putShort((short) 312).putInt(RATE).putShort((short) 0).put((byte) 0);
        return b.array();
    }
}
