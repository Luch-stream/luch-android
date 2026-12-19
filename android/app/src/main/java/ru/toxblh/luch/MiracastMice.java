// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * The phone's screen on a Miracast sink on the normal network (MS-MICE: Windows' Wireless Display, Surface Hub,
 * Microsoft's adapters, some TVs), as luchd's wfd/mice.rs reaches one: found as {@code _display._tcp}, told on TCP
 * 7250 that a source is ready (SOURCE_READY: our name, our RTSP port, our id); it then connects to our RTSP port and
 * the session goes on as over Wi-Fi Direct (WfdSession). STOP_PROJECTION ends it, from either side. No Wi-Fi Direct,
 * no system permission: this one an app can do.
 *
 * A sink set to ask for a PIN closes the connection on a plain SOURCE_READY (its answer is {@link #REFUSED}); the
 * secure way (SESSION_REQUEST, a DTLS handshake carried in SECURITY_HANDSHAKE, the PIN proved both ways) is
 * {@link #secure} and {@link #pin}, then the same SOURCE_READY sealed. Plain Java.
 */
final class MiracastMice extends WfdSession {
    /** The sink closed the 7250 connection instead of connecting to our RTSP port (a PIN asked for, or Deny). */
    static final String REFUSED = "refused the invitation";
    /** It could not be reached on 7250: the way is closed, another may be tried (Wi-Fi Direct). */
    static final String UNREACHABLE = "cannot be reached over MS-MICE";
    private static final int CONNECT_MS = 5000;

    MiracastMice(InetSocketAddress sink, String sinkName, String ourName, Wish wish) {
        super(new Link(sink, sinkName, ourName), wish);
    }

    /** Whether a failure before any picture leaves room for another way to the same TV: only an unreachable one. */
    static boolean worthAnotherWay(String why) {
        return why != null && why.contains(UNREACHABLE);
    }

    /** The secure way's first half: SESSION_REQUEST asking for a PIN (the sink shows it now), then the DTLS handshake. */
    void secure() throws IOException {
        ((Link) reach).secure();
    }

    /** The PIN the person typed, proved to the sink and the sink's proof checked; a wrong one ends this connection. */
    void pin(String typed) throws IOException {
        ((Link) reach).pin(typed);
    }

    /** The 7250 connection: whole messages each way, their TLVs sealed once a DTLS session is agreed. */
    static final class Link implements Reach {
        private final InetSocketAddress sink;
        private final String sinkName, ourName;
        private final byte[] id = new byte[16];
        private Socket socket;
        private InputStream in;
        private OutputStream out;
        private InetAddress local;
        private MiceDtls.Session dtls;
        private final byte[] buf = new byte[64 * 1024];
        private int have;
        /** What the reader saw: the connection closed, STOP_PROJECTION. */
        private volatile boolean closed, stopped;
        private Thread reader;

        Link(InetSocketAddress sink, String sinkName, String ourName) {
            this.sink = sink;
            this.sinkName = sinkName == null ? "" : sinkName;
            this.ourName = ourName;
            new SecureRandom().nextBytes(id);
        }

        @Override
        public synchronized void prepare() throws IOException {
            if (socket != null) return;
            Socket s = new Socket();
            try {
                s.connect(sink, CONNECT_MS);
            } catch (IOException e) {
                WfdSession.closeQuietly(s);
                throw new IOException(sinkName + " " + UNREACHABLE + " (" + e.getClass().getSimpleName() + ")");
            }
            s.setTcpNoDelay(true);
            socket = s;
            in = s.getInputStream();
            out = s.getOutputStream();
            local = s.getLocalAddress();   // the PIN is proved with the address this connection really comes from
        }

        @Override
        public boolean accepts(InetAddress from) {
            return sink.getAddress().equals(from);
        }

        /** A MICE sink always calls us (SOURCE_READY said where). */
        @Override
        public Socket dial() {
            return null;
        }

        @Override
        public InetAddress local() {
            return local;
        }

        @Override
        public int rtspPort() {
            return 0;
        }

        @Override
        public String name() {
            return sinkName;
        }

        synchronized void send(Mice.Msg m) throws IOException {
            byte[] b = dtls != null && m.command != Mice.SECURITY_HANDSHAKE ? Mice.frame(m.command, dtls.seal(m.tlvBytes()))
                    : m.toBytes();
            out.write(b);
            out.flush();
        }

        /** The next message within {@code ms}; null when the other side closed. Only before the reader runs. */
        Mice.Msg recv(int ms) throws IOException {
            socket.setSoTimeout(ms);
            while (true) {
                int size = Mice.frameLength(buf, have);
                if (size > buf.length) throw new IOException("a MICE message of " + size + " bytes");
                if (size > 0 && have >= size) {
                    Mice.Msg m = new Mice.Msg(buf[3] & 0xff);
                    byte[] p = Arrays.copyOfRange(buf, 4, size);
                    if (dtls != null && m.command != Mice.SECURITY_HANDSHAKE) p = dtls.open(p);
                    m.tlvs.addAll(Mice.parseTlvs(p, 0, p.length));
                    System.arraycopy(buf, size, buf, 0, have - size);
                    have -= size;
                    return m;
                }
                int n;
                try {
                    n = in.read(buf, have, buf.length - have);
                } catch (java.net.SocketTimeoutException e) {
                    throw new IOException("the sink did not answer in time");
                }
                if (n < 0) return null;
                have += n;
            }
        }

        private Mice.Msg expect(int want, int ms) throws IOException {
            Mice.Msg m = recv(ms);
            if (m == null) throw new IOException("the sink closed the Miracast connection");
            if (m.command != want) throw new IOException("the sink sent MICE " + m.command + " instead of " + want);
            return m;
        }

        void secure() throws IOException {
            prepare();
            send(Mice.sessionRequest(ourName, id, Mice.OPT_DTLS | Mice.OPT_PIN));
            MiceDtls.Client client = new MiceDtls.Client(ourName);
            send(Mice.securityHandshake(client.hello(), id));
            for (int i = 0; i < 32; i++) {
                Mice.Msg m = expect(Mice.SECURITY_HANDSHAKE, 3000);
                byte[] token = m.tlv(Mice.TLV_SECURITY_TOKEN);
                if (token == null) throw new IOException("a SECURITY_HANDSHAKE without its token");
                for (byte[] d : client.handle(token)) send(Mice.securityHandshake(d, id));
                if (client.session() != null) {
                    dtls = client.session();
                    return;
                }
            }
            throw new IOException("the DTLS handshake did not end in 32 messages");
        }

        void pin(String typed) throws IOException {
            String pin = Mice.cleanPin(typed);
            if (pin == null) throw new IOException("the PIN is " + Mice.PIN_DIGITS + " digits, as shown on the TV");
            if (dtls == null) throw new IOException("no secure connection to the sink");
            send(Mice.pinChallenge(Mice.pinHash(pin, local), id));
            Mice.Msg r;
            try {
                r = expect(Mice.PIN_RESPONSE, 3000);
            } catch (IOException e) {
                drop();
                throw e;
            }
            byte[] reason = r.tlv(Mice.TLV_PIN_RESPONSE_REASON), theirs = r.tlv(Mice.TLV_PIN_CHALLENGE);
            int why = reason == null || reason.length == 0 ? -1 : reason[0] & 0xff;
            if (why == Mice.PIN_ACCEPTED && theirs != null && Arrays.equals(theirs, Mice.pinHash(pin, sink.getAddress()))) return;
            drop();
            if (why == Mice.PIN_ACCEPTED) throw new IOException("the sink took the PIN but could not prove it knew it: not trusted");
            if (why == Mice.PIN_WRONG) throw new IOException("wrong PIN: start again for a new one");
            throw new IOException("the sink refused the PIN (" + why + ")");
        }

        private synchronized void drop() {
            WfdSession.closeQuietly(socket);
            socket = null;
            dtls = null;
            have = 0;
        }

        @Override
        public void invite(int port) throws IOException {
            send(Mice.sourceReady(ourName, port, id));
            // from now on a reader watches the connection: its close before RTSP is a refusal, STOP_PROJECTION the end
            Thread t = new Thread(() -> {
                try {
                    while (true) {
                        Mice.Msg m = recv(0);
                        if (m == null) break;
                        if (m.command == Mice.STOP_PROJECTION) stopped = true;
                    }
                } catch (IOException ignored) {
                    // closed
                }
                closed = true;
            }, "luch-mice");
            t.setDaemon(true);
            reader = t;
            t.start();
        }

        @Override
        public String refused() {
            return closed || stopped ? REFUSED : null;
        }

        /** STOP_PROJECTION ends it; the 7250 connection's close alone does not (RTSP tells a sink that is gone). */
        @Override
        public String gone() {
            return stopped ? SINK_STOPPED : null;
        }

        @Override
        public void end() {
            Socket s;
            synchronized (this) {
                s = socket;
            }
            if (s == null) return;
            try {
                if (!closed) send(Mice.stopProjection(ourName, id));
            } catch (IOException ignored) {
                // gone
            }
            drop();
        }
    }
}
