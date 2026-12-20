// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * A Miracast sink for the tests, as strict as the TVs (luchd's wfd/fake_sink.rs): an MS-MICE listener that waits for
 * SOURCE_READY (or the secure way with a PIN; or, over Wi-Fi Direct, nothing: it connects by itself), the RTSP client
 * side of M1-M16 that refuses what a real sink refuses (a request out of order, a missing header, an M4 that is not
 * one of the modes it offered), and an RTP receiver whose stream is taken apart and checked (TsCheck). A violation
 * is a "FAIL ..." line among what it saw.
 */
final class FakeWfdSink implements AutoCloseable {
    static final class Profile {
        String agent = "FakeSink/1.0";
        String[][] caps;
        /** An R1 sink that answers 451 to a GET_PARAMETER naming an R2 or Microsoft parameter it does not know. */
        boolean refusesUnknown;
        /** Sends wfd_sec_view_mode: multi after PLAY, as a Samsung does. */
        boolean samsung;
        /** Refuses our M16 keep-alive (an LG does). */
        boolean refusesKeepalive;
        /** Set to ask for a PIN: this one is "on its screen". */
        String pin;
        boolean askCert;
        /** Its person presses Deny: STOP_PROJECTION right after SOURCE_READY, and the connection closed. */
        boolean denies;

        Profile(String agent, String[][] caps) {
            this.agent = agent;
            this.caps = caps;
        }
    }

    final Profile p;
    final ServerSocket mice;
    final DatagramSocket rtp;
    final TsCheck ts = new TsCheck();
    final BlockingQueue<String> seen = new LinkedBlockingQueue<>();
    final BlockingQueue<String> todo = new LinkedBlockingQueue<>();
    volatile WfdProto.Params m4;
    private volatile boolean done;
    private volatile Link miceLink;
    private Socket rtsp;

    private FakeWfdSink(Profile p, boolean withMice) throws IOException {
        this.p = p;
        mice = withMice ? new ServerSocket(0, 5, InetAddress.getLoopbackAddress()) : null;
        rtp = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        rtp.setSoTimeout(100);
        Thread r = new Thread(() -> {
            byte[] b = new byte[2048];
            while (!done) {
                DatagramPacket d = new DatagramPacket(b, b.length);
                try {
                    rtp.receive(d);
                    ts.rtp(d.getData(), d.getLength());
                } catch (IOException ignored) {
                    // a timeout, or closed
                }
            }
        }, "fake-sink-rtp");
        r.setDaemon(true);
        r.start();
    }

    /** A sink on the network, reached over MS-MICE at {@link #mice}. */
    static FakeWfdSink mice(Profile p) throws IOException {
        FakeWfdSink s = new FakeWfdSink(p, true);
        s.thread(s::runMice);
        return s;
    }

    /** A sink over Wi-Fi Direct: it connects to the source's RTSP port by itself once told it (the group is up). */
    static FakeWfdSink direct(Profile p, int sourcePort) throws IOException {
        FakeWfdSink s = new FakeWfdSink(p, false);
        s.thread(() -> {
            for (int i = 0; i < 100 && !s.done; i++) {
                try {
                    Socket c = new Socket(InetAddress.getLoopbackAddress(), sourcePort);
                    s.rtspSide(c, false);
                    return;
                } catch (IOException notYet) {
                    sleep(100);
                }
            }
            s.fail("nothing listened on the source's port");
        });
        return s;
    }

