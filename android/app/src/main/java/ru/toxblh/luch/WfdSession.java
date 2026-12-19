// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * A Miracast (Wi-Fi Display) source session, as luchd's wfd/mod.rs and rtsp.rs run it: we are the RTSP server the
 * sink connects to, yet we speak first. M1 (our OPTIONS), M2 (theirs), M3 (what the sink takes), M4 (what we chose),
 * M5 (trigger SETUP), M6 SETUP and M7 PLAY from the sink; then M16 keep-alives from us, and from the sink: key frame
 * requests (M13), its own keep-alives, PAUSE and TEARDOWN. Our end is an M5 trigger of TEARDOWN. The stream is
 * WfdStream's MPEG-TS over RTP.
 *
 * How the sink is reached is a {@link Reach}: MS-MICE over the network (MiracastMice) or a Wi-Fi Direct group
 * (MiracastDirect). Either way the sink ends up connecting to our RTSP port, and the rest is here. Plain Java (the
 * sockets are java.net's), driven in the JVM tests against the strict fake sink.
 */
class WfdSession implements ScreenSink, ScreenProfile {
    /** The RTSP port a Wi-Fi Direct sink connects to (our WFD device information says it). */
    static final int RTSP_PORT = 7236;
    /** What we tell the sink our methods are (M2). */
    static final String PUBLIC = "org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN";
    /** The keep-alive timeout we announce in M6 (s); M16 goes out well within it. */
    static final int TIMEOUT = 30;
    static final long KEEPALIVE_MS = 20_000, ANSWER_MS = 5_000, SETUP_PLAY_MS = 10_000, CONNECT_WAIT_MS = 30_000;
    static final String URI = "rtsp://localhost/wfd1.0";
    static final List<String> M3_R1 = Arrays.asList("wfd_video_formats", "wfd_audio_codecs", "wfd_client_rtp_ports",
            "wfd_content_protection", "wfd_uibc_capability", "wfd_display_edid");
    static final List<String> M3_MORE = Arrays.asList("wfd2_video_formats", "wfd2_audio_codecs",
            "microsoft_latency_management_capability");

    /** Why a session ended, when it ended as people end it. */
    static final String STOPPED = "stopped", SINK_ENDED = "the sink ended the session",
            SINK_STOPPED = "the sink stopped the projection";

    /** How a sink is brought to connect to our RTSP port, and how its link ends. */
    interface Reach {
        /** Before anything: the link that tells local() (MICE's 7250 connection; a Wi-Fi Direct group). */
        void prepare() throws IOException;

        /** Whether an RTSP connection from {@code from} is the sink's (RTP goes back to where it came from). */
        boolean accepts(InetAddress from);

        /**
         * Our connection to the sink's own RTSP port, for a sink that waits to be called instead of calling (tried
         * once, when half the wait has passed without it); null when there is nothing to call.
         */
        Socket dial();

        /** Our address on the sink's link, the listener's and the RTP socket's; null: any. */
        InetAddress local();

        /** 7236 over Wi-Fi Direct; 0 (any, told to the sink) for MS-MICE. */
        int rtspPort();

        /** Tells the sink to connect to {@code port} (MS-MICE's SOURCE_READY; nothing over Wi-Fi Direct). */
        void invite(int port) throws IOException;

        /** Why the sink turned the invitation down before connecting; null while it has not. */
        String refused();

        /** Why the link ended or the sink ended the projection outside RTSP; null while it has not. */
        String gone();

        /** Ends the projection on the link (STOP_PROJECTION, the group's removal). Called once. */
        void end();

        /** The sink's name, for the quirks. */
        String name();
    }

    /** The phone's own wishes for a session. */
    static final class Wish {
        /** Prefer Constrained Baseline everywhere: every sink must take it, and the encoder is told it (ScreenProfile). */
        boolean baselineOnly = true;
        int maxW = 1920, maxH = 1080, fps = 60;
        /** The pause after every 16 RTP packets (off in tests that count time). */
        boolean pace = true;
        long keepaliveMs = KEEPALIVE_MS;
        /** How long the sink has to connect once invited (MS-MICE's session establishment timer). */
        long connectWaitMs = CONNECT_WAIT_MS;
        WfdStream.Clock clock;
    }

    final Reach reach;
    private final Wish wish;
    private volatile Runnable keyFrame = () -> { };
    private volatile Ended ended = why -> { };
    private volatile boolean closing, over;
    private final Object life = new Object();
    private ServerSocket listener;
    private Socket socket;
    private DatagramSocket rtp;
    private Conn conn;
    private WfdStream stream;
    private Thread serve;
    private boolean reachEnded;

    // what was agreed, for the log and the stats
    WfdProto.Choice video;
    boolean audio;
    WfdProto.Quirks quirks;
    String agent = "";
    WfdProto.Params caps;
    /** The sink's key frame requests. */
    volatile int idrRequests;
    /** Samsung's low latency mode was asked for. */
    volatile boolean secOn;

    WfdSession(Reach reach, Wish wish) {
        this.reach = reach;
        this.wish = wish == null ? new Wish() : wish;
    }

    @Override
    public void onKeyFrameWanted(Runnable ask) {
        keyFrame = ask == null ? () -> { } : ask;
    }

    @Override
    public void onEnded(Ended why) {
        ended = why == null ? w -> { } : why;
    }

    @Override
    public String avcProfile() {
        if (video == null || video.codec != WfdProto.H264) return null;
        return video.profile == MpegTs.CBP ? "constrained_baseline" : "high";
    }

    @Override
    public int keyFrameEveryMs() {
        return 0;   // the sink asks (M13)
    }

    static void log(String s) {
        try {
            Log.i(LuchService.TAG, "miracast: " + s);
        } catch (RuntimeException notOnAndroid) {
            // a JVM test
        }
    }

    // ---------- open ----------

    @Override
    public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) throws IOException {
        try {
            reach.prepare();
            check();
            InetAddress local = reach.local();
            ServerSocket l = new ServerSocket();
            l.setReuseAddress(true);
            l.bind(new InetSocketAddress(local, reach.rtspPort()));
            synchronized (life) {
                listener = l;
            }
            check();
            reach.invite(l.getLocalPort());
            Socket s = accept(l);
            synchronized (life) {
                socket = s;
            }
            closeQuietly(l);
            s.setTcpNoDelay(true);
            InetAddress ours = s.getLocalAddress();
            DatagramSocket r = new DatagramSocket(null);
            try {
                r.setTrafficClass(40 << 2);   // CS5: Wi-Fi's video queue (WMM)
            } catch (IOException | RuntimeException ignored) {
                // not everywhere
            }
            try {
                r.setSendBufferSize(1 << 20);
            } catch (IOException | RuntimeException ignored) {
                // the system's
            }
            r.bind(new InetSocketAddress(ours, 0));
            synchronized (life) {
                rtp = r;
            }
            Conn c = new Conn(s);
            conn = c;
            c.serverPort = r.getLocalPort();
            int rtpPort = negotiate(c, ours(mimes), ours, sound);
            int client = c.awaitSetup();
            if (client > 0) rtpPort = client;
            c.awaitPlay();
            InetSocketAddress to = new InetSocketAddress(s.getInetAddress(), rtpPort);
            r.connect(to);
            SecureRandom rnd = new SecureRandom();
            stream = new WfdStream((p, len) -> {
                try {
                    r.send(new DatagramPacket(p, len));
                } catch (IOException ignored) {
                    // a lost datagram costs the sink a picture until its next key frame request; RTSP tells a sink gone
                }
            }, video.codec == WfdProto.H265, video.profile, video.level, audio, quirks.leadMs * 1000L, quirks.floorKbps,
                    wish.clock != null ? wish.clock : WfdStream.since(), rnd.nextInt(), rnd.nextInt(), wish.pace);
            log(video.mode + " " + (video.codec == WfdProto.H264 ? "H.264" : "H.265") + " level " + video.level
                    + ", sound " + (audio ? "LPCM" : "none") + ", quirks " + quirks.rules);
            check();
            Thread t = new Thread(this::serveLoop, "luch-miracast");
            t.setDaemon(true);
            synchronized (life) {
                serve = t;
            }
            t.start();
            int bitrate = (int) Math.max(2_000_000, Math.min(15_000_000,
                    (long) video.mode.width * video.mode.height * video.mode.fps / 10));
            return new Format(video.codec == WfdProto.H265 ? "video/hevc" : "video/avc", video.mode.width,
                    video.mode.height, video.mode.fps, bitrate, audio ? 48_000 : 0);
        } catch (IOException | RuntimeException e) {
            release();
            if (closing) throw new IOException(STOPPED);
            throw e instanceof IOException ? (IOException) e : new IOException(e.toString(), e);
        }
    }

    private void check() throws IOException {
        if (closing) throw new IOException(STOPPED);
    }

    WfdProto.Ours ours(Set<String> mimes) {
        List<Integer> codecs = new ArrayList<>();
        if (mimes == null || mimes.contains("video/avc")) codecs.add(WfdProto.H264);
        if (mimes != null && mimes.contains("video/hevc")) codecs.add(WfdProto.H265);
        return new WfdProto.Ours(codecs, wish.maxW, wish.maxH, wish.fps, wish.baselineOnly);
    }

    /** The sink's connection to our RTSP port, from the sink alone, within CONNECT_WAIT_MS. */
    private Socket accept(ServerSocket l) throws IOException {
        long until = System.currentTimeMillis() + wish.connectWaitMs, half = until - wish.connectWaitMs / 2;
        boolean dialed = false;
        l.setSoTimeout(500);
        while (true) {
            check();
            String no = reach.refused();
            if (no != null) throw new IOException(reach.name() + " " + no);
            if (System.currentTimeMillis() > until) {
                throw new IOException(reach.name() + " did not connect (allowed on the TV? the TV asks once for a new source)");
            }
            if (!dialed && System.currentTimeMillis() > half) {
                dialed = true;
                Socket d = reach.dial();
                if (d != null) {
                    log("rtsp: the sink took our call");
                    return d;
                }
            }
            Socket s;
            try {
                s = l.accept();
            } catch (SocketTimeoutException again) {
                continue;
            }
            if (reach.accepts(s.getInetAddress())) return s;
            log("a connection that is not the sink's, closed");
            closeQuietly(s);
        }
    }

    /** M1 to M5: the sink's capabilities and our choice; the sink's RTP port. */
    private int negotiate(Conn c, WfdProto.Ours ours, InetAddress local, boolean sound) throws IOException {
        WfdProto.Message m1 = c.request(WfdProto.Message.request("OPTIONS", "*").header("Require", "org.wfa.wfd1.0"));
        if (m1.code != 200) throw new IOException("the sink refused OPTIONS (M1): " + m1.start());
        long until = System.currentTimeMillis() + ANSWER_MS;
        while (!c.optionsSeen) {
            if (c.next(until) == null) throw new IOException("the sink sent no OPTIONS (M2)");
        }
        List<String> all = new ArrayList<>(M3_R1);
        all.addAll(M3_MORE);
        WfdProto.Message m3 = c.request(WfdProto.Message.request("GET_PARAMETER", URI).body(WfdProto.namesBody(all)));
        if (m3.code != 200) m3 = c.request(WfdProto.Message.request("GET_PARAMETER", URI).body(WfdProto.namesBody(M3_R1)));
        if (m3.code != 200) throw new IOException("the sink refused GET_PARAMETER (M3): " + m3.start());
        caps = WfdProto.Params.parse(m3.body);
        agent = c.agent;
        quirks = WfdProto.quirks(c.agent, reach.name(), caps);
        String v1 = caps.get("wfd_video_formats"), v2 = caps.get("wfd2_video_formats");
        WfdProto.VideoFormats r1 = v1 == null ? null : WfdProto.videoFormats(v1);
        WfdProto.VideoFormats r2 = v2 == null ? null : WfdProto.wfd2VideoFormats(v2);
        video = WfdProto.choose(r1, r2, ours.baselineOnly(quirks.baselineOnly));
        if (video == null) throw new IOException("no picture both sides have (the sink: " + (v1 == null ? "none" : v1) + ")");
        String ports = caps.get("wfd_client_rtp_ports");
        if (ports == null) throw new IOException("the sink gave no RTP port (wfd_client_rtp_ports)");
        int rtpPort = WfdProto.rtpPort(ports);
        if (rtpPort < 0) throw new IOException("no UDP port for RTP in " + ports);
        String soundList = video.r2 && caps.get("wfd2_audio_codecs") != null ? caps.get("wfd2_audio_codecs")
                : caps.get("wfd_audio_codecs");
        audio = sound && soundList != null && WfdProto.playsLpcm(WfdProto.audioCodecs(soundList));
        // M4: one choice of each. A Samsung ends the session after SETUP without content protection and a sound codec.
        WfdProto.Params m4 = new WfdProto.Params();
        String s = audio ? WfdProto.LPCM_48K : WfdProto.NO_SOUND;
        if (video.r2) m4.set("wfd2_video_formats", video.m4()).set("wfd2_audio_codecs", s);
        else m4.set("wfd_video_formats", video.m4()).set("wfd_audio_codecs", s);
        m4.set("wfd_presentation_URL", "rtsp://" + host(local) + "/wfd1.0/streamid=0 none")
                .set("wfd_client_rtp_ports", ports)
                .set("wfd_content_protection", "none");
        if (quirks.msLowLatency && caps.has("microsoft_latency_management_capability")) {
            m4.set("microsoft_latency_management_capability", "low");
        }
        WfdProto.Message r = c.request(WfdProto.Message.request("SET_PARAMETER", URI).body(m4.body()));
        if (r.code != 200) throw new IOException("the sink refused our choice (M4: " + video.mode + "): " + r.start());
        r = c.request(WfdProto.Message.request("SET_PARAMETER", URI).body("wfd_trigger_method: SETUP\r\n"));
        if (r.code != 200) throw new IOException("the sink refused the SETUP trigger (M5): " + r.start());
        log("M3 " + caps.body().replace("\r\n", "; "));
        return rtpPort;
    }

    /** An address as a URL host: IPv6 without its zone (luchd writes them without brackets too). */
    static String host(InetAddress a) {
        String h = a.getHostAddress();
        int z = h.indexOf('%');
        return a instanceof Inet6Address && z >= 0 ? h.substring(0, z) : h;
    }

    // ---------- the stream ----------

    @Override
    public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) {
        WfdStream s = stream;
        if (s == null || over) return;
        byte[] au = key && config != null && config.length > 0 && !hasParameterSets(annexB) ? concat(config, annexB) : annexB;
        s.video(au, 0, au.length, key, captureNanos / 1000);
    }

    @Override
    public void audio(byte[] pcm, int length, long captureNanos) {
        WfdStream s = stream;
        if (s == null || over) return;
        s.audio(pcm, 0, length, captureNanos / 1000);
    }

    /** Whether an access unit already carries its SPS (H.264 7) or VPS (H.265 32) in front. */
    static boolean hasParameterSets(byte[] au) {
        for (int i = 0; i + 3 < au.length && i < 64; i++) {
            if (au[i] == 0 && au[i + 1] == 0 && au[i + 2] == 1) {
                int h = au[i + 3] & 0xff;
                if ((h & 0x1f) == 7 || ((h >> 1) & 0x3f) == 32) return true;
            }
        }
        return false;
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] o = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, o, a.length, b.length);
        return o;
    }

    // ---------- the session ----------

    private void serveLoop() {
        Conn c = conn;
        long now = System.currentTimeMillis();
        long nextKeepalive = now + wish.keepaliveMs, nextSecond = now + 1000;
        boolean keepaliveOn = quirks.keepalive;
        Map<Long, String> pending = new HashMap<>();
        int fullAsks = 0;
        String why;
        boolean bySink = true;
        while (true) {
            if (closing) {
                why = STOPPED;
                bySink = false;
                break;
            }
            String gone = reach.gone();
            if (gone != null) {
                why = gone;
                break;
            }
            now = System.currentTimeMillis();
            WfdProto.Message m;
            try {
                m = c.next(Math.min(Math.min(nextKeepalive, nextSecond), now + 1000));
            } catch (IOException e) {
                why = closing ? STOPPED : String.valueOf(e.getMessage());
                bySink = !closing;
                break;
            }
            if (m != null && !m.isRequest()) {
                String what = pending.remove(m.cseq());
                if (m.code != 200) {
                    log((what == null ? "?" : what) + " answered " + m.start());
                    if ("M16".equals(what)) keepaliveOn = false;   // an LG keeps the session without it
                }
            }
            String endedNow = null;
            for (Heard h : c.takeHeard()) {
                switch (h.kind) {
                    case Heard.IDR:
                        idrRequests++;
                        keyFrame.run();
                        break;
                    case Heard.TEARDOWN:
                        endedNow = SINK_ENDED;
                        break;
                    case Heard.SET:
                        // a Samsung in Multi View shows us in a corner until asked for the whole screen
                        if (quirks.secFullView && "multi".equals(h.params.get("wfd_sec_view_mode")) && fullAsks < 2) {
                            fullAsks++;
                            sendQuietly(c, pending, "full view", "wfd_sec_view_mode: full\r\n");
                        }
                        break;
                    case Heard.PAUSE:
                        stream.pause();
                        break;
                    case Heard.PLAY:
                        if (stream.paused()) {   // on again, from a key frame
                            stream.resume();
                            keyFrame.run();
                        }
                        break;
                    default:
                        break;
                }
            }
            if (endedNow != null) {
                why = endedNow;
                break;
            }
            now = System.currentTimeMillis();
            if (quirks.secLowLatency && !secOn && (c.secSeen || (quirks.secUnasked && now >= nextSecond))) {
                secOn = true;
                sendQuietly(c, pending, "low latency", "wfd_sec_low_latency_mode: on\r\n");
            }
            if (keepaliveOn && now >= nextKeepalive) {
                nextKeepalive = now + wish.keepaliveMs;
                try {
                    pending.put(c.send(WfdProto.Message.request("GET_PARAMETER", URI)), "M16");
                } catch (IOException e) {
                    why = String.valueOf(e.getMessage());
                    break;
                }
            }
            if (now >= nextSecond) nextSecond = now + 1000;
        }
        if (!bySink) {
            // our end: the TEARDOWN trigger, then the sink's TEARDOWN (a moment at most), then the link
            try {
                c.send(WfdProto.Message.request("SET_PARAMETER", URI).body("wfd_trigger_method: TEARDOWN\r\n"));
                long until = System.currentTimeMillis() + 2000;
                while (!c.teardownHeard && c.next(until) != null) {
                    // answered as it comes
                }
            } catch (IOException ignored) {
                // gone already
            }
        }
        log(why);
        release();
        if (bySink) ended.ended(why);
    }

    private static void sendQuietly(Conn c, Map<Long, String> pending, String what, String body) {
        try {
            pending.put(c.send(WfdProto.Message.request("SET_PARAMETER", URI).body(body)), what);
        } catch (IOException ignored) {
            // the next read tells
        }
    }

    @Override
    public void close() {
        Thread t;
        synchronized (life) {
            if (closing) return;
            closing = true;
            t = serve;
        }
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(4000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        release();
    }

    /** Frees everything once: the sockets, then the link. */
    private void release() {
        boolean end;
        synchronized (life) {
            over = true;
            closeQuietly(listener);
            closeQuietly(socket);
            if (rtp != null) rtp.close();
            end = !reachEnded;
            reachEnded = true;
        }
        if (end) {
            try {
                reach.end();
            } catch (RuntimeException e) {
                log("the link's end failed: " + e);
            }
        }
    }

    static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try {
            c.close();
        } catch (IOException ignored) {
            // closed
        }
    }

    // ---------- RTSP ----------

    /** What a sink's request meant, kept for the session to act on. */
    static final class Heard {
        static final int SETUP = 0, PLAY = 1, PAUSE = 2, TEARDOWN = 3, IDR = 4, SET = 5;
        final int kind;
        final int clientPort;
        final WfdProto.Params params;

        Heard(int kind, int clientPort, WfdProto.Params params) {
            this.kind = kind;
            this.clientPort = clientPort;
            this.params = params;
        }
    }

    /** One RTSP connection with a sink: framing, our CSeq, and the session's answers to the sink's requests. */
    static final class Conn {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final WfdProto.Decoder dec = new WfdProto.Decoder();
        private long cseq;
        String agent = "";
        final String session;
        int serverPort;
        boolean setup, playing, secSeen, optionsSeen, teardownHeard;
        private final List<Heard> heard = new ArrayList<>();

        Conn(Socket s) throws IOException {
            socket = s;
            in = s.getInputStream();
            out = s.getOutputStream();
            session = String.format(Locale.ROOT, "%08X", new SecureRandom().nextInt());
        }

        /** The Session header: the id with its timeout; Samsung answers 454 to an M16 without it. */
        String sessionHeader() {
            return session + ";timeout=" + TIMEOUT;
        }

        private synchronized void write(WfdProto.Message m) throws IOException {
            out.write(m.toBytes());
            out.flush();
        }

        /** Sends a request of ours; its CSeq, to match the answer by. */
        long send(WfdProto.Message m) throws IOException {
            long c;
            synchronized (this) {
                c = ++cseq;
            }
            m.headers.add(0, new String[] {"CSeq", Long.toString(c)});
            if (setup) m.header("Session", sessionHeader());
            write(m);
            return c;
        }

        /**
         * The next message, a request of the sink's already answered; null once {@code untilMs} passed or the sink
         * tore the session down. An IOException when the sink closed the connection or sent no RTSP.
         */
        WfdProto.Message next(long untilMs) throws IOException {
            byte[] buf = new byte[4096];
            while (true) {
                WfdProto.Message m = dec.next();
                if (m != null) {
                    if (m.isRequest()) {
                        answer(m);
                        if (teardownHeard && !heard.isEmpty() && heard.get(heard.size() - 1).kind == Heard.TEARDOWN) {
                            return null;
                        }
                    }
                    return m;
                }
                long left = untilMs - System.currentTimeMillis();
                if (left <= 0) return null;
                socket.setSoTimeout((int) Math.max(1, left));
                int n;
                try {
                    n = in.read(buf);
                } catch (SocketTimeoutException e) {
                    return null;
                }
                if (n < 0) throw new IOException("the sink closed the connection");
                dec.feed(buf, 0, n);
            }
        }

        /** Our request and its answer (the sink's requests meanwhile answered too). */
        WfdProto.Message request(WfdProto.Message m) throws IOException {
            String what = m.method;
            long c = send(m);
            long until = System.currentTimeMillis() + ANSWER_MS;
            while (true) {
                WfdProto.Message r = next(until);
                if (r != null && !r.isRequest() && r.cseq() == c) return r;
                if (r == null) {
                    if (teardownHeard) throw new IOException("the sink ended the session");
                    throw new IOException("the sink did not answer " + what);
                }
            }
        }

        /** Answers a request of the sink as the spec says, strict on the order (SETUP before PLAY). */
        private void answer(WfdProto.Message req) throws IOException {
            if (agent.isEmpty()) {
                String a = req.get("User-Agent") != null ? req.get("User-Agent") : req.get("Server");
                if (a != null) agent = a;
            }
            String cs = req.get("CSeq") == null ? "0" : req.get("CSeq");
            WfdProto.Message reply;
            switch (req.method) {
                case "OPTIONS":
                    optionsSeen = true;
                    reply = ok(cs).header("Public", PUBLIC);
                    break;
                case "SETUP": {
                    String tr = req.get("Transport") == null ? "" : req.get("Transport");
                    String up = tr.toUpperCase(Locale.ROOT);
                    if (!up.contains("RTP/AVP") || up.contains("TCP")) {
                        reply = WfdProto.Message.response(461, "Unsupported Transport").header("CSeq", cs);
                    } else {
                        int client = -1;
                        for (String p : tr.split(";", -1)) {
                            String t = p.trim();
                            if (t.startsWith("client_port=")) {
                                try {
                                    client = Integer.parseInt(t.substring(12).split("-", -1)[0]);
                                } catch (NumberFormatException ignored) {
                                    // none
                                }
                            }
                        }
                        setup = true;
                        heard.add(new Heard(Heard.SETUP, client, null));
                        reply = ok(cs).header("Session", sessionHeader())
                                .header("Transport", tr + ";server_port=" + serverPort + "-" + (serverPort + 1));
                    }
                    break;
                }
                case "PLAY":
                    if (!setup) {
                        reply = WfdProto.Message.response(455, "Method Not Valid in This State").header("CSeq", cs);
                    } else {
                        playing = true;
                        heard.add(new Heard(Heard.PLAY, 0, null));
                        reply = inSession(ok(cs)).header("Range", "npt=now-");
                    }
                    break;
                case "PAUSE":
                    playing = false;
                    heard.add(new Heard(Heard.PAUSE, 0, null));
                    reply = inSession(ok(cs));
                    break;
                case "TEARDOWN":
                    playing = false;
                    teardownHeard = true;
                    heard.add(new Heard(Heard.TEARDOWN, 0, null));
                    reply = inSession(ok(cs)).header("Connection", "close");
                    break;
                case "GET_PARAMETER":
                case "SET_PARAMETER": {
                    WfdProto.Params p = WfdProto.Params.parse(req.body);
                    for (String n : p.names()) if (n.startsWith("wfd_sec_")) secSeen = true;
                    if (p.has("wfd_idr_request")) heard.add(new Heard(Heard.IDR, 0, null));
                    else if (!p.isEmpty()) heard.add(new Heard(Heard.SET, 0, p));
                    reply = inSession(ok(cs));   // an empty GET_PARAMETER is the sink's own keep-alive
                    break;
                }
                default:
                    reply = WfdProto.Message.response(501, "Not Implemented").header("CSeq", cs);
            }
            write(reply);
        }

        private static WfdProto.Message ok(String cs) {
            return WfdProto.Message.response(200, "OK").header("CSeq", cs);
        }

        private WfdProto.Message inSession(WfdProto.Message m) {
            return setup ? m.header("Session", sessionHeader()) : m;
        }

        List<Heard> takeHeard() {
            List<Heard> h = new ArrayList<>(heard);
            heard.clear();
            return h;
        }

        /** Waits for the sink's SETUP (M6); its client port (-1 when it names none). */
        int awaitSetup() throws IOException {
            long until = System.currentTimeMillis() + SETUP_PLAY_MS;
            while (true) {
                for (int i = 0; i < heard.size(); i++) {
                    if (heard.get(i).kind == Heard.SETUP) return heard.remove(i).clientPort;
                }
                if (next(until) == null && !setup) throw new IOException("the sink sent no SETUP (M6)");
            }
        }

        /** Waits for the sink's PLAY (M7). */
        void awaitPlay() throws IOException {
            long until = System.currentTimeMillis() + SETUP_PLAY_MS;
            while (!playing) {
                if (teardownHeard) throw new IOException("the sink ended the session");
                if (next(until) == null && !playing) throw new IOException("the sink sent no PLAY (M7)");
            }
            for (int i = heard.size() - 1; i >= 0; i--) if (heard.get(i).kind == Heard.PLAY) heard.remove(i);
        }
    }
}
