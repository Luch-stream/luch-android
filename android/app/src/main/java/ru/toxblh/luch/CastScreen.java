// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * This phone's screen on a TV with Google Cast and no Luch (Chromecast, Google TV, Android TV): Cast Streaming, the
 * way Chrome mirrors a tab, as luchd's cast_stream/mod.rs and the Mac's CastMirror do it. Over CASTV2 the phone
 * launches the mirroring receiver (app {@code 0F5096E8}; {@code 85CDB22F} for sound only, the mirroring one where a TV
 * lacks it), OFFERs the streams it can encode (H.264 first, HEVC, then Opus and AAC) and reads the ANSWER (the UDP
 * port, the streams taken, the receiver's limits); the media then goes as RTP over UDP, each frame encrypted, with
 * RTCP both ways (CastStream). The playout delay starts at 100 ms (what castctl found Google TV and BRAVIA receivers
 * keep up with). The sound is encoded here from ScreenSink's PCM (CastSound). Plain Java.
 */
final class CastScreen implements ScreenSink {
    static final String MIRRORING_APP = "0F5096E8", AUDIO_APP = "85CDB22F";
    static final int DEFAULT_DELAY_MS = 100;
    static final int FPS = 60, MAX_LONG_SIDE = 1920, MAX_SHORT_SIDE = 1088;
    static final int RATE = 48_000, CHANNELS = 2;
    /** Packets per burst before a short pause, so a big key frame does not overflow the Wi-Fi queue (as luchd). */
    static final int BURST = 16;
    static final int BURST_GAP_NS = 250_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A line for the log (no addresses, no keys); the JVM tests leave it quiet. */
    interface Say {
        void line(String s);
    }

    private final String host;
    private final int port;
    private final String name;
    private final CastSound.Factory sounds;
    /** The playout delay to ask for, ms. */
    int delayMs = DEFAULT_DELAY_MS;
    Say say = s -> { };

    private volatile Runnable keyWanted = () -> { };
    private volatile Ended ended = why -> { };

    private CastV2.Launched launched;
    private String app;
    private volatile DatagramSocket udp;
    private volatile CastStream video, audio;
    private CastSound encoder;
    private final Object encoderLock = new Object();
    private volatile boolean over;
    private final Object endLock = new Object();
    /** The codec and size the TV took, for the tests and the log. */
    volatile Format format;
    /** What the TV said of itself in the ANSWER. */
    volatile CastOffer.Answer answer;

    CastScreen(OtherTv tv, CastSound.Factory sounds) {
        this(tv.address, tv.port, tv.name, sounds);
    }

    CastScreen(String host, int port, String name, CastSound.Factory sounds) {
        this.host = host;
        this.port = port;
        this.name = name;
        this.sounds = sounds;
    }

    @Override
    public void onKeyFrameWanted(Runnable ask) {
        keyWanted = ask == null ? () -> { } : ask;
    }

    @Override
    public void onEnded(Ended why) {
        ended = why == null ? w -> { } : why;
    }

    /** The phone's screen in its own proportions, inside 1920x1080 either way round, both sides a multiple of 16. */
    static int[] size(int screenW, int screenH) {
        double k = Math.min(1.0, Math.min(MAX_LONG_SIDE / (double) Math.max(1, Math.max(screenW, screenH)),
                MAX_SHORT_SIDE / (double) Math.max(1, Math.min(screenW, screenH))));
        return new int[]{Math.max(16, ((int) (screenW * k)) / 16 * 16), Math.max(16, ((int) (screenH * k)) / 16 * 16)};
    }

    static long random31() {
        return (RANDOM.nextInt() & 0xffffffffL) >>> 1;
    }

    static byte[] random16() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return b;
    }

    @Override
    public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) throws IOException {
        List<String> codecs = CastOffer.videoOffer(mimes);
        if (codecs.isEmpty() && !mimes.isEmpty()) {
            throw new IOException("the phone encodes no picture a TV with Cast takes (H.264 or HEVC)");
        }
        List<String> soundOffer = CastOffer.soundOffer(sound, sounds.has(CastOffer.OPUS), sounds.has(CastOffer.AAC));
        if (codecs.isEmpty() && soundOffer.isEmpty()) throw new IOException("nothing to show and no sound encoder");
        boolean soundOnly = codecs.isEmpty();
        app = soundOnly ? AUDIO_APP : MIRRORING_APP;
        JSONObject web;
        try {
            web = new JSONObject().put("supportedAppTypes", new JSONArray().put("WEB"));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        CastV2.Launched l;
        try {
            l = CastV2.launch(host, port, app, web);
        } catch (IOException e) {
            // Some Google TVs (an XGIMI's mediashell) lack the audio receiver: the mirroring one takes sound alone too.
            if (!AUDIO_APP.equals(app) || e.getMessage() == null || !e.getMessage().contains("NOT_FOUND")) throw e;
            say.line("cast-stream: " + name + ": no Cast audio receiver; sound through the mirroring one");
            app = MIRRORING_APP;
            l = CastV2.launch(host, port, app, web);
        }
        boolean stopped;
        synchronized (endLock) {
            // a Stop during the launch found nothing to close on the TV: the app launched since is closed here
            stopped = over;
            if (!stopped) launched = l;
        }
        if (stopped) {
            l.closeApp();
            throw new IOException("stopped");
        }
        try {
            Format f = negotiate(l, codecs, soundOffer, screenW, screenH, soundOnly);
            format = f;
            stopped();
            startThreads();
            return f;
        } catch (IOException | RuntimeException e) {
            boolean mine;
            synchronized (endLock) {
                mine = !over;   // else the Stop's finish closed the app already
                over = true;
            }
            release();   // what was made after a Stop too
            if (mine) l.closeApp();
            throw e;
        }
    }

    /** A Stop came during the open: it goes no further. */
    private void stopped() throws IOException {
        if (over) throw new IOException("stopped");
    }

    private Format negotiate(CastV2.Launched l, List<String> codecs, List<String> soundOffer, int screenW, int screenH,
            boolean soundOnly) throws IOException {
        stopped();
        List<CastOffer.Stream> streams = new ArrayList<>();
        List<String> all = new ArrayList<>(codecs);
        all.addAll(soundOffer);
        // 31 bits, as Chrome's: some receivers read SSRCs as signed.
        for (String mime : all) streams.add(new CastOffer.Stream(streams.size(), mime, random31(), random16(), random16()));
        int[] size = size(screenW, screenH);
        int kbps = CastOffer.kbpsFor(size[0], size[1]);
        long seq = random31();
        l.ch.send(l.transport, CastOffer.NS_WEBRTC, CastOffer.offer(seq, streams, size[0], size[1], FPS, kbps, delayMs));
        long until = System.nanoTime() / 1_000_000 + 10_000;
        CastOffer.Answer a = null;
        while (a == null) {
            long left = until - System.nanoTime() / 1_000_000;
            if (left <= 0) throw new IOException("the TV did not answer the stream offer");
            CastV2.Message m = l.ch.next(left);
            if (m != null) a = CastOffer.answer(m.body(), seq);
        }
        if (a.refused != null) throw new IOException(a.refused);
        answer = a;
        // Of what it took, ours in the order offered: the best first.
        CastOffer.Stream v = null, s = null;
        for (CastOffer.Stream st : streams) {
            if (!a.takes(st.index)) continue;
            if (st.video() && v == null) v = st;
            if (!st.video() && s == null) s = st;
        }
        if (!soundOnly && v == null) throw new IOException("the TV took none of the pictures offered (" + codecs + ")");
        if (soundOnly && s == null) throw new IOException("the TV did not take the sound (Opus or AAC)");
        int[] fit = CastOffer.fit(size[0], size[1], a.maxWidth, a.maxHeight);
        if (a.maxBps > 0) kbps = (int) Math.min(kbps, a.maxBps / 1000);
        // At least 1 ms whatever the TV said: a delay goes into unsigned times.
        int delay = Math.max(1, a.maxDelayMs > 0 ? Math.min(delayMs, a.maxDelayMs) : delayMs);

        udp = new DatagramSocket();
        stopped();
        InetAddress to = InetAddress.getByName(host);
        OtherTvs.Lan lan = OtherTvs.lan;
        if (lan instanceof OtherTvs.DatagramLan) ((OtherTvs.DatagramLan) lan).bind(udp, to);   // the Wi-Fi, past a VPN
        try {
            udp.setTrafficClass(40 << 2);   // CS5, Wi-Fi's video queue, as the Luch streams are
        } catch (IOException | RuntimeException ignored) {
            // routed without it
        }
        udp.setSendBufferSize(1 << 20);
        udp.connect(to, a.udpPort);
        final DatagramSocket sock = udp;
        CastStream.Wire wire = packets -> {
            for (int i = 0; i < packets.size(); i++) {
                if (i > 0 && i % BURST == 0) pause();
                byte[] p = packets.get(i);
                try {
                    sock.send(new DatagramPacket(p, p.length));
                } catch (IOException ignored) {
                    // a lost datagram comes back through the receiver's NACK
                }
            }
        };
        CastStream.Wall wall = () -> System.currentTimeMillis() * 1000L;
        Runnable key = () -> keyWanted.run();
        if (v != null) video = new CastStream(new CastStream.Config(v, delay), wire, wall, RANDOM.nextInt(), key);
        if (s != null) {
            try {
                CastSound made = sounds.open(s.mime, RATE, CHANNELS, CastOffer.AAC.equals(s.mime) ? CastOffer.AAC_BPS : CastOffer.OPUS_BPS);
                synchronized (encoderLock) {
                    encoder = made;
                }
                audio = new CastStream(new CastStream.Config(s, delay), wire, wall, RANDOM.nextInt(), () -> { });
            } catch (IOException e) {
                say.line("cast-stream: " + name + ": no sound: " + e.getMessage());
                if (soundOnly) throw e;
            }
        }
        stopped();   // the sound's encoder made after a Stop: open's catch frees it
        String mime = v == null ? null : v.mime;
        say.line("cast-stream: " + name + " on UDP " + a.udpPort + ": " + (mime == null ? "no picture" : mime + " "
                + fit[0] + "x" + fit[1] + " at " + kbps + " kbit/s") + ", "
                + (audio == null ? "no sound" : CastOffer.AAC.equals(s.mime) ? "AAC" : "Opus") + ", playout delay " + delay + " ms");
        return new Format(mime, fit[0], fit[1], FPS, kbps * 1000, audio == null ? 0 : RATE);
    }

    private static void pause() {
        try {
            Thread.sleep(0, BURST_GAP_NS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static long nowUs() {
        return System.nanoTime() / 1000;
    }

    /** {@code annexB} starts with {@code config} already (an encoder that repeats its parameter sets). */
    static boolean startsWith(byte[] annexB, byte[] config) {
        if (annexB.length < config.length) return false;
        for (int i = 0; i < config.length; i++) if (annexB[i] != config[i]) return false;
        return true;
    }

    @Override
    public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) {
        CastStream v = video;
        if (v == null || over) return;
        byte[] data = annexB;
        // A Cast receiver sets up its decoder from the key frame itself: the parameter sets go in front of it.
        if (key && config != null && config.length > 0 && !startsWith(annexB, config)) {
            data = new byte[config.length + annexB.length];
            System.arraycopy(config, 0, data, 0, config.length);
            System.arraycopy(annexB, 0, data, config.length, annexB.length);
        }
        v.sendFrame(data, key, captureNanos / 1000, nowUs());
    }

    @Override
    public void audio(byte[] pcm, int length, long captureNanos) throws IOException {
        CastStream a = audio;
        if (a == null || over) return;
        List<CastSound.Frame> frames;
        synchronized (encoderLock) {
            if (encoder == null) return;
            frames = encoder.push(pcm, length, captureNanos / 1000);
        }
        for (CastSound.Frame f : frames) a.sendFrame(f.data, true, f.ptsUs, nowUs());
    }

    /** Plays every stream {@code ms} after capture from its next frame on. */
    void setDelay(int ms) {
        int d = Math.max(1, Math.min(ms, CastOffer.MAX_DELAY_MS));
        CastStream v = video, a = audio;
        if (v != null) v.setDelay(d);
        if (a != null) a.setDelay(d);
    }

    CastStream videoStream() {
        return video;
    }

    CastStream audioStream() {
        return audio;
    }

    private void startThreads() {
        final DatagramSocket sock = udp;
        Thread rtcp = new Thread(() -> {
            byte[] buf = new byte[2048];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                sock.setSoTimeout(10);
            } catch (IOException ignored) {
                // read as it comes
            }
            while (!over) {
                try {
                    p.setLength(buf.length);
                    sock.receive(p);
                    List<CastRtcp.Item> items = CastRtcp.parse(buf, p.getLength());
                    long now = nowUs();
                    CastStream v = video, a = audio;
                    if (v != null) v.onRtcp(items, now);
                    if (a != null) a.onRtcp(items, now);
                } catch (SocketTimeoutException ignored) {
                    // the clocks below
                } catch (IOException e) {
                    // the ICMP "unreachable" of a receiver gone, or the socket closed: go on until over
                    if (sock.isClosed()) return;
                }
                long now = nowUs();
                CastStream v = video, a = audio;
                if (v != null) v.tick(now);
                if (a != null) a.tick(now);
            }
        }, "luch-cast-rtcp");
        rtcp.setDaemon(true);
        rtcp.start();
        final CastV2.Launched l = launched;
        Thread bridge = new Thread(() -> {
            long nextPing = System.nanoTime() / 1_000_000 + CastV2.PING_EVERY_MS;
            while (!over) {
                try {
                    long now = System.nanoTime() / 1_000_000;
                    if (now >= nextPing) {
                        if (l.ch.quietMs() > CastV2.DEAD_AFTER_MS) {
                            finish("gone", false);
                            return;
                        }
                        l.ch.send(CastV2.PLATFORM, CastV2.NS_HEARTBEAT, "{\"type\":\"PING\"}");
                        nextPing = now + CastV2.PING_EVERY_MS;
                    }
                    CastV2.Message m = l.ch.next(Math.max(1, Math.min(500, nextPing - now)));
                    if (m == null) continue;
                    JSONObject b = m.body();
                    String type = b.optString("type");
                    if ("RECEIVER_STATUS".equals(type)) {
                        // Closed on the TV (Home, Back), or another app or phone took it.
                        String[] ours = CastV2.app(b, app);
                        if (ours == null || !ours[0].equals(l.session)) {
                            JSONObject st = b.optJSONObject("status");
                            JSONArray apps = st == null ? null : st.optJSONArray("applications");
                            finish(apps != null && apps.length() > 0 ? "replaced" : "screen_closed", false);
                            return;
                        }
                    } else if ("CLOSE".equals(type) && CastV2.NS_CONNECTION.equals(m.namespace)) {
                        finish("screen_closed", false);
                        return;
                    }
                } catch (IOException e) {
                    finish("gone", false);
                    return;
                }
            }
        }, "luch-cast-bridge");
        bridge.setDaemon(true);
        bridge.start();
    }

    /** The end, once: the TV let go and whoever listens told why (not when the phone itself ended it). */
    private void finish(String why, boolean closeApp) {
        CastV2.Launched l;
        synchronized (endLock) {
            if (over) return;
            over = true;
            l = launched;
        }
        release();
        if (l != null) {
            if (closeApp) l.closeApp();
            else l.ch.close();
        }
        say.line("cast-stream: " + name + " ended: " + why);
        if (!"sender".equals(why)) ended.ended(why);
    }

    private void release() {
        DatagramSocket u = udp;
        if (u != null) u.close();
        synchronized (encoderLock) {
            if (encoder != null) encoder.close();
            encoder = null;
        }
    }

    @Override
    public void close() {
        finish("sender", true);
    }
}
