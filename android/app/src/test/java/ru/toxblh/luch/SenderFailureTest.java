// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** What the phone sender reports as an error: real failures, not a "no" or a TV out of reach (LUCH-P, 1P, Q, 25, U). */
public class SenderFailureTest {
    @Test
    public void refusalsAndUnreachableReceiversAreNotErrors() {
        assertTrue(Sender.expectedFailure(new Link.Refused("denied", null, 0)));
        assertTrue(Sender.expectedFailure(new java.net.SocketTimeoutException("failed to connect")));
        assertTrue(Sender.expectedFailure(new java.net.ConnectException("refused")));
        assertTrue(Sender.expectedFailure(new java.net.NoRouteToHostException("no route")));
    }

    @Test
    public void aCodecFailureIs() {
        assertFalse(Sender.expectedFailure(new IllegalStateException("encoder")));
        assertFalse(Sender.expectedFailure(new java.io.IOException("other")));
    }
}
