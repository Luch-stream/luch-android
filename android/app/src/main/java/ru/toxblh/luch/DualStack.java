// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.UnknownHostException;

/**
 * The receiver's ports on IPv4 and IPv6 together (PROTOCOL.md 2): one socket on {@code ::} with IPV6_V6ONLY off,
 * which Android's and the JDK's sockets are (an IPv4 peer is then {@code ::ffff:a.b.c.d}, which Java already gives
 * as the Inet4Address; {@link Address#of} maps it too). A system without IPv6 gets the IPv4 wildcard.
 */
final class DualStack {
    private DualStack() {
    }

    static InetAddress any6() {
        try {
            return InetAddress.getByAddress(new byte[16]);
        } catch (UnknownHostException e) {
            throw new AssertionError(e);
        }
    }

    /** Binds {@code s} to {@code port} of both families (0: any free one). */
    static void bind(ServerSocket s, int port) throws IOException {
        try {
            s.bind(new InetSocketAddress(any6(), port));
        } catch (java.net.BindException taken) {
            throw taken;
        } catch (SocketException noV6) {
            if (s.isBound()) throw noV6;
            s.bind(new InetSocketAddress(port));
        }
    }

    /** A datagram socket on {@code port} of both families (0: any free one). */
    static DatagramSocket udp(int port) throws SocketException {
        try {
            return new DatagramSocket(new InetSocketAddress(any6(), port));
        } catch (java.net.BindException taken) {
            throw taken;
        } catch (SocketException noV6) {
            return new DatagramSocket(port);
        }
    }
}
