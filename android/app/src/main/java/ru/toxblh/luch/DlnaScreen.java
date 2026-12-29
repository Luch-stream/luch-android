// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * The phone's screen on a DLNA renderer, the last resort: one live MPEG-TS (DlnaLive) served over HTTP on this phone,
 * given to the TV with SetAVTransportURI and Play, as luchd's live_ts. A TV's player buffers before it plays, so the
 * screen shows some seconds late ({@link DlnaLive#SCREEN_MS}); for slides and video, not for a game. 1920x1080 (or
 * less, the screen's shape kept) at 30 fps, 8 Mbit/s, High profile, a key frame every second and whenever a
 * connection joins. Plain Java but for the AAC encoder ({@link Aac}) and the TV's control ({@link Control}).
 */
final class DlnaScreen implements ScreenSink, ScreenProfile {
    /** The TV's AVTransport, as Dlna.Player calls it. */
    interface Control {
        void show(String url, String didl) throws IOException;

        /** GetTransportInfo's CurrentTransportState: "PLAYING", "STOPPED", "TRANSITIONING", ... */
        String state() throws IOException;

        void stop();
    }

    /** 16-bit little-endian stereo PCM in, AAC-LC frames with their ADTS headers out. */
    interface Aac {
        /** The PCM in; every AAC frame it completes goes to {@code out} with its first sample's time. */
        void push(byte[] pcm, int len, long ptsUs, Frames out) throws IOException;

        void close();

        interface Frames {
            void frame(byte[] adts, int off, int len, long ptsUs);
        }
    }

    interface AacMaker {
        /** An encoder for 48 kHz stereo, null where the phone has none. */
        Aac make();
    }

    static final String TV_STOPPED = "the TV stopped the screen";
    /** The TV did not answer three asks in a row (luchd's dlna.rs ends its session as "gone" then). */
    static final String TV_GONE = "the TV went away";
    /** Failed asks of the TV's state in a row that end the show, as luchd's dlna.rs. */
    static final int GONE_AFTER = 3;
    private static final int POLL_MS = 2000;
    private final Control tv;
    private final String title;
    private final AacMaker aacMaker;
    private final InetAddress tvAddress;
    private volatile Runnable keyFrame = () -> { };
    private volatile Ended ended = why -> { };
    // volatile: a Stop on another thread frees what the open made, even what it made after the Stop
    private volatile DlnaLive live;
    private volatile Aac aac;
    private volatile ServerSocket server;
    private volatile Thread serving, watching;
    private volatile boolean closing;
    private String path;
    /** The capture's first key frame is in the stream: the TV may be given the link. */
    private final java.util.concurrent.CountDownLatch firstPicture = new java.util.concurrent.CountDownLatch(1);
    /** How long the link waits for the capture's first picture before it goes to the TV anyway. */
    static final long FIRST_PICTURE_MS = 3000;
    /**
     * How long the TV's answer is waited for once it fetches the stream: some (an LG) answer Play only when they have
     * buffered enough of it, which a live stream fills no faster than it is made (luchd's start_live, LUCH-DP).
     */
    long fetchingMs = 5000;
    long pollMs = POLL_MS, fetchWithinMs = DlnaLive.FETCH_WITHIN_MS;

    DlnaScreen(InetAddress tvAddress, Control tv, String title, AacMaker aac) {
        this.tvAddress = tvAddress;
        this.tv = tv;
        this.title = title;
        this.aacMaker = aac;
    }

    @Override
    public String avcProfile() {
        return "high";
    }

    @Override
    public int keyFrameEveryMs() {
        return DlnaLive.GOP_MS;
    }

    @Override
    public void onKeyFrameWanted(Runnable ask) {
        keyFrame = ask == null ? () -> { } : ask;
    }

    @Override
    public void onEnded(Ended why) {
        ended = why == null ? w -> { } : why;
    }

    /**
     * Inside 1920x1080, the screen's shape kept, even sides: a TV's player takes 1080 lines at most, so a phone held
     * upright is a narrow picture in the middle of the TV.
     */
    static int[] size(int w, int h) {
        if (w <= 0 || h <= 0) return new int[] {1920, 1080};
        double k = Math.min(1.0, Math.min(1920.0 / w, 1080.0 / h));
        return new int[] {(int) Math.round(w * k) & ~1, (int) Math.round(h * k) & ~1};
    }

    /** Our address towards the TV (no packet sent: a UDP socket only picks the route). */
    static InetAddress localTowards(InetAddress tv) throws IOException {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(new InetSocketAddress(tv, 9));
            InetAddress a = s.getLocalAddress();
            if (a == null || a.isAnyLocalAddress()) throw new IOException("no way to the TV");
            return a;
        }
    }

    @Override
    public Format open(int screenW, int screenH, Set<String> mimes, boolean sound) throws IOException {
        try {
            return start(screenW, screenH, mimes, sound);
        } catch (IOException | RuntimeException e) {
            release();   // what was made before the failure, or after a Stop
            throw e;
        }
    }

    private Format start(int screenW, int screenH, Set<String> mimes, boolean sound) throws IOException {
        if (mimes != null && !mimes.contains("video/avc")) throw new IOException("DLNA's screen needs H.264");
        aac = sound && aacMaker != null ? aacMaker.make() : null;
        live = new DlnaLive(aac != null, () -> keyFrame.run());
        stopped();
        InetAddress local = localTowards(tvAddress);
        ServerSocket ss = new ServerSocket();
        server = ss;
        stopped();
        ss.bind(new InetSocketAddress(local, 0));
        byte[] r = new byte[8];
        new SecureRandom().nextBytes(r);
        StringBuilder token = new StringBuilder();
        for (byte b : r) token.append(String.format(Locale.ROOT, "%02x", b));
        path = "/" + token + "/" + DlnaLive.FILE;
        String host = local.getHostAddress();
        if (host.contains(":")) host = "[" + host + "]";
        String url = "http://" + host + ":" + ss.getLocalPort() + path;
        serving = new Thread(this::serve, "luch-dlna-screen");
        serving.setDaemon(true);
        serving.start();
        // The link goes to the TV once the capture runs (luchd's live_ts too): a TV probes it before it answers
        // SetAVTransportURI, and that probe must find the tables and a key frame, not a stream that has not begun.
        String didl = DlnaLive.didl(url, title);
        watching = new Thread(() -> {
            if (show(url, didl)) watch();
        }, "luch-dlna-watch");
        watching.setDaemon(true);
        watching.start();
        int[] wh = size(screenW, screenH);
        return new Format("video/avc", wh[0], wh[1], DlnaLive.FPS, DlnaLive.BITRATE, aac != null ? 48_000 : 0);
    }

    /**
     * Gives the TV the link once the first picture is in the stream (or after {@link #FIRST_PICTURE_MS} without one);
     * false when the show is over: the TV refused it, or a Stop came meanwhile (the TV stopped again after it took it).
     */
    private boolean show(String url, String didl) {
        try {
            firstPicture.await(FIRST_PICTURE_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            return false;
        }
        if (closing) return false;
        // 0 while its answer is waited for, 1 it took the link, 2 it refused, 3 the show went on without the answer
        java.util.concurrent.atomic.AtomicInteger answer = new java.util.concurrent.atomic.AtomicInteger();
        Thread asks = new Thread(() -> {
            try {
                tv.show(url, didl);
                answer.compareAndSet(0, 1);
                if (closing) tv.stop();   // the Stop's own came before the TV took the link: stopped again after it
            } catch (IOException e) {
                // A late refusal is one still; no answer at all from a TV that fetches the stream is not.
                boolean waited = answer.compareAndSet(0, 2);
                if (waited || !(e instanceof SocketTimeoutException)) {
                    finish(DlnaLive.LIVE_REFUSED + " (" + e.getMessage() + ")");
                }
            }
        }, "luch-dlna-show");
        asks.setDaemon(true);
        asks.start();
        long from = System.nanoTime();
        while (!closing && answer.get() == 0) {
            // It fetches the stream: it took the link, and its state is asked from now on.
            if (live.fetched() && (System.nanoTime() - from) / 1_000_000 >= fetchingMs && answer.compareAndSet(0, 3)) break;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return !closing && answer.get() != 2;
    }

    /** A Stop came during the open: it goes no further (open frees what it made). */
    private void stopped() throws IOException {
        if (closing) throw new IOException("stopped");
    }

    @Override
    public void video(byte[] annexB, long captureNanos, boolean key, byte[] config) {
        DlnaLive l = live;
        if (l == null) return;
        byte[] au = key && config != null && !WfdSession.hasParameterSets(annexB) ? WfdSession.concat(config, annexB) : annexB;
        l.picture(au, 0, au.length, key, captureNanos / 1000);
        if (key) firstPicture.countDown();
    }

    @Override
    public void audio(byte[] pcm, int length, long captureNanos) throws IOException {
        Aac a = aac;
        DlnaLive l = live;
        if (a == null || l == null) return;
        a.push(pcm, length, captureNanos / 1000, l::adts);
    }

    private void serve() {
        while (!closing) {
            Socket s;
            try {
                s = server.accept();
            } catch (IOException e) {
                return;
            }
            Thread t = new Thread(() -> answer(s), "luch-dlna-client");
            t.setDaemon(true);
            t.start();
        }
    }

    private void answer(Socket s) {
        try (Socket c = s) {
            c.setSoTimeout(10_000);
            String req = readHead(c.getInputStream());
            if (req == null) return;
            String[] line = req.substring(0, Math.max(0, req.indexOf("\r\n"))).split(" ");
            OutputStream o = c.getOutputStream();
            if (line.length < 2 || !line[1].equals(path) || !("GET".equals(line[0]) || "HEAD".equals(line[0]))) {
                o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                return;
            }
            boolean features = req.toLowerCase(Locale.ROOT).contains("\r\ngetcontentfeatures.dlna.org:");
            o.write(DlnaLive.head(features).getBytes(StandardCharsets.US_ASCII));
            o.flush();
            if ("HEAD".equals(line[0])) return;
            DlnaLive.Client cl = live.join();
            if (cl == null) return;
            try {
                while (!closing && !live.over()) {
                    byte[] b = cl.queue.poll(500, TimeUnit.MILLISECONDS);
                    if (b != null) o.write(b);
                }
            } finally {
                cl.gone = true;
            }
        } catch (IOException | InterruptedException ignored) {
            // the TV went away
        }
    }

    private static String readHead(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        while (b.length() < 8192) {
            int c;
            try {
                c = in.read();
            } catch (SocketTimeoutException e) {
                return null;
            }
            if (c < 0) return null;
            b.append((char) c);
            if (b.length() >= 4 && b.substring(b.length() - 4).equals("\r\n\r\n")) return b.toString();
        }
        return null;
    }

    /** A key frame every second; the TV's state: its stop ends the show, as does a link never fetched. */
    private void watch() {
        long started = System.currentTimeMillis(), lastPoll = 0;
        boolean played = false;
        int failures = 0;
        while (!closing) {
            keyFrame.run();
            try {
                Thread.sleep(DlnaLive.GOP_MS);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.currentTimeMillis();
            if (!live.fetched() && now - started > fetchWithinMs) {
                finish(DlnaLive.LIVE_UNFETCHED);
                return;
            }
            if (now - lastPoll < pollMs) continue;
            lastPoll = now;
            String st;
            try {
                st = tv.state();
                failures = 0;
            } catch (IOException e) {
                if (++failures >= GONE_AFTER && !closing) {
                    finish(TV_GONE);
                    return;
                }
                continue;
            }
            if (closing) return;
            if ("PLAYING".equals(st) || "PAUSED_PLAYBACK".equals(st)) played = true;
            else if ("ERROR".equals(st)) {
                finish(DlnaLive.failure(live.fetched()));
                return;
            } else if (played && ("STOPPED".equals(st) || "NO_MEDIA_PRESENT".equals(st))) {
                finish(TV_STOPPED);
                return;
            }
        }
    }

    private void finish(String why) {
        if (closing) return;
        closing = true;
        release();
        ended.ended(why);
    }

    @Override
    public void close() {
        if (closing) return;
        closing = true;
        // The stream and its server end first; the TV's Stop goes aside: a renderer that never answers it (up to
        // its SOAP timeouts) does not hold the one who stopped.
        release();
        Thread w = watching;
        if (w != null) w.interrupt();
        Thread stop = new Thread(tv::stop, "luch-dlna-stop");
        stop.setDaemon(true);
        stop.start();
    }

    private synchronized void release() {
        DlnaLive l = live;
        if (l != null) l.end();
        WfdSession.closeQuietly(server);
        Aac a = aac;
        aac = null;
        if (a != null) a.close();
    }

    /** Dlna's AVTransport for an OtherTv. */
    static Control control(OtherTv t) {
        Dlna.Player p = new Dlna.Player(t);
        return new Control() {
            @Override
            public void show(String url, String didl) throws IOException {
                p.showLive(url, didl);
            }

            @Override
            public String state() throws IOException {
                return TvXml.text(Dlna.call(t.avTransport, t.avType, 5000, "GetTransportInfo", "InstanceID", "0"),
                        "CurrentTransportState");
            }

            @Override
            public void stop() {
                try {
                    Dlna.call(t.avTransport, t.avType, 5000, "Stop", "InstanceID", "0");
                } catch (IOException ignored) {
                    // gone
                }
            }
        };
    }
}
