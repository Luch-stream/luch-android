// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A Chromecast's mirroring receiver for the JVM tests, as luchd's tv/fake_cast.rs: CASTV2 over TLS (FakeTvs.Cast's
 * test key), LAUNCH of the mirroring or audio app, the OFFER answered with a UDP port on loopback, and there the RTP
 * read as a receiver reads it: packets put together into frames, each decrypted with its stream's key and mask from
 * the OFFER, ACKed in Cast feedback; Sender Reports answered with Receiver Reports, a missing packet NACKed once.
 */
final class FakeCastMirror extends FakeTvs.Fake {
    /** A frame as it came out, decrypted. */
    static final class Got {
        final long ssrc;
        final long id;
        final boolean key;
        final int rtpTimestamp, delayMs;
        final byte[] data;

        Got(long ssrc, long id, boolean key, int rtpTimestamp, int delayMs, byte[] data) {
            this.ssrc = ssrc;
            this.id = id;
            this.key = key;
            this.rtpTimestamp = rtpTimestamp;
            this.delayMs = delayMs;
            this.data = data;
        }
    }

    /** One offered stream the receiver took. */
    private static final class Rx {
        final JSONObject offered;
        final CastCrypt crypt;
        final long ssrc;
        final int receiverSsrc;
        /** Frames being put together: full id → packets by id. */
        final Map<Long, TreeMap<Integer, CastRtp.Packet>> partial = new HashMap<>();
        final Map<Long, Integer> lastOf = new HashMap<>();
        /** Frames complete after the checkpoint. */
        final java.util.Set<Long> done = new java.util.HashSet<>();
        long newest = -1, checkpoint = -1;
        boolean nacked;

        Rx(JSONObject offered, int receiverSsrc) {
            this.offered = offered;
            this.crypt = new CastCrypt(CastWireTest.hex(offered.optString("aesKey")), CastWireTest.hex(offered.optString("aesIvMask")));
            this.ssrc = offered.optLong("ssrc");
            this.receiverSsrc = receiverSsrc;
        }
    }

    final List<Got> frames = Collections.synchronizedList(new ArrayList<Got>());
    final List<JSONObject> launches = Collections.synchronizedList(new ArrayList<JSONObject>());
    volatile JSONObject offer;
    /** What the ANSWER says: the codecs it takes (Cast's names), its limits. */
    volatile List<String> takes = java.util.Arrays.asList("h264", "opus", "aac");
    volatile int maxWidth = 1280, maxHeight = 720, maxDelay = 0;
    volatile long maxBitRate = 5_000_000;
    /** The audio receiver is missing (an XGIMI's mediashell): its LAUNCH fails NOT_FOUND. */
    volatile boolean noAudioApp;

    /** Run before each answer with the request's type: a test holds the TV there. */
    interface Before {
        void on(String type) throws Exception;
    }

    volatile Before before;
    /** Drop packet 1 of the first frame with three or more, once, and NACK it. */
    volatile boolean dropOne;
    volatile int senderReports, receiverReports;
    /** Packets of frames already complete (luchd's fake_cast.rs counts them the same way): kickstarts, resends. */
    volatile int duplicates;
    /** Sends Cast feedback every 30 ms besides on each change, as luchd's fake and real receivers do. */
    volatile boolean everyThirty = true;
    private volatile String app;
    private volatile OutputStream out;
    private volatile String peer = "";
    private final DatagramSocket udp;
    private volatile SocketAddress sender;
    private final Map<Long, Rx> streams = new HashMap<>();

