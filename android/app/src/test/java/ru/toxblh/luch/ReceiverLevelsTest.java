// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * The receiver's side of the levels a sender shows next to the TV (PROTOCOL.md 1b, 4e): a sender's menu asking with a
 * probe while another sender shows here touches nothing, the battery's news reaches the connected senders, and an
 * older sender's "unknown" answer to that news is not logged.
 */
public class ReceiverLevelsTest {
    /** A connected sender's control channel, keeping what it was sent. */
    private static final class Heard implements MirrorSession.Control {
        final List<JSONObject> got = new ArrayList<>();

        @Override
        public synchronized void send(JSONObject msg) {
            got.add(msg);
        }
    }

    private final Heard showing = new Heard();

    @After
    public void leave() {
        ControlServer.SENDERS.remove(showing);
    }

    @Test
    public void aProbeDuringAnotherSendersShowIsOnlyAnswered() throws Exception {
        ControlServer.SENDERS.add(showing);
        for (boolean secure : new boolean[]{false, true}) {
            for (boolean token : new boolean[]{false, true}) {
                JSONObject hello = new JSONObject().put("t", "hello").put("v", 1).put("probe", true)
                        .put("id", "phone-2").put("name", "Phone");
                // Not let in (no list, no toast, no bench), not asked about on the TV, nothing for Bluetooth.
                assertEquals(ControlServer.Arrival.PROBE, ControlServer.arrival(hello, secure, false, token));
                assertEquals(ControlServer.Arrival.PROBE, ControlServer.arrival(hello, secure, true, token));
            }
        }
        assertEquals(1, ControlServer.SENDERS.size());
        assertTrue(ControlServer.SENDERS.contains(showing));
        assertTrue("the show's sender was sent nothing", showing.got.isEmpty());
    }

    @Test
    public void aRealHelloStillComesInAsBefore() throws Exception {
        JSONObject hello = new JSONObject().put("t", "hello").put("v", 1).put("id", "phone-2");
        assertEquals(ControlServer.Arrival.LET_IN, ControlServer.arrival(hello, true, false, false));
        assertEquals(ControlServer.Arrival.LET_IN, ControlServer.arrival(hello, false, false, true));
        assertEquals(ControlServer.Arrival.ASK, ControlServer.arrival(hello, false, false, false));
        assertEquals(ControlServer.Arrival.BLE, ControlServer.arrival(hello, true, true, false));
        hello.put("probe", false);
        assertEquals(ControlServer.Arrival.ASK, ControlServer.arrival(hello, false, false, false));
    }

    @Test
    public void theBatterysNewsReachesAConnectedSender() throws Exception {
        ControlServer.SENDERS.add(showing);
        DeviceState.Tell tell = new DeviceState.Tell();
        ControlServer.broadcastDevice(tell.next(80, false));
        JSONObject again = tell.next(80, false);   // the broadcast's other news: nothing
        if (again != null) ControlServer.broadcastDevice(again);
        ControlServer.broadcastDevice(tell.next(79, true));
        assertEquals(2, showing.got.size());
        JSONObject last = showing.got.get(1);
        assertEquals("device", last.getString("t"));
        assertEquals(79, last.getInt("battery"));
        assertTrue(last.getBoolean("charging"));
    }

    @Test
    public void anOlderSendersUnknownDeviceIsNotLogged() throws Exception {
        assertTrue(ControlServer.unheardPush(new JSONObject("{\"t\":\"error\",\"code\":\"unknown\",\"for\":\"device\"}")));
        assertFalse(ControlServer.unheardPush(new JSONObject("{\"t\":\"error\",\"code\":\"unknown\",\"for\":\"bench_result\"}")));
        assertFalse(ControlServer.unheardPush(new JSONObject("{\"t\":\"error\",\"code\":\"busy\"}")));
    }
}
