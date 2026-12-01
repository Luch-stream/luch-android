// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;

import org.junit.After;
import org.junit.Test;

/** mDNS repeats itself: the status screen is redrawn (and the remote's focus moved) only when a list really changes. */
public class LuchListsTest {
    private final int[] calls = {0};
    private final Luch.Listener listener = () -> calls[0]++;

    @After
    public void tearDown() {
        Luch.removeListener(listener);
        Luch.gone("test-sender");
        Luch.receiverGone("test-receiver");
    }

    @Test
    public void theSameAnnouncementAgainChangesNothing() {
        Luch.addListener(listener);
        Luch.nearby("test-sender", new Luch.Peer("id1", "Linux Laptop", "192.168.1.20"));
        Luch.nearby("test-sender", new Luch.Peer("id1", "Linux Laptop", "192.168.1.20"));
        assertEquals(1, calls[0]);
        Luch.nearby("test-sender", new Luch.Peer("id1", "Linux Laptop", "192.168.1.21"));
        assertEquals("a new address is a change", 2, calls[0]);

        Luch.receiver("test-receiver", new Luch.Receiver("r1", "Living room TV", "TV", "192.168.1.50", 47800, "hevc", 47802));
        Luch.receiver("test-receiver", new Luch.Receiver("r1", "Living room TV", "TV", "192.168.1.50", 47800, "hevc", 47802));
        assertEquals(3, calls[0]);
        Luch.receiver("test-receiver", new Luch.Receiver("r1", "Living room TV", "TV", "192.168.1.50", 47800, "hevc", 0));
        assertEquals(4, calls[0]);
    }
}