    FakeCastMirror() throws Exception {
        super(FakeTvs.Cast.tls());
        udp = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::readUdp, "fake-cast-udp");
        t.setDaemon(true);
        t.start();
        Thread f = new Thread(this::feedbackClock, "fake-cast-feedback");
        f.setDaemon(true);
        f.start();
    }

    private JSONObject receiverStatus(int requestId) throws Exception {
        JSONArray apps = new JSONArray();
        String a = app;
        if (a != null) {
            apps.put(new JSONObject().put("appId", a).put("sessionId", "mirror-1").put("transportId", "t-mirror")
                    .put("displayName", "Chrome Mirroring"));
        }
        return new JSONObject().put("type", "RECEIVER_STATUS").put("requestId", requestId)
                .put("status", new JSONObject().put("applications", apps)
                        .put("volume", new JSONObject().put("level", 0.02).put("muted", false)));
    }

    @Override
    void serve(Socket s) throws Exception {
        InputStream in = s.getInputStream();
        OutputStream o = s.getOutputStream();
        while (!closed) {
            CastV2.Message m = CastV2.read(in);
            JSONObject b = m.body();
            String type = b.optString("type");
            int id = b.optInt("requestId");
            log.add(type);
            JSONObject answer = null;
            switch (type) {
                case "PING":
                    answer = new JSONObject().put("type", "PONG");
                    break;
                case "GET_STATUS":
                    answer = receiverStatus(id);
                    break;
                case "LAUNCH":
                    launches.add(b);
                    if (noAudioApp && CastScreen.AUDIO_APP.equals(b.optString("appId"))) {
                        answer = new JSONObject().put("type", "LAUNCH_ERROR").put("requestId", id).put("reason", "NOT_FOUND");
                        break;
                    }
                    app = b.optString("appId");
                    out = o;
                    peer = m.source;
                    answer = receiverStatus(id);
                    break;
                case "STOP":
                    app = null;
                    answer = receiverStatus(id);
                    break;
                case "OFFER":
                    offer = b;
                    answer = answerTo(b);
                    break;
                default:
                    break;
            }
            Before hold = before;
            if (hold != null) hold.on(type);
            if (answer != null) {
                synchronized (o) {
                    CastV2.write(o, new CastV2.Message(m.destination, m.source, m.namespace, answer.toString()));
                }
            }
        }
    }

    private JSONObject answerTo(JSONObject offer) throws Exception {
        JSONArray offered = offer.getJSONObject("offer").getJSONArray("supportedStreams");
        JSONArray idx = new JSONArray(), ssrcs = new JSONArray();
        boolean video = false, audio = false;
        for (int i = 0; i < offered.length(); i++) {
            JSONObject st = offered.getJSONObject(i);
            boolean v = "video_source".equals(st.getString("type"));
            if (!takes.contains(st.getString("codecName")) || (v ? video : audio)) continue;
            if (v) video = true;
            else audio = true;
            int rxSsrc = 1000 + i;
            idx.put(st.getInt("index"));
            ssrcs.put(rxSsrc);
            synchronized (streams) {
                streams.put(st.getLong("ssrc"), new Rx(st, rxSsrc));
            }
        }
        JSONObject vc = new JSONObject().put("maxBitRate", maxBitRate)
                .put("maxDimensions", new JSONObject().put("width", maxWidth).put("height", maxHeight));
        if (maxDelay > 0) vc.put("maxDelay", maxDelay);
        return new JSONObject().put("type", "ANSWER").put("seqNum", offer.getLong("seqNum")).put("result", "ok")
                .put("answer", new JSONObject().put("udpPort", udp.getLocalPort()).put("sendIndexes", idx).put("ssrcs", ssrcs)
                        .put("castMode", "mirroring").put("constraints", new JSONObject().put("video", vc)));
    }

    private void readUdp() {
        byte[] buf = new byte[2048];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        while (!closed) {
            try {
                p.setLength(buf.length);
                udp.receive(p);
                sender = p.getSocketAddress();
                byte[] b = java.util.Arrays.copyOf(buf, p.getLength());
                synchronized (streams) {
                    take(b);
                }
            } catch (Exception e) {
                if (udp.isClosed()) return;
            }
        }
    }

    /** How long the receiver's RTCP takes to reach the sender (a phone's Wi-Fi), ms. */
    volatile int replyDelayMs;
    private final java.util.concurrent.ScheduledExecutorService later =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "fake-cast-later");
                t.setDaemon(true);
                return t;
            });

    private void reply(byte[] b) throws java.io.IOException {
        SocketAddress to = sender;
        if (to == null) return;
        int d = replyDelayMs;
        if (d <= 0) {
            udp.send(new DatagramPacket(b, b.length, to));
            return;
        }
        later.schedule(() -> {
            try {
                udp.send(new DatagramPacket(b, b.length, to));
            } catch (java.io.IOException ignored) {
                // closed
            }
        }, d, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    private void take(byte[] b) throws Exception {
        long[] sr = CastRtcp.parseSenderReport(b, b.length);
        if (sr != null) {
            senderReports++;
            Rx rx;
            synchronized (streams) {
                rx = streams.get(sr[0]);
            }
            if (rx != null) {
                receiverReports++;
                reply(CastRtcp.receiverReport(rx.receiverSsrc, (int) rx.ssrc, CastRtcp.reportId(sr[1]), 655));
            }
            return;
        }
        CastRtp.Packet p = CastRtp.parse(b, b.length);
        if (p == null) return;
        Rx rx;
        synchronized (streams) {
            rx = streams.get(p.ssrc & 0xffffffffL);
        }
        if (rx == null) return;
        long id = rx.newest < 0 ? p.frame : CastRtcp.expand(p.frame, rx.newest + 127);
        if (id <= rx.checkpoint || rx.done.contains(id)) {
            duplicates++;
            return;
        }
        if (dropOne && !rx.nacked && p.lastPacketId >= 2 && p.packetId == 1) {
            rx.nacked = true;   // lost on the way: NACKed once the frame's last packet is in
            rx.partial.computeIfAbsent(id, k -> new TreeMap<>());
            rx.lastOf.put(id, p.lastPacketId);
            return;
        }
        rx.newest = Math.max(rx.newest, id);
        TreeMap<Integer, CastRtp.Packet> ps = rx.partial.computeIfAbsent(id, k -> new TreeMap<>());
        ps.put(p.packetId, p);
        rx.lastOf.put(id, p.lastPacketId);
        if (ps.size() == p.lastPacketId + 1) {
            rx.partial.remove(id);
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            for (CastRtp.Packet x : ps.values()) all.write(x.payload, 0, x.payload.length);
            byte[] enc = all.toByteArray();
            CastRtp.Packet first = ps.firstEntry().getValue();
            frames.add(new Got(rx.ssrc, id, first.key, first.rtpTimestamp, first.newDelayMs, rx.crypt.apply((int) id, enc)));
            rx.done.add(id);
            while (rx.done.remove(rx.checkpoint + 1)) rx.checkpoint++;
            reply(feedback(rx));
        } else if (p.packetId == p.lastPacketId) {
            reply(feedback(rx));
        }
    }

    private void feedbackClock() {
        while (!closed) {
            try {
                Thread.sleep(30);
                if (!everyThirty) continue;
                synchronized (streams) {
                    for (Rx rx : streams.values()) if (rx.newest >= 0) reply(feedback(rx));
                }
            } catch (Exception e) {
                if (udp.isClosed()) return;
            }
        }
    }

    /**
     * luchd's fake_cast.rs {@code feedback}: the checkpoint, every missing packet (a whole frame when none of it came),
     * later frames complete as ACKs.
     */
    private static byte[] feedback(Rx rx) {
        List<CastRtcp.Nack> nacks = new ArrayList<>();
        for (long id = rx.checkpoint + 1; id <= rx.newest && nacks.size() < 255; id++) {
            if (rx.done.contains(id)) continue;
            TreeMap<Integer, CastRtp.Packet> ps = rx.partial.get(id);
            if (ps == null) {
                nacks.add(new CastRtcp.Nack((int) id, CastRtcp.ALL_PACKETS, 0));
                continue;
            }
            // The newest frame's packets after the last one that came may be on their way still.
            Integer last = rx.lastOf.get(id);
            int upto = id == rx.newest ? (ps.isEmpty() ? 0 : ps.lastKey()) : last == null ? 0 : last;
            for (int i = 0; i <= upto && nacks.size() < 255; i++) if (!ps.containsKey(i)) nacks.add(new CastRtcp.Nack((int) id, i, 0));
        }
        List<Integer> acks = new ArrayList<>();
        for (long id : rx.done) if (id - rx.checkpoint >= 2 && id - rx.checkpoint < 2 + 8 * 200) acks.add((int) (id - rx.checkpoint));
        return CastRtcp.feedback(rx.receiverSsrc, (int) rx.ssrc, (int) rx.checkpoint & 0xff, 100, nacks, acks);
    }

    /** Asks the picture's stream for a key frame, as a receiver that lost one does. */
    void pictureLoss() throws Exception {
        synchronized (streams) {
            for (Rx rx : streams.values()) {
                if ("video_source".equals(rx.offered.optString("type"))) reply(CastRtcp.pictureLoss(rx.receiverSsrc, (int) rx.ssrc));
            }
        }
    }

    /** The app closed on the TV (Home, Back): a RECEIVER_STATUS without it, unasked. */
    void closeOnTv() throws Exception {
        app = null;
        OutputStream o = out;
        synchronized (o) {
            CastV2.write(o, new CastV2.Message(CastV2.PLATFORM, peer, CastV2.NS_RECEIVER, receiverStatus(0).toString()));
        }
    }

    String app() {
        return app;
    }

    /** The frames of the stream with this codec (Cast's name), in order. */
    List<Got> of(String codecName) {
        List<Got> out = new ArrayList<>();
        Long ssrc = null;
        synchronized (streams) {
            for (Rx rx : streams.values()) if (codecName.equals(rx.offered.optString("codecName"))) ssrc = rx.ssrc;
        }
        synchronized (frames) {
            for (Got g : frames) if (ssrc != null && g.ssrc == ssrc) out.add(g);
        }
        return out;
    }

    @Override
    public void close() {
        super.close();
        later.shutdownNow();
        udp.close();
    }
}
