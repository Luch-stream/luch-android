// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An AirPlay TV that takes screen mirroring, as luch-linux's airplay/fake.rs and the Mac's FakeAppleTV: an AirPlay 2
 * one (a transient pairing, the RTSP sealed, the events connection sealed, the picture's frames opened with the
 * DataStream-Salt key, the sound with {@code shk}) or one of the old way ({@link #legacy}: plain RTSP, FairPlay's
 * setup as a receiver, ekey unwrapped, the frames under AES-CTR, the sound under AES-CBC). It keeps what it got.
 */
final class FakeMirrorTv extends FakeTvs.Fake {
    final String deviceId = "A2:8C:C9:00:40:61";
    final byte[] id = HapDevice.ascii(deviceId), seed = Hap.random(32);
    final boolean legacy;
    volatile long features;
    /** What its /info says of its screen and sound; the manufacturer. */
    volatile int screenW = 1920, screenH = 1080;
    volatile long screenStream = 0x40000;
    volatile String manufacturer = "Samsung";
    /** How it answers PUT /photo (a TV that announces photos and refuses them, as luchd's AirPlay fake). */
    volatile int photoAnswer = 404;

    volatile Map<String, Object> sessionSetup, soundSetup, pictureSetup;
    volatile byte[] secret, shk, streamKey;
    volatile long videoId;
    /** The picture's packets, opened: [type, header, payload]. */
    final List<Object[]> packets = Collections.synchronizedList(new ArrayList<Object[]>());
    /** The sound packets as they came, and their payloads opened. */
    final List<byte[]> soundRaw = Collections.synchronizedList(new ArrayList<byte[]>()),
            soundOpen = Collections.synchronizedList(new ArrayList<byte[]>()),
            syncs = Collections.synchronizedList(new ArrayList<byte[]>());
    volatile int feedbacks;
    volatile String openFailure;

    /** Run before each answer with its name ("POST /pair-setup", "SETUP session", ...): a test holds the TV there. */
    interface Before {
        void on(String what) throws Exception;
    }

    volatile Before before;
    /** Set: the picture's reader waits for it before each packet, as a TV that stopped taking the picture. */
    volatile java.util.concurrent.CountDownLatch readHold;

    private volatile ServerSocket eventsServer, dataServer;
    private volatile Socket eventsSocket, dataSocket;
    private volatile Hap.Channel eventsChannel;
    private final DatagramSocket audioData, audioControl;
    private FairPlayTest.DeviceSap sap;

    FakeMirrorTv(boolean legacy) throws IOException {
        super(new ServerSocket(0, 8, InetAddress.getLoopbackAddress()));
        this.legacy = legacy;
        features = legacy ? 1L | 1L << 7 | 1L << 14 : 1L | 1L << 7 | 1L << 38 | 1L << 46 | 1L << 48;
        audioData = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        audioControl = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        Thread a = new Thread(this::readSound, "fake-mirror-sound");
        a.setDaemon(true);
        a.start();
        Thread c = new Thread(this::readSyncs, "fake-mirror-sync");
        c.setDaemon(true);
        c.start();
    }

    OtherTv tv() {
        Map<String, String> txt = new java.util.HashMap<>();
        txt.put("deviceid", deviceId);
        long f = features;
        txt.put("features", String.format("0x%X,0x%X", f & 0xFFFFFFFFL, f >>> 32));
        txt.put("flags", "0x0");
        txt.put("model", "QE55Q80");
        txt.put("manufacturer", manufacturer);
        OtherTv tv = OtherTv.airplay(txt, "Living room TV", "127.0.0.1", port());
        if (legacy) tv.raopPort = port();
        return tv;
    }

    /** Asks the phone for a key frame on the events connection, as a TV's decoder does. */
    void forceKeyFrame() throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "forceKeyFrame");
        byte[] body = BPlist.encodeAny(m);
        String h = "POST /command RTSP/1.0\r\nCSeq: 1\r\nContent-Type: " + BPlist.MIME + "\r\nContent-Length: "
                + body.length + "\r\n\r\n";
        byte[] wire = Hap.concat(h.getBytes(StandardCharsets.ISO_8859_1), body);
        Hap.Channel ch = eventsChannel;
        OutputStream o = eventsSocket.getOutputStream();
        o.write(ch != null ? ch.seal(wire) : wire);
        o.flush();
    }

    /** The person at the TV ends the mirroring: the picture's connection closes. */
    void endOnRemote() throws IOException {
        Socket s = dataSocket;
        if (s != null) s.close();
    }

    /** Waits up to {@code ms} until {@code n} picture packets came. */
    boolean packets(int n, long ms) throws InterruptedException {
        long until = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < until) {
            if (packets.size() >= n) return true;
            Thread.sleep(10);
        }
        return false;
    }

    @Override
    public void close() {
        for (ServerSocket s : new ServerSocket[] {eventsServer, dataServer}) {
            try {
                if (s != null) s.close();
            } catch (IOException ignored) {
                // closed
            }
        }
        audioData.close();
        audioControl.close();
        super.close();
    }

    @Override
    void serve(Socket s) throws Exception {
        InputStream raw = s.getInputStream();
        Opened in = new Opened(raw);
        OutputStream o = s.getOutputStream();
        HapDevice.SetupServer setup = null;
        Hap.Channel ch = null;
        FakeTvs.Request r;
        while ((r = FakeTvs.read(in)) != null) {
            String path = r.path.split("\\?")[0];
            byte[] body = new byte[0];
            int code = 200;
            boolean sealNow = false;
            String what = r.method + " " + path;
            if ("/info".equals(path)) {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("deviceID", deviceId);
                d.put("statusFlags", 0L);
                d.put("features", features);
                d.put("model", "QE55Q80");
                d.put("manufacturer", manufacturer);
                Map<String, Object> disp = new LinkedHashMap<>();
                disp.put("widthPixels", (long) screenW);
                disp.put("heightPixels", (long) screenH);
                disp.put("maxFPS", 60L);
                d.put("displays", Collections.singletonList(disp));
                d.put("supportedFormats", Collections.<String, Object>singletonMap("screenStream", screenStream));
                body = BPlist.encodeAny(d);
            } else if ("/pair-setup".equals(path) && !legacy) {
                byte[] st = Tlv8.get(Tlv8.read(r.body), Tlv8.STATE);
                if (st != null && st[0] == 1) setup = new HapDevice.SetupServer(Hap.TRANSIENT_CODE, id, seed);
                body = setup.step(r.body);
                byte[] ost = Tlv8.get(Tlv8.read(body), Tlv8.STATE);
                if (setup.transientOnly && setup.key != null && ost != null && ost[0] == 4) {
                    secret = setup.key;
                    sealNow = true;
                }
            } else if ("/pair-setup".equals(path)) {
                code = 404;   // no raw pairing on this one
            } else if ("/photo".equals(path)) {
                code = photoAnswer;
            } else if ("/fp-setup".equals(path)) {
                if (r.body.length == 16) {
                    sap = new FairPlayTest.DeviceSap(1);
                    body = sap.m2(r.body);
                } else {
                    body = sap.m4(r.body);
                }
            } else if ("SETUP".equals(r.method)) {
                Map<String, Object> p = cast(BPlist.decodeAny(r.body));
                Map<String, Object> d = new LinkedHashMap<>();
                if (p.containsKey("isScreenMirroringSession")) {
                    sessionSetup = p;
                    what = "SETUP session";
                    if (legacy) {
                        byte[] key = FairPlay.unwrap(sap.sap, sap.m3, (byte[]) p.get("ekey"));
                        streamKey = FairPlay.streamKey(key, null);
                    }
                    ServerSocket es = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
                    eventsServer = es;
                    byte[] sec = secret;
                    Thread t = new Thread(() -> {
                        try {
                            Socket e = es.accept();
                            eventsSocket = e;
                            if (sec != null) eventsChannel = Hap.Channel.events(sec, true);
                            InputStream ei = e.getInputStream();
                            byte[] b = new byte[512];
                            while (ei.read(b) >= 0) {
                                // the phone's 200s
                            }
                        } catch (IOException ignored) {
                            // closed
                        }
                    });
                    t.setDaemon(true);
                    t.start();
                    d.put("eventPort", (long) es.getLocalPort());
                }
                if (p.get("streams") instanceof List) {
                    Map<String, Object> st = cast(((List<?>) p.get("streams")).get(0));
                    Map<String, Object> a = new LinkedHashMap<>();
                    if (((Number) st.get("type")).longValue() == 96) {
                        soundSetup = st;
                        what = "SETUP sound";
                        shk = (byte[]) st.get("shk");
                        a.put("type", 96L);
                        a.put("dataPort", (long) audioData.getLocalPort());
                        a.put("controlPort", (long) audioControl.getLocalPort());
                    } else {
                        pictureSetup = st;
                        what = "SETUP picture";
                        videoId = ((Number) st.get("streamConnectionID")).longValue();
                        ServerSocket ds = new ServerSocket(0, 2, InetAddress.getLoopbackAddress());
                        dataServer = ds;
                        Thread t = new Thread(() -> readPicture(ds), "fake-mirror-picture");
                        t.setDaemon(true);
                        t.start();
                        a.put("type", 110L);
                        a.put("dataPort", (long) ds.getLocalPort());
                    }
                    d.put("streams", Collections.singletonList(a));
                }
                body = BPlist.encodeAny(d);
            } else if ("/feedback".equals(path)) {
                feedbacks++;
                what = "POST /feedback";
            } else if ("RECORD".equals(r.method) || "TEARDOWN".equals(r.method) || "SET_PARAMETER".equals(r.method)) {
                what = r.method;
            }
            Before b = before;
            if (b != null) b.on(what);
            log.add(what);
            byte[] ans = ("RTSP/1.0 " + code + (code == 200 ? " OK" : " Error") + "\r\nCSeq: "
                    + r.headers.getOrDefault("cseq", "0") + "\r\nContent-Length: " + body.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1);
            byte[] wire = Hap.concat(ans, body);
            o.write(ch != null ? ch.seal(wire) : wire);
            o.flush();
            if (sealNow) {
                ch = Hap.Channel.control(secret, true);
                in.ch = ch;
            }
        }
    }

    private void readPicture(ServerSocket ds) {
        try {
            Socket s = ds.accept();
            dataSocket = s;
            DataInputStream in = new DataInputStream(s.getInputStream());
            byte[] key = legacy ? null : AirPlayMirror.pictureKey(secret, videoId);
            FairPlay.Ctr ctr = null;
            if (legacy) {
                byte[][] k = FairPlay.videoKeys(streamKey, videoId);
                ctr = new FairPlay.Ctr(k[0], k[1]);
            }
            long n = 0;
            while (true) {
                java.util.concurrent.CountDownLatch hold = readHold;
                if (hold != null) hold.await();
                byte[] h = new byte[AirPlayMirror.HEADER];
                in.readFully(h);
                int len = (h[0] & 0xFF) | (h[1] & 0xFF) << 8 | (h[2] & 0xFF) << 16 | (h[3] & 0xFF) << 24;
                byte[] payload = new byte[len];
                in.readFully(payload);
                int type = h[4];
                if (type == 0) {
                    if (legacy) {
                        ctr.apply(payload, 0, payload.length);
                    } else {
                        try {
                            payload = Hap.open(key, Hap.counter(n), h, payload);
                        } catch (IOException bad) {
                            openFailure = "frame " + n + ": " + bad.getMessage();
                        }
                    }
                    n++;
                }
                packets.add(new Object[] {type, h, payload});
            }
        } catch (IOException | InterruptedException ended) {
            // the phone ended it, or this side did
        }
    }

    private void readSound() {
        byte[] b = new byte[4096];
        while (!audioData.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(b, b.length);
                audioData.receive(p);
                byte[] pkt = Arrays.copyOf(p.getData(), p.getLength());
                soundRaw.add(pkt);
                if (legacy) {
                    byte[] pay = Arrays.copyOfRange(pkt, 12, pkt.length);
                    FairPlay.cbcDecrypt(streamKey, (byte[]) sessionSetup.get("eiv"), pay, 0, pay.length);
                    soundOpen.add(pay);
                } else {
                    byte[] nonce = Arrays.copyOfRange(pkt, pkt.length - 8, pkt.length);
                    soundOpen.add(Hap.open(shk, nonce, Arrays.copyOfRange(pkt, 4, 12),
                            Arrays.copyOfRange(pkt, 12, pkt.length - 8)));
                }
            } catch (IOException e) {
                if (audioData.isClosed()) return;
                openFailure = "sound: " + e.getMessage();
            }
        }
    }

    private void readSyncs() {
        byte[] b = new byte[256];
        while (!audioControl.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(b, b.length);
                audioControl.receive(p);
                syncs.add(Arrays.copyOf(p.getData(), p.getLength()));
            } catch (IOException e) {
                if (audioControl.isClosed()) return;
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object o) {
        return (Map<String, Object>) o;
    }

    /** Plain bytes until the channel is set, opened ones after. */
    private static final class Opened extends InputStream {
        final InputStream raw;
        volatile Hap.Channel ch;
        private byte[] buf = new byte[0];
        private int at;

        Opened(InputStream raw) {
            this.raw = raw;
        }

        @Override
        public int read() throws IOException {
            while (at >= buf.length) {
                byte[] chunk = new byte[4096];
                int n = ch == null ? raw.read(chunk, 0, 1) : raw.read(chunk);
                if (n < 0) return -1;
                buf = ch == null ? Arrays.copyOf(chunk, n) : ch.open(chunk, 0, n);
                at = 0;
            }
            return buf[at++] & 0xFF;
        }
    }
}
