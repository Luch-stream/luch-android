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

    /** Whether a bind failed for the port being taken (EADDRINUSE), not for the family or address (EADDRNOTAVAIL). */
    static boolean taken(SocketException e) {
        String m = String.valueOf(e.getMessage());
        return e instanceof java.net.BindException && (m.contains("EADDRINUSE") || m.contains("in use"));
    }

    /** Binds {@code s} to {@code port} of both families (0: any free one). */
    static void bind(ServerSocket s, int port) throws IOException {
        try {
            s.bind(new InetSocketAddress(any6(), port));
        } catch (SocketException e) {
            // the port taken is the caller's to handle; anything else (no IPv6 here, EADDRNOTAVAIL included, which
            // also comes as a BindException) is the IPv4 wildcard then
            if (taken(e) || s.isBound()) throw e;
            s.bind(new InetSocketAddress(port));
        }
    }

    /** A datagram socket on {@code port} of both families (0: any free one). */
    static DatagramSocket udp(int port) throws SocketException {
        try {
            return new DatagramSocket(new InetSocketAddress(any6(), port));
        } catch (SocketException e) {
            if (taken(e)) throw e;
            return new DatagramSocket(port);
        }
    }
}
