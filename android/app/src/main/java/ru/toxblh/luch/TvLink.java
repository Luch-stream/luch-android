// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;

/**
 * A show's connection to a TV, in Luch's own messages (PROTOCOL.md 3, 4a, 4b): {@link Link} to a Luch receiver, or
 * {@link OtherLink}, which speaks Cast, DLNA or AirPlay to a TV without Luch and answers as a receiver would. So the
 * share screen, the gallery and the notification (CastService) drive both the same way.
 */
interface TvLink extends Closeable {
    /** Says hello (pairing on the way for a Luch receiver); the welcome, which says what the TV takes. */
    JSONObject hello(JSONObject hello, String receiverId, Link.Pins pins, Link.Ui ui)
            throws IOException, JSONException, InterruptedException;

    /** Sends {@code msg} and waits for the answer of type {@code ok}; a refusal throws. */
    JSONObject request(JSONObject msg, String ok, Link.Ui ui) throws IOException, JSONException;

    void send(JSONObject msg) throws IOException;

    /** The next message from the TV, waiting at most {@code ms}: SocketTimeoutException, or EOFException once it is gone. */
    JSONObject next(long ms) throws IOException;

    /**
     * Milliseconds since any sign of life from the TV, its pings too: {@link #next} gives those to nobody. A link whose
     * next() counts them itself says it has been quiet for ever.
     */
    default long quietMs() {
        return Long.MAX_VALUE;
    }

    /** This phone's address towards the TV, where it serves what it shares. */
    InetAddress localAddress();

    InetAddress peerAddress();

    @Override
    void close();
}
