// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * This phone's screen and sound on an AirPlay TV, as luch-linux's airplay/screen.rs shows a computer's (tvpipe's
 * "HAP profile"), a {@link ScreenSink} that {@link ScreenCapture} drives:
 * <ol>
 * <li>the link: {@code /info}, the pairing and every RTSP message sealed ({@link AirPlayPlay#screenLink}); the old way
 * ({@link AirPlayLegacy}: FairPlay, the RTSP plain) for a TV without HomeKit pairing;</li>
 * <li>{@code SETUP} of the session ({@code isScreenMirroringSession}, NTP timing on our port), the events connection
 * (its {@code forceKeyFrame} asks the encoder for one), {@code GET /info} again for the TV's screen
 * ({@code displays}), {@code RECORD};</li>
 * <li>{@code SETUP} of the sound (type 96, verbatim ALAC or PCM, our ChaCha20 key in {@code shk}) and of the picture
 * (type 110), which answers a TCP port;</li>
 * <li>on it each frame behind a 128-byte header: a codec packet (avcC or hvc1) before each new SPS/PPS, every access
 * unit sealed with ChaCha20-Poly1305 under the {@code DataStream-Salt<id>} key, a heartbeat each second;
 * {@code POST /feedback} every 2 s;</li>
 * <li>the sound as RTP to the TV's data port, sealed, a sync each second, resends answered.</li>
 * </ol>
 * Pictures and sound are stamped with their capture time on our NTP clock plus the latency profile's lead
 * ({@link AirPlayMirror.Latency}). Plain Java: the JVM tests run it against a fake TV ({@code AirPlayScreenTest}).
 */
final class AirPlayScreen implements ScreenSink {
    /** How long a write of the picture may wait for the TV before the show counts as stalled (and per MB more). */
    static volatile long writeStallMs = 2000;
    /** HEVC where the TV takes it (feature 42) and the phone encodes it; H.264 otherwise, which every TV decodes. */
    static volatile boolean preferHevc;

    private final OtherTv tv;
    private final Link.Ui ui;
    private final AirPlayMirror.Clock clock = new AirPlayMirror.Clock();
    private volatile Runnable keyWanted;
    private volatile Ended endedBy;
    private volatile boolean closed;
    /** The TV ended it: no TEARDOWN then. */
    private volatile boolean tvEnded;

    // volatile: a Stop on another thread closes what the open made, even what it made after the Stop
    private volatile AirPlayConn rtsp;
    private volatile AirPlayConn events;
    private volatile DatagramSocket timing, control, data;
    private InetSocketAddress theirControl;
    private volatile Socket picture;
    private String sessionUuid;
    private AirPlayMirror.Packer packer;
    private AirPlayMirror.Sealer sealer;
    /** What the writer sends: packets ready (codec packets, heartbeats) and frames it seals as it sends them. */
    private final ArrayBlockingQueue<Object> out = new ArrayBlockingQueue<>(6);
    private volatile long writingSince;
    private volatile int writingLen;
    private volatile boolean started;
    private long lastTime;
    private String lastEvent;
    /** What the session agreed on. */
    AirPlayMirror.Latency latency;
    AirPlayMirror.Canvas canvas;
    String mime, how, sound;
    int width, height;
    /** The sound's key: ours (ChaCha20, in {@code shk}), or the old way's (AES-CBC). */
    private byte[] soundKey;
    private AirPlayLegacy.Fair fair;
    private final Object soundLock = new Object();
    private final SoundOut soundOut = new SoundOut();
    /** Counted for the tests and the log. */
    volatile int frames, idrs, dropped, keyframesAsked, feedbacks, timingAsks, resent;

    AirPlayScreen(OtherTv tv, Link.Ui ui) {
        this.tv = tv;
        this.ui = ui;
    }

    @Override
    public void onKeyFrameWanted(Runnable ask) {
        keyWanted = ask;
    }

    @Override
    public void onEnded(Ended why) {
        endedBy = why;
    }

    private void askKey() {
        Runnable r = keyWanted;
        if (r != null) r.run();
    }

    // ---------- the setup ----------

    @Override
    public Format open(int screenW, int screenH, Set<String> mimes, boolean withSound) throws IOException {
        try {
            return start(screenW, screenH, mimes, withSound);
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private Format start(int screenW, int screenH, Set<String> mimes, boolean withSound) throws IOException {
        Map<String, Object> info;
        byte[] secret;
        if (tv.homekit()) {
            AirPlayPlay link = new AirPlayPlay(tv);
            rtsp = link.screenLink(ui);
            secret = link.secret();
            info = link.info();
            how = link.how;
        } else {
            AirPlayLegacy.Link l = AirPlayLegacy.link(tv);
            rtsp = l.rtsp;
            secret = l.secret;
            info = l.info;
            how = l.how;
            fair = l.fair;
        }
        stopped();
        long features = info.get("features") instanceof Number ? ((Number) info.get("features")).longValue() : tv.features;
        if (!OtherTv.bit(features, OtherTv.F_SCREEN) && fair == null) {
            throw new Link.Failure("unsupported", "it takes no screen mirroring, only sound");
        }
        String model = str(info.get("model")), maker = str(info.get("manufacturer"));
        if (maker.isEmpty()) maker = tv.manufacturer;
        String m = maker.toLowerCase(Locale.ROOT);
        boolean lg = m.equals("lg") || m.startsWith("lg ");
        InetAddress local = rtsp.local, peer = rtsp.peer;
        timing = new DatagramSocket(new InetSocketAddress(local, 0));
        stopped();
        Thread t = new Thread(this::answerTiming, "luch-airplay-screen-timing");
        t.setDaemon(true);
        t.start();
        long audioId = randomId(), videoId = randomId();
        String host = peer.getHostAddress();
        int zone = host.indexOf('%');
        if (zone >= 0) host = host.substring(0, zone);
        if (host.contains(":")) host = "[" + host + "]";
        String audioUri = "rtsp://" + host + ":" + tv.port + "/" + audioId;
        String videoUri = "rtsp://" + host + ":" + tv.port + "/" + videoId;
        sessionUuid = java.util.UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        byte[] evSecret = fair == null ? secret : null;
        // 1. the session (control first; a TV that refuses it wants it with the sound's SETUP)
        AirPlayConn.Message r = rtsp.request("SETUP", audioUri, null, BPlist.MIME, BPlist.encodeAny(sessionKeys(false)));
        boolean mediaFirst;
        Map<String, Object> first = null;
        if (r.code() == 200) {
            mediaFirst = false;
            first = plist(r.body);
        } else if (wantsOtherOrder(r.code())) {
            mediaFirst = true;
        } else {
            throw refused(r.code(), "the mirroring SETUP");
        }
        int[] said = first != null ? answer(first) : new int[3];
        if (said[0] > 0) connectEvents(said[0], evSecret);
        stopped();
        // 2. the screen: in the SETUP's answer, else from /info now that a session exists
        Map<String, Object> screenInfo = null;
        if (first != null && first.get("info") instanceof Map && AirPlayMirror.Canvas.known(cast(first.get("info")))) {
            screenInfo = cast(first.get("info"));
        }
        if (screenInfo == null && !mediaFirst) screenInfo = refreshInfo();
        // 3. RECORD early, unless the TV wants it after the streams (455)
        boolean recordPending = said[2] == 0 && mediaFirst;
        if (said[2] == 0 && !mediaFirst) {
            int code = record(audioUri);
            if (code == 455) recordPending = true;
            else if (code != 200) throw refused(code, "RECORD");
        }
        AirPlayMirror.Canvas cv = AirPlayMirror.Canvas.of(screenInfo != null ? screenInfo : info, features);
        mime = preferHevc && OtherTv.bit(features, 42) && mimes.contains(AirPlayMirror.HEVC) ? AirPlayMirror.HEVC
                : AirPlayMirror.AVC;
        latency = AirPlayMirror.Latency.pick("", true, lg, withSound);
        // 4. the sound, set up even without sound (the picture's session wants it), in the layout the TV has
        sound = AirPlayMirror.sound(screenInfo != null ? screenInfo : info, features);
        control = new DatagramSocket(new InetSocketAddress(local, 0));
        stopped();
        byte[] akey = Hap.random(32);
        boolean layoutS = OtherTv.bit(features, 59);
        r = rtsp.request("SETUP", audioUri, null, BPlist.MIME, audioSetup(mediaFirst, layoutS, akey));
        if (wantsOtherOrder(r.code())) {
            layoutS = !layoutS;
            r = rtsp.request("SETUP", audioUri, null, BPlist.MIME, audioSetup(mediaFirst, layoutS, akey));
        }
        if (r.code() != 200) throw refused(r.code(), "the sound's SETUP");
        Map<String, Object> answer = plist(r.body);
        if (mediaFirst) {
            said = answer(answer);
            recordPending = said[2] == 0;
            if (said[0] > 0 && events == null) connectEvents(said[0], evSecret);
            screenInfo = refreshInfo();
        }
        Map<String, Object> st = firstStream(answer);
        int dp = portOf(st, "streamConnectionTypeRTP", "dataPort");
        if (sound != null && dp > 0 && withSound) {
            data = new DatagramSocket(new InetSocketAddress(local, 0));
            stopped();
            data.connect(new InetSocketAddress(peer, dp));
            int cp = portOf(st, "streamConnectionTypeRTCP", "controlPort");
            theirControl = new InetSocketAddress(peer, cp > 0 ? cp : dp + 1);
            soundKey = fair != null ? fair.key : akey;
            Thread c = new Thread(this::answerResends, "luch-airplay-screen-control");
            c.setDaemon(true);
            c.start();
        } else if (withSound && sound == null) {
            AirPlayGate.say.line(tv.name + ": it takes AAC sound only: the picture goes without sound");
        }
        if (data == null) sound = null;
        // 5. the picture: its placeholders shk and shiv are the control keys' first bytes; the old way eiv as shiv
        Map<String, Object> vd = new LinkedHashMap<>();
        vd.put("type", 110L);
        vd.put("streamConnectionID", videoId);
        vd.put("latencyMs", (long) latency.videoMs);
        List<Object> stamps = new ArrayList<>();
        for (String n : new String[] {"SubSu", "BePxT", "AfPxT", "BefEn", "EmEnc"}) {
            stamps.add(Collections.<String, Object>singletonMap("name", n));
        }
        vd.put("timestampInfo", stamps);
        if (fair != null) {
            vd.put("shiv", fair.eiv);
        } else {
            vd.put("shk", Arrays.copyOf(Hap.derive("Control-Salt", "Control-Write-Encryption-Key", secret), 16));
            vd.put("shiv", Arrays.copyOf(Hap.derive("Control-Salt", "Control-Read-Encryption-Key", secret), 16));
        }
        r = rtsp.request("SETUP", videoUri, null, BPlist.MIME,
                BPlist.encodeAny(Collections.<String, Object>singletonMap("streams", Collections.singletonList(vd))));
        if (r.code() != 200) throw refused(r.code(), "the picture's SETUP");
        Map<String, Object> va = plist(r.body);
        Object vp = firstStream(va) == null ? null : firstStream(va).get("dataPort");
        if (!(vp instanceof Number) || ((Number) vp).intValue() <= 0) throw new IOException("the picture's SETUP: no data port");
        if (events == null && va.get("eventPort") instanceof Number && ((Number) va.get("eventPort")).intValue() > 0) {
            connectEvents(((Number) va.get("eventPort")).intValue(), evSecret);
        }
        stopped();
        picture = new Socket();
        stopped();
        OtherTvs.bind(picture, tv.address);
        picture.setSendBufferSize(64 * 1024);   // a short queue keeps the delay short on a slow network
        try {
            picture.connect(new InetSocketAddress(peer, ((Number) vp).intValue()), 5000);
        } catch (IOException e) {
            throw new IOException("it does not open the picture's connection: " + e.getMessage());
        }
        picture.setTcpNoDelay(true);
        if (recordPending) {
            int code = record(audioUri);
            if (code != 200) throw refused(code, "RECORD");
        }
        if (screenInfo != null && AirPlayMirror.Canvas.known(screenInfo)) cv = AirPlayMirror.Canvas.of(screenInfo, features);
        canvas = cv;
        int[] size = cv.size(screenW, screenH);
        width = size[0];
        height = size[1];
        packer = new AirPlayMirror.Packer(mime, width, height);
        sealer = fair != null ? fair.pictureSealer(videoId)
                : new AirPlayMirror.FrameSeal(AirPlayMirror.pictureKey(secret, videoId));
        if (said[1] > 0) askTheirClock(said[1]);
        Double initial = info.get("initialVolume") instanceof Number ? ((Number) info.get("initialVolume")).doubleValue()
                : null;
        if (data != null) {
            Double db = AirPlayMirror.startVolume(model, maker, features, initial);
            if (db != null) {
                rtsp.request("SET_PARAMETER", audioUri, null, "text/parameters",
                        String.format(Locale.ROOT, "volume: %.6f\r\n", db).getBytes(StandardCharsets.US_ASCII));
            }
        }
        stopped();
        this.audioUri = audioUri;
        startThreads();
        int fps = Math.min(60, Math.max(24, cv.maxFps));
        int bitrate = (int) Math.max(2_000_000, Math.min(12_000_000, (long) width * height * fps / 10));
        AirPlayGate.say.line(tv.name + ": AirPlay mirroring (" + how + ", " + width + "x" + height + " on a " + cv.width + "x"
                + cv.height + " screen, " + mime + ", " + latency.videoMs + " ms ahead"
                + (sound != null ? ", sound " + sound : ", no sound") + ")");
        return new Format(mime, width, height, fps, bitrate, sound != null ? AirPlayMirror.RATE : 0);
    }

    private String audioUri;

    /** A Stop came during the open: it ends there, and open's close frees what was made after the Stop too. */
    private void stopped() throws IOException {
        if (closed) throw new IOException("closed");
    }

    private Map<String, Object> sessionKeys(boolean mediaFirst) {
        AirPlayPairings store = AirPlayPlay.pairings;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("deviceID", store.deviceId());
        d.put("macAddress", store.deviceId());
        d.put("sessionUUID", sessionUuid);
        d.put("sourceVersion", "980.71.1");
        d.put("isScreenMirroringSession", true);
        d.put("timingProtocol", "NTP");
        d.put("timingPort", (long) timing.getLocalPort());
        d.put("osBuildVersion", "13F69");
        d.put("model", "Luch");
        d.put("name", AirPlayPlay.ourName);
        if (!mediaFirst) {
            d.put("updateSessionRequest", false);
            d.put("combinedGetInfoWithControlSetup", true);
        }
        // the old way: our key, wrapped by FairPlay, at the root of the SETUP that makes the session
        if (fair != null) d.putAll(fair.root());
        return d;
    }

    private byte[] audioSetup(boolean mediaFirst, boolean layoutS, byte[] akey) {
        String s = sound != null ? sound : AirPlayMirror.ALAC;
        long lead = latency.audioSamples();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("type", 96L);
        d.put("streamConnectionID", randomId());
        d.put("ct", AirPlayMirror.ct(s));
        d.put("spf", (long) AirPlayMirror.FRAMES);
        d.put("sr", (long) AirPlayMirror.RATE);
        d.put("audioFormat", AirPlayMirror.format(s));
        d.put("audioMode", "default");
        d.put("usingScreen", true);
        d.put("latencyMin", latency.fixedAudio ? lead : 0L);
        d.put("latencyMax", lead);
        d.put("redundantAudio", 2L);
        // the old way keys the sound with the session's key (ekey): no key of its own
        if (fair == null) d.put("shk", akey);
        if (layoutS) {
            d.put("isMedia", false);
            d.put("supportsDynamicStreamID", true);
            Map<String, Object> conns = new LinkedHashMap<>();
            conns.put("streamConnectionTypeRTP",
                    Collections.<String, Object>singletonMap("streamConnectionKeyUseStreamEncryptionKey", true));
            conns.put("streamConnectionTypeRTCP",
                    Collections.<String, Object>singletonMap("streamConnectionKeyPort", (long) control.getLocalPort()));
            d.put("streamConnections", conns);
        } else {
            d.put("controlPort", (long) control.getLocalPort());
        }
        Map<String, Object> body = mediaFirst ? sessionKeys(true) : new LinkedHashMap<String, Object>();
        body.put("streams", Collections.singletonList(d));
        return BPlist.encodeAny(body);
    }

    /** eventPort, timingPort, skipRecord (1) of a SETUP's answer. */
    private static int[] answer(Map<String, Object> p) {
        return new int[] {port(p.get("eventPort")), port(p.get("timingPort")),
                Boolean.TRUE.equals(p.get("skipRecord")) ? 1 : 0};
    }

    private static int port(Object o) {
        return o instanceof Number && ((Number) o).intValue() > 0 ? ((Number) o).intValue() : 0;
    }

    private static Map<String, Object> firstStream(Map<String, Object> answer) {
        Object s = answer.get("streams");
        if (!(s instanceof List) || ((List<?>) s).isEmpty() || !(((List<?>) s).get(0) instanceof Map)) return null;
        return cast(((List<?>) s).get(0));
    }

    private static int portOf(Map<String, Object> st, String kind, String flat) {
        if (st == null) return 0;
        Object c = st.get("streamConnections");
        if (c instanceof Map && ((Map<?, ?>) c).get(kind) instanceof Map) {
            int p = port(((Map<?, ?>) ((Map<?, ?>) c).get(kind)).get("streamConnectionKeyPort"));
            if (p > 0) return p;
        }
        return port(st.get(flat));
    }

    /** Codes that mean "the other order of SETUPs" (tvpipe §4.1, §4.6). */
    static boolean wantsOtherOrder(int code) {
        return code == 400 || code == 405 || code == 406 || code == 415 || code == 455 || code == 501;
    }

    private IOException refused(int code, String what) {
        switch (code) {
            case 403:
                return new Link.Failure("not_allowed", tv.homeOnly ? "it lets only the people of its Apple Home use it"
                        : "it refused this phone: allow AirPlay from everyone on the same network in its AirPlay settings");
            case 453: return new Link.Failure("busy", "it is busy playing for another device");
            case 401: return new Link.Failure("password", "it asks for its AirPlay password once more for the session, "
                    + "which Luch does not send yet: turn the password off for this phone");
            default: return new IOException("it answered " + what + " with " + code);
        }
    }

    private Map<String, Object> refreshInfo() throws IOException {
        AirPlayConn.Message r = rtsp.request("GET", "/info", null, null, null);
        if (r.code() == 401) throw refused(401, "/info");
        return r.code() == 200 ? plist(r.body) : null;
    }

    private int record(String uri) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Session", sessionUuid);
        h.put("Range", "npt=0-");
        h.put("RTP-Info", "seq=0;rtptime=0");
        return rtsp.request("RECORD", uri, h, null, null).code();
    }

    private void connectEvents(int port, byte[] secret) {
        try {
            AirPlayConn ev = AirPlayConn.events(tv.address, port, secret);
            events = ev;
            Thread t = new Thread(() -> listen(ev), "luch-airplay-screen-events");
            t.setDaemon(true);
            t.start();
        } catch (IOException e) {
            AirPlayGate.say.line(tv.name + ": no AirPlay events connection: " + e.getMessage());
        }
    }

    /** Each request the TV sends on the events connection answered 200; a forceKeyFrame asks the encoder for one. */
    private void listen(AirPlayConn ev) {
        try {
            while (!closed) {
                AirPlayConn.Message m = ev.readMessage();
                String cseq = m.headers.containsKey("cseq") ? m.headers.get("cseq") : "0";
                ev.write(("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nContent-Length: 0\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                Map<String, Object> p = AirPlayPlay.eventBody(m.body);
                Object type = p == null ? null : p.get("type");
                if ("forceKeyFrame".equals(type)) {
                    keyframesAsked++;
                    askKey();
                } else if (type instanceof String) {
                    AirPlayGate.say.line(tv.name + ": AirPlay event " + type);
                    lastEvent = (String) type;
                }
            }
        } catch (IOException gone) {
            // the session's end comes from the picture's connection
        }
    }

    /** Receivers of the AirServer kind want the sender to start the clock exchange: three requests to their port. */
    private void askTheirClock(int port) {
        InetSocketAddress to = new InetSocketAddress(rtsp.peer, port);
        for (int seq = 1; seq <= 3; seq++) {
            byte[] req = AirPlayMirror.timingRequest(seq, clock.now());
            try {
                timing.send(new DatagramPacket(req, req.length, to));
                Thread.sleep(100);
            } catch (IOException | InterruptedException e) {
                return;
            }
        }
    }

    private void answerTiming() {
        DatagramSocket t = timing;
        byte[] buf = new byte[128];
        while (!t.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                t.receive(p);
                long got = clock.now();
                byte[] reply = AirPlayMirror.timingReply(Arrays.copyOf(p.getData(), p.getLength()), got, clock.now());
                if (reply != null) {
                    t.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
                    timingAsks++;
                }
            } catch (IOException e) {
                if (t.isClosed()) return;
            }
        }
    }

    // ---------- the show ----------

    private void startThreads() {
        Thread w = new Thread(this::writer, "luch-airplay-screen-write");
        w.setDaemon(true);
        w.start();
        Thread r = new Thread(this::watchClosed, "luch-airplay-screen-read");
        r.setDaemon(true);
        r.start();
        Thread k = new Thread(this::ticks, "luch-airplay-screen-ticks");
        k.setDaemon(true);
        k.start();
    }

    /** One writer for the picture's connection, whole packets in order. */
    private void writer() {
        try {
            OutputStream o = picture.getOutputStream();
            while (!closed) {
                Object x = out.poll(200, TimeUnit.MILLISECONDS);
                if (x == null) continue;
                // sealed here, in the order sent: a frame dropped before is never sealed, so the nonce (ChaCha's
                // counter, FairPlay's CTR keystream) stays the TV's (screen.rs seals and sends in one loop too)
                byte[] p = x instanceof Unsealed ? ((Unsealed) x).seal(sealer) : (byte[]) x;
                writingLen = p.length;
                writingSince = System.nanoTime();
                o.write(p);
                o.flush();
                writingSince = 0;
            }
        } catch (IOException | InterruptedException e) {
            if (!closed) ended("gone", "the TV went away: " + e.getMessage());
        }
    }

    /** The TV sends nothing on the picture's connection; its end is the show's end. */
    private void watchClosed() {
        try {
            InputStream in = picture.getInputStream();
            byte[] b = new byte[256];
            while (in.read(b) >= 0) {
                // nothing to read
            }
        } catch (IOException ignored) {
            // closed
        }
        if (!closed) {
            String e = lastEvent;
            ended("receiver", e != null ? "the TV ended the mirroring (it said " + e + ")"
                    : "the TV ended the mirroring (on its remote, or another device took it over)");
        }
    }

    /** The heartbeat each second once the picture began, POST /feedback every 2 s, the sound's sync, a stall. */
    private void ticks() {
        long beat = 0, feedback = System.nanoTime(), second = System.nanoTime();
        while (!closed) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            long since = writingSince;
            if (since != 0 && now - since > (writeStallMs + writingLen / 1000) * 1_000_000L) {
                ended("error", "the TV stopped taking the picture (the network or the TV stalled)");
                return;
            }
            if (started && now - beat >= 1_000_000_000L) {
                beat = now;
                out.offer(AirPlayMirror.heartbeat());
            }
            if (now - feedback >= 2_000_000_000L) {
                feedback = now;
                try {
                    AirPlayConn.Message r = rtsp.request("POST", "/feedback", null, null, null);
                    if (r.code() == 200) feedbacks++;
                    else AirPlayGate.say.line(tv.name + ": /feedback answered " + r.code());
                } catch (IOException e) {
                    if (!closed) ended("gone", "the TV went away: " + e.getMessage());
                    return;
                }
            }
            if (now - second >= 1_000_000_000L) {
                second = now;
                synchronized (soundLock) {
                    soundOut.sync(false);
                }
            }
        }
    }

    @Override
    public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) throws IOException {
        if (closed) throw new IOException("the show ended");
        AirPlayMirror.Packed p = packer.pack(annexB);
        if (p == null) return;
        long time = AirPlayMirror.pictureTime(clock, captureNanos, latency.videoMs);
        if (time <= lastTime) time = lastTime + 1;
        lastTime = time;
        if (p.config != null) {
            byte[] pkt = Hap.concat(AirPlayMirror.codecHeader(p.config.length, time, width, height, mime), p.config);
            if (!out.offer(pkt)) {
                dropped++;
                askKey();
                return;
            }
        }
        // a full queue: the network is slower than the picture; this frame goes (not sealed yet), and an IDR repairs it
        if (!out.offer(new Unsealed(p.idr, time, p.unit))) {
            dropped++;
            askKey();
            return;
        }
        frames++;
        if (p.idr) idrs++;
        started = true;
    }

    /** A frame queued for the writer, which seals it. */
    private static final class Unsealed {
        final boolean idr;
        final long time;
        final byte[] unit;

        Unsealed(boolean idr, long time, byte[] unit) {
            this.idr = idr;
            this.time = time;
            this.unit = unit;
        }

        byte[] seal(AirPlayMirror.Sealer s) {
            return s.frame(idr, time, unit);
        }
    }

    @Override
    public void audio(byte[] pcm, int length, long captureNanos) throws IOException {
        if (closed) throw new IOException("the show ended");
        if (data == null || !started) return;
        synchronized (soundLock) {
            soundOut.take(AirPlayMirror.bigEndian(pcm, 0, length), captureNanos);
        }
    }

    /** RTP time of frame k (RECORD said rtptime=0; the first packet is 352). */
    private static int rtp(long k) {
        return (int) (AirPlayMirror.FRAMES + k);
    }

    /** The sound: cut into packets of 352 frames as it comes, the last 512 kept for resends. */
    private final class SoundOut {
        private byte[] pending = new byte[0];
        private AirPlayMirror.Heard heard;
        private long captured, packed, sealed, packets;
        private boolean synced;
        private final ArrayDeque<Object[]> kept = new ArrayDeque<>();
        int stale;

        void take(byte[] be, long at) {
            // before the first packet, sound already too late to play goes (tvpipe §8.8)
            if (heard == null) {
                if (at + latency.audioMs * 1_000_000L <= System.nanoTime() + 5_000_000L) {
                    stale++;
                    return;
                }
                heard = new AirPlayMirror.Heard();
            }
            heard.arrived(captured, at);
            captured += be.length / AirPlayMirror.FRAME_BYTES;
            pending = Hap.concat(pending, be);
            int at0 = 0;
            while (pending.length - at0 >= AirPlayMirror.PAYLOAD) {
                byte[] chunk = Arrays.copyOfRange(pending, at0, at0 + AirPlayMirror.PAYLOAD);
                at0 += AirPlayMirror.PAYLOAD;
                if (!synced) sync(true);
                int seq = (int) ((packets + 1) & 0xFFFF);
                byte[] payload = AirPlayMirror.payload(sound, chunk);
                byte[] p = fair != null ? fair.audioPacket(seq, rtp(packed), payload)
                        : AirPlayMirror.audioPacket(seq, rtp(packed), payload, soundKey, sealed);
                sealed++;
                try {
                    data.send(new DatagramPacket(p, p.length));
                } catch (IOException dropped) {
                    // a datagram lost here is as one lost on the way: the TV conceals it or asks again
                }
                kept.addLast(new Object[] {seq, p});
                if (kept.size() > 512) kept.pollFirst();
                packets++;
                packed += AirPlayMirror.FRAMES;
            }
            pending = Arrays.copyOfRange(pending, at0, pending.length);
        }

        /** The sync naming the newest packed frame: heard at its capture moment, played the lead later. */
        void sync(boolean first) {
            if (data == null || !first && !synced || heard == null) return;
            long at = heard.when(packed);
            if (at == Long.MIN_VALUE) return;
            int now = rtp(packed);
            byte[] p = AirPlayMirror.sync(first, now - latency.audioSamples(), clock.at(at), now);
            try {
                control.send(new DatagramPacket(p, p.length, theirControl));
            } catch (IOException ignored) {
                // the next second's
            }
            synced = true;
        }

        byte[] kept(int seq) {
            for (Object[] k : kept) if ((Integer) k[0] == seq) return (byte[]) k[1];
            return null;
        }
    }

    private void answerResends() {
        DatagramSocket c = control;
        byte[] buf = new byte[128];
        while (!c.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                c.receive(p);
                if (!p.getAddress().equals(rtsp.peer)) continue;
                List<byte[]> answers;
                synchronized (soundLock) {
                    answers = AirPlayMirror.resendAnswers(p.getData(), p.getLength(), soundOut::kept);
                }
                for (byte[] a : answers) {
                    c.send(new DatagramPacket(a, a.length, p.getSocketAddress()));
                    resent++;
                }
            } catch (IOException e) {
                if (c.isClosed()) return;
            }
        }
    }

    // ---------- the end ----------

    private void ended(String reason, String detail) {
        synchronized (this) {
            if (closed || tvEnded) return;
            tvEnded = true;
        }
        AirPlayGate.say.line(tv.name + ": AirPlay mirroring ended (" + reason + "): " + detail);
        // the TV's reason first: until it is told, the frames still go in, so the capture's next frame does not
        // fail with "the show ended" and win over it
        Ended e = endedBy;
        if (e != null) e.ended(detail);
        closeQuietly(false);
    }

    @Override
    public void close() {
        closeQuietly(true);
    }

    /** Ends the session: a TEARDOWN with an empty dictionary the first time, when we end it (an LG restarts its AirPlay
     * service on one without a body), then everything closed; again on every call, for what an open still going on
     * made after the first. */
    private void closeQuietly(boolean teardown) {
        boolean first;
        synchronized (this) {
            first = !closed;
            closed = true;
        }
        AirPlayConn c = rtsp;
        if (first && teardown && !tvEnded && c != null && audioUri != null) {
            try {
                c.request("TEARDOWN", audioUri, null, BPlist.MIME, BPlist.encodeAny(new LinkedHashMap<String, Object>()),
                        AirPlayPlay.TEARDOWN_MS);
            } catch (IOException ignored) {
                // an Apple TV may close the connection instead of answering: it ended either way
            }
        }
        if (c != null) c.close();
        AirPlayConn ev = events;
        if (ev != null) ev.close();
        for (DatagramSocket s : new DatagramSocket[] {timing, control, data}) if (s != null) s.close();
        Socket p = picture;
        if (p != null) {
            try {
                p.close();
            } catch (IOException ignored) {
                // closed
            }
        }
    }

    // ---------- small things ----------

    /** A stream id: 63 random bits. */
    static long randomId() {
        byte[] b = Hap.random(8);
        long v = 0;
        for (byte x : b) v = v << 8 | (x & 0xFF);
        return v >>> 1;
    }

    private static Map<String, Object> plist(byte[] body) {
        Object o = BPlist.decodeAny(body);
        return o instanceof Map ? cast(o) : new LinkedHashMap<String, Object>();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : "";
    }
}