    InetSocketAddress miceAddress() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), mice.getLocalPort());
    }

    private interface Body {
        void run() throws Exception;
    }

    private void thread(Body b) {
        Thread t = new Thread(() -> {
            try {
                b.run();
            } catch (Throwable e) {
                if (!done) fail(e.toString());
            }
        }, "fake-sink");
        t.setDaemon(true);
        t.start();
    }

    void fail(String why) {
        seen.add("FAIL " + why);
    }

    private void check(boolean ok, String why) throws IOException {
        if (!ok) {
            fail(why);
            throw new IOException(why);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The next thing seen, within 10 s. */
    String next() throws InterruptedException {
        String s = seen.poll(10, TimeUnit.SECONDS);
        if (s == null) throw new AssertionError("the sink saw nothing more");
        if (s.startsWith("FAIL")) throw new AssertionError(s);
        return s;
    }

    /** Waits for something seen that starts with {@code prefix}, skipping the rest. */
    String until(String prefix) throws InterruptedException {
        while (true) {
            String s = next();
            if (s.startsWith(prefix)) return s;
        }
    }

    @Override
    public void close() {
        done = true;
        WfdSession.closeQuietly(mice);
        WfdSession.closeQuietly(rtsp);
        Link l = miceLink;
        if (l != null) WfdSession.closeQuietly(l.s);
        rtp.close();
    }

    // ---------- MS-MICE ----------

    /** The 7250 connection: whole messages, sealed once DTLS is agreed. */
    static final class Link {
        final Socket s;
        final InputStream in;
        final OutputStream out;
        MiceDtls.Session dtls;
        private final byte[] buf = new byte[65536];
        private int have;

        Link(Socket s) throws IOException {
            this.s = s;
            in = s.getInputStream();
            out = s.getOutputStream();
        }

        synchronized void send(Mice.Msg m) throws IOException {
            out.write(dtls != null && m.command != Mice.SECURITY_HANDSHAKE ? Mice.frame(m.command, dtls.seal(m.tlvBytes()))
                    : m.toBytes());
            out.flush();
        }

        Mice.Msg recv() throws IOException {
            while (true) {
                int size = Mice.frameLength(buf, have);
                if (size > 0 && have >= size) {
                    Mice.Msg m = new Mice.Msg(buf[3] & 0xff);
                    byte[] p = Arrays.copyOfRange(buf, 4, size);
                    if (dtls != null && m.command != Mice.SECURITY_HANDSHAKE) p = dtls.open(p);
                    m.tlvs.addAll(Mice.parseTlvs(p, 0, p.length));
                    System.arraycopy(buf, size, buf, 0, have - size);
                    have -= size;
                    return m;
                }
                int n = in.read(buf, have, buf.length - have);
                if (n < 0) return null;
                have += n;
            }
        }
    }

    private void runMice() throws Exception {
        Link link;
        Mice.Msg ready;
        while (true) {
            Socket mc = mice.accept();
            InetAddress peer = mc.getInetAddress(), local = mc.getLocalAddress();
            link = new Link(mc);
            Mice.Msg first = link.recv();
            check(first != null, "no first MICE message");
            if (first.command == Mice.SOURCE_READY && p.pin == null) {
                ready = first;
                break;
            }
            if (first.command == Mice.SOURCE_READY) {
                seen.add("RefusedPlain");
                mc.close();
                continue;
            }
            if (first.command == Mice.SESSION_REQUEST && p.pin == null) {
                // a sink whose PIN was switched off since: it turns the secure way down as a PIN sink turns down a plain one
                seen.add("RefusedSecure");
                mc.close();
                continue;
            }
            check(first.command == Mice.SESSION_REQUEST && p.pin != null, "MICE " + first.command + " first");
            check(Arrays.equals(first.tlv(Mice.TLV_SECURITY_OPTIONS), new byte[] {Mice.OPT_DTLS | Mice.OPT_PIN}),
                    "SESSION_REQUEST's options");
            check(first.tlv(Mice.TLV_SOURCE_ID).length == 16, "a source id of 16 bytes");
            MiceDtlsServer server = new MiceDtlsServer(p.askCert);
            byte[] one = new byte[16];
            Arrays.fill(one, (byte) 1);
            while (server.done == null) {
                Mice.Msg m = link.recv();
                check(m != null && m.command == Mice.SECURITY_HANDSHAKE, "a DTLS flight");
                for (byte[] d : server.handle(m.tlv(Mice.TLV_SECURITY_TOKEN))) link.send(Mice.securityHandshake(d, one));
            }
            link.dtls = server.done;
            seen.add("SecureHandshake");
            Mice.Msg ch = link.recv();
            check(ch != null && ch.command == Mice.PIN_CHALLENGE, "a sealed PIN_CHALLENGE");
            boolean ok = Arrays.equals(ch.tlv(Mice.TLV_PIN_CHALLENGE), Mice.pinHash(p.pin, peer));
            seen.add("PinChecked " + ok);
            Mice.Msg r = new Mice.Msg(Mice.PIN_RESPONSE).tlv(Mice.TLV_SOURCE_ID, one);
            if (ok) {
                r.tlv(Mice.TLV_PIN_CHALLENGE, Mice.pinHash(p.pin, local)).tlv(Mice.TLV_PIN_RESPONSE_REASON, new byte[] {Mice.PIN_ACCEPTED});
            } else {
                r.tlv(Mice.TLV_PIN_RESPONSE_REASON, new byte[] {Mice.PIN_WRONG});
            }
            link.send(r);
            if (!ok) continue;
            ready = link.recv();
            check(ready != null, "a sealed SOURCE_READY");
            break;
        }
        check(ready.command == Mice.SOURCE_READY, "SOURCE_READY");
        String name = Mice.fromUtf16(ready.tlv(Mice.TLV_FRIENDLY_NAME));
        byte[] port = ready.tlv(Mice.TLV_RTSP_PORT);
        check(ready.tlv(Mice.TLV_SOURCE_ID).length == 16, "a source id of 16 bytes");
        int rtspPort = ((port[0] & 0xff) << 8) | (port[1] & 0xff);
        seen.add("SourceReady " + name + " " + rtspPort);
        byte[] one = new byte[16];
        Arrays.fill(one, (byte) 1);
        if (p.denies) {
            link.send(Mice.stopProjection("Living room TV", one));
            link.s.close();
            seen.add("Closed");
            return;
        }
        miceLink = link;
        final Link l = link;
        thread(() -> {
            // it outlives the RTSP side: the source's STOP_PROJECTION comes after its TEARDOWN
            while (true) {
                Mice.Msg m = l.recv();
                if (m == null) return;
                if (m.command == Mice.STOP_PROJECTION) seen.add("StopProjection");
            }
        });
        rtspSide(new Socket(InetAddress.getLoopbackAddress(), rtspPort), true);
    }

    // ---------- RTSP ----------

    private Socket sock;
    private final WfdProto.Decoder dec = new WfdProto.Decoder();

    private WfdProto.Message read(String what) throws IOException {
        byte[] b = new byte[4096];
        sock.setSoTimeout(10_000);
        while (true) {
            WfdProto.Message m = dec.next();
            if (m != null) return m;
            int n;
            try {
                n = sock.getInputStream().read(b);
            } catch (SocketTimeoutException e) {
                throw new IOException("the source sent no " + what);
            }
            if (n < 0) throw new IOException("the source closed before " + what);
            dec.feed(b, 0, n);
        }
    }

    /** The next message, null when closed; polls {@code todo} meanwhile. */
    private WfdProto.Message readOrTodo() throws IOException {
        byte[] b = new byte[4096];
        sock.setSoTimeout(50);
        while (true) {
            WfdProto.Message m = dec.next();
            if (m != null) return m;
            String t = todo.poll();
            if (t != null) {
                doIt(t);
                continue;
            }
            int n;
            try {
                n = sock.getInputStream().read(b);
            } catch (SocketTimeoutException e) {
                continue;
            } catch (IOException e) {
                return null;
            }
            if (n < 0) return null;
            dec.feed(b, 0, n);
        }
    }

    private void write(WfdProto.Message m) throws IOException {
        sock.getOutputStream().write(m.toBytes());
        sock.getOutputStream().flush();
    }

    private static WfdProto.Message ok(WfdProto.Message req) {
        return WfdProto.Message.response(200, "OK").header("CSeq", req.get("CSeq"));
    }

    private int cseq;
    private String session;
    private static final String STREAM = "rtsp://127.0.0.1/wfd1.0/streamid=0";

    private void rtspSide(Socket s, boolean viaMice) throws IOException {
        sock = s;
        rtsp = s;
        int rtpPort = rtp.getLocalPort();
        Map<String, String> caps = new HashMap<>();
        for (String[] c : p.caps) caps.put(c[0], c[1]);
        WfdProto.Message m1 = read("M1");
        check("OPTIONS".equals(m1.method), "M1 is no OPTIONS");
        check("org.wfa.wfd1.0".equals(m1.get("Require")), "M1 without its Require");
        write(ok(m1).header("Public", "org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER"));
        cseq++;
        write(WfdProto.Message.request("OPTIONS", "*").header("CSeq", "" + cseq).header("User-Agent", p.agent)
                .header("Require", "org.wfa.wfd1.0"));
        WfdProto.Message m2 = read("M2's answer");
        check(m2.code == 200 && m2.cseq() == cseq, "M2's answer");
        String pub = m2.get("Public");
        check(pub != null, "Public in M2");
        for (String m : new String[] {"org.wfa.wfd1.0", "SETUP", "PLAY", "TEARDOWN", "GET_PARAMETER", "SET_PARAMETER"}) {
            check(pub.contains(m), m + " missing from " + pub);
        }
        WfdProto.Message m4m;
        while (true) {
            WfdProto.Message m = read("M3");
            if (!m.body.isEmpty()) check("text/parameters".equals(m.get("Content-Type")), "a body without its type");
            if ("GET_PARAMETER".equals(m.method)) {
                List<String> asked = WfdProto.Params.parse(m.body).names();
                for (String must : new String[] {"wfd_video_formats", "wfd_audio_codecs", "wfd_client_rtp_ports"}) {
                    check(asked.contains(must), "M3 without " + must);
                }
                seen.add("M3Asked " + asked);
                boolean unknown = false;
                for (String a : asked) unknown |= !caps.containsKey(a) && (a.startsWith("wfd2_") || a.startsWith("microsoft_"));
                if (p.refusesUnknown && unknown) {
                    write(WfdProto.Message.response(451, "Parameter Not Understood").header("CSeq", m.get("CSeq")));
                    continue;
                }
                StringBuilder body = new StringBuilder();
                for (String a : asked) {
                    String v = a.equals("wfd_client_rtp_ports") ? "RTP/AVP/UDP;unicast " + rtpPort + " 0 mode=play"
                            : caps.containsKey(a) ? caps.get(a) : "none";
                    body.append(a).append(": ").append(v).append("\r\n");
                }
                write(ok(m).body(body.toString()));
            } else if ("SET_PARAMETER".equals(m.method)) {
                m4m = m;
                break;
            } else {
                check(false, m.method + " instead of M3/M4");
            }
        }
        WfdProto.Params chosen = WfdProto.Params.parse(m4m.body);
        checkM4(chosen, caps, rtpPort);
        m4 = chosen;
        seen.add("M4");
        write(ok(m4m));
        WfdProto.Message m5 = read("M5");
        check("SETUP".equals(WfdProto.Params.parse(m5.body).get("wfd_trigger_method")), "M5 is no SETUP trigger");
        write(ok(m5));
        cseq++;
        write(WfdProto.Message.request("SETUP", STREAM).header("CSeq", "" + cseq)
                .header("Transport", "RTP/AVP/UDP;unicast;client_port=" + rtpPort));
        WfdProto.Message m6 = read("M6's answer");
        check(m6.code == 200 && m6.cseq() == cseq, "M6's answer");
        session = m6.session();
        check(session != null, "a Session in M6");
        check(m6.get("Session").contains("timeout="), "M6's Session without timeout");
        check(m6.get("Transport").contains("server_port="), "M6 without server_port");
        cseq++;
        write(WfdProto.Message.request("PLAY", STREAM).header("CSeq", "" + cseq).header("Session", session));
        WfdProto.Message m7 = read("M7's answer");
        check(m7.code == 200 && session.equals(m7.session()), "M7's answer");
        seen.add("Playing");
        if (p.samsung) {
            cseq++;
            write(WfdProto.Message.request("SET_PARAMETER", "rtsp://localhost/wfd1.0").header("CSeq", "" + cseq)
                    .header("Session", session).body("wfd_sec_view_mode: multi\r\nwfd_sec_dmr_support: disable\r\n"));
        }
        while (true) {
            WfdProto.Message m = readOrTodo();
            if (m == null) {
                seen.add("Closed");
                return;
            }
            if (!m.isRequest()) continue;
            if ("GET_PARAMETER".equals(m.method) && m.body.isEmpty()) {
                String sess = m.get("Session") == null ? "" : m.get("Session");
                if (!session.equals(m.session()) || !sess.contains("timeout=")) {
                    write(WfdProto.Message.response(454, "Session Not Found").header("CSeq", m.get("CSeq")));
                } else if (p.refusesKeepalive) {
                    write(WfdProto.Message.response(406, "Not Acceptable").header("CSeq", m.get("CSeq")));
                } else {
                    write(ok(m));
                }
                seen.add("KeepAlive " + sess);
            } else if ("SET_PARAMETER".equals(m.method)) {
                WfdProto.Params params = WfdProto.Params.parse(m.body);
                write(ok(m));
                if ("TEARDOWN".equals(params.get("wfd_trigger_method"))) {
                    seen.add("TeardownTrigger");
                    cseq++;
                    write(WfdProto.Message.request("TEARDOWN", STREAM).header("CSeq", "" + cseq).header("Session", session));
                } else {
                    seen.add("Set " + params.body().trim());
                }
            } else {
                check(false, "the source sent " + m.method + " while playing");
            }
        }
    }

    private void doIt(String t) throws IOException {
        cseq++;
        switch (t) {
            case "idr":
                write(WfdProto.Message.request("SET_PARAMETER", "rtsp://localhost/wfd1.0").header("CSeq", "" + cseq)
                        .header("Session", session).body("wfd_idr_request\r\n"));
                break;
            case "teardown":
                write(WfdProto.Message.request("TEARDOWN", STREAM).header("CSeq", "" + cseq).header("Session", session));
                break;
            case "pause":
                write(WfdProto.Message.request("PAUSE", STREAM).header("CSeq", "" + cseq).header("Session", session));
                break;
            case "play":
                write(WfdProto.Message.request("PLAY", STREAM).header("CSeq", "" + cseq).header("Session", session));
                break;
            case "stop_projection": {
                byte[] one = new byte[16];
                Arrays.fill(one, (byte) 1);
                miceLink.send(Mice.stopProjection("Living room TV", one));
                break;
            }
            default:
                fail("no such thing to do: " + t);
        }
    }

    /** An M4 a strict sink takes: one format it offered, one mode bit, our port back, and what Samsung needs. */
    private void checkM4(WfdProto.Params m4, Map<String, String> caps, int rtpPort) throws IOException {
        String r1 = m4.get("wfd_video_formats"), r2 = m4.get("wfd2_video_formats");
        check((r1 != null) != (r2 != null), "M4 names exactly one of R1 and R2 video formats");
        WfdProto.VideoFormats f = r1 != null ? WfdProto.videoFormats(r1) : WfdProto.wfd2VideoFormats(r2);
        check(f != null && f.formats.size() == 1, "one tuple in M4");
        WfdProto.Format t = f.formats.get(0);
        check(Long.bitCount(t.cea | t.vesa | t.hh) == 1, "one mode bit in M4");
        check(Integer.bitCount(t.profiles) == 1, "one profile bit in M4");
        check(Integer.bitCount(t.level) == 1, "one level bit in M4");
        WfdProto.VideoFormats offered = r1 != null ? WfdProto.videoFormats(caps.get("wfd_video_formats"))
                : WfdProto.wfd2VideoFormats(caps.get("wfd2_video_formats"));
        boolean any = false;
        for (WfdProto.Format o : offered.formats) {
            any |= o.codec == t.codec && (o.profiles & t.profiles) != 0 && o.level >= t.level && (o.cea & t.cea) == t.cea
                    && (o.vesa & t.vesa) == t.vesa && (o.hh & t.hh) == t.hh;
        }
        check(any, "M4 chose what the sink did not offer: " + m4.body());
        check(m4.get(r1 != null ? "wfd_audio_codecs" : "wfd2_audio_codecs") != null, "M4 without its sound");
        check("none".equals(m4.get("wfd_content_protection")), "M4's content protection");
        check(m4.get("wfd_presentation_URL").startsWith("rtsp://"), "M4's presentation URL");
        check(WfdProto.rtpPort(m4.get("wfd_client_rtp_ports")) == rtpPort, "M4's RTP port");
    }
}
