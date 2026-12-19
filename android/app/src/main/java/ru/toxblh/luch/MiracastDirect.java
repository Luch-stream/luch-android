// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * The phone's screen on a Miracast TV over Wi-Fi Direct (the TVs that are no MS-MICE sink: most Samsung, LG, Sony,
 * Roku, projectors), though Android keeps Miracast to the system. It climbs DirectWays' ladder: our WFD IE in the air
 * if any way lets it (expected not), a plain Wi-Fi Direct group with the TV in every owner arrangement, then the
 * session luchd's p2p/session.rs runs on the group: our RTSP server on 7236 (the TV connects) or our call to the TV's
 * 7236. Each step's outcome is logged as a code ({@link DirectWays.Report}), never a name or an address.
 *
 * The radio is behind {@link Radio}: P2pRadio on a phone, a loopback one in the JVM tests (MiracastDirectTest).
 */
final class MiracastDirect extends WfdSession {
    /** No owner arrangement made a group with the TV. */
    static final String NO_GROUP = "made no Wi-Fi Direct group";
    static final String GROUP_ENDED = "the Wi-Fi Direct group ended";

    /** What MiracastDirect needs of Wi-Fi Direct; every call blocks (never on the main thread). */
    interface Radio {
        /** Why this phone cannot try at all (no permission, Wi-Fi off), null when it can. */
        String unavailable();

        /** Build.VERSION.SDK_INT. */
        int sdk();

        /** The TV found again before connecting (the system connects only to a peer it saw lately). */
        boolean find(long ms);

        /** Whether the TV owns a group already (it is joined then). */
        boolean tvOwnsAGroup();

        /** One way to put {@code ie} (DirectWays.wfdIe) in our P2P frames: a DirectWays outcome code. */
        String announce(String way, byte[] ie);

        /** One group try: a DirectWays outcome code (OK once the group is formed with the TV). */
        String group(DirectWays.Group how, long waitMs);

        /** Our address in the group. */
        InetAddress local();

        /** The TV's address when it owns the group; null when we own it (its lease is not told to apps). */
        InetAddress peer();

        /** Whether the group is still up. */
        boolean up();

        /** The group removed, our IE taken back, the channel closed. */
        void remove();
    }

    private final Air air;

    MiracastDirect(Radio radio, String sinkName, Wish wish) {
        this(new Air(radio, sinkName, RTSP_PORT), wish);
    }

    MiracastDirect(Air air, Wish wish) {
        super(air, wish);
        this.air = air;
    }

    /** {@code r} runs once the group with the TV is up (on the opening thread), before the TV is called. */
    void onGroupUp(Runnable r) {
        air.groupUp = r;
    }

    /** What was tried and how it went, in codes: "vendor_ie:denied wfd_info:hidden tv_go:ok rtsp:accepted". */
    String report() {
        return air.report.toString();
    }

    static final class Air implements Reach {
        final DirectWays.Report report = new DirectWays.Report();
        private final Radio radio;
        private final String name;
        private final int port;
        private volatile boolean formed;
        volatile Runnable groupUp;

        Air(Radio radio, String name, int port) {
            this.radio = radio;
            this.name = name == null ? "" : name;
            this.port = port;
        }

        @Override
        public void prepare() throws IOException {
            String why = radio.unavailable();
            if (why != null) throw new IOException("Wi-Fi Direct: " + why);
            byte[] ie = DirectWays.wfdIe(port);
            for (String way : DirectWays.announce(radio.sdk())) report.add(way, radio.announce(way, ie));
            report.add("find", radio.find(10_000) ? DirectWays.OK : DirectWays.TIMEOUT);
            int attempt = 0;
            for (DirectWays.Group g : DirectWays.groups(radio.tvOwnsAGroup())) {
                String out = radio.group(g, DirectWays.waitMs(attempt++));
                report.add(g.code, out);
                if (DirectWays.OK.equals(out)) {
                    formed = true;
                    log("direct: " + report);
                    Runnable up = groupUp;
                    if (up != null) up.run();
                    return;
                }
            }
            log("direct: " + report);
            radio.remove();
            throw new IOException(name + " " + NO_GROUP + " (" + report + ")");
        }

        @Override
        public boolean accepts(InetAddress from) {
            InetAddress peer = radio.peer();
            if (peer != null) return peer.equals(from);
            InetAddress local = radio.local();
            return local == null || from.isLoopbackAddress() && local.isLoopbackAddress()
                    || DirectWays.sameGroup(local.getAddress(), from.getAddress());
        }

        @Override
        public Socket dial() {
            InetAddress peer = radio.peer();
            if (peer == null) {
                report.add(DirectWays.RTSP, "no_peer");
                return null;
            }
            Socket s = new Socket();
            try {
                InetAddress local = radio.local();
                if (local != null) s.bind(new InetSocketAddress(local, 0));
                s.connect(new InetSocketAddress(peer, port), 3000);
                report.add(DirectWays.RTSP, "dialed");
                return s;
            } catch (IOException e) {
                WfdSession.closeQuietly(s);
                report.add(DirectWays.RTSP, "dial_" + DirectWays.FAILED);
                return null;
            }
        }

        @Override
        public InetAddress local() {
            return radio.local();
        }

        @Override
        public int rtspPort() {
            return port;
        }

        /** Over Wi-Fi Direct the TV calls by itself once the group is up: our IE (or its default) named 7236. */
        @Override
        public void invite(int port) {
        }

        @Override
        public String refused() {
            return formed && !radio.up() ? GROUP_ENDED : null;
        }

        @Override
        public String gone() {
            return formed && !radio.up() ? GROUP_ENDED : null;
        }

        @Override
        public void end() {
            log("direct: " + report);
            radio.remove();
        }

        @Override
        public String name() {
            return name;
        }
    }
}
