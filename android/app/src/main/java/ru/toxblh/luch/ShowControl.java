// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.SocketTimeoutException;

/**
 * A button of a TV's show pressed on this phone (PROTOCOL.md 4o): a connection of its own that only controls, with
 * want ["control"] (the TV shows nothing for it), the media_cmd, a moment for the TV's refusal, then bye.
 */
final class ShowControl {
    private ShowControl() {
    }

    /** How long the TV has to refuse; silence is a yes (the next show_state says what happened). */
    static final int REFUSAL_MS = 1500;

    /**
     * Sends {@code cmd} on {@code l}, already let in: the TV's refusal's detail, or null. What it hears meanwhile goes
     * to {@code receiverId}'s levels and show (null: nowhere). Plain Java (luch-parity drives it over a fake's port).
     */
    static String send(Link l, JSONObject cmd, String receiverId) throws IOException, JSONException {
        l.send(cmd);
        long until = System.currentTimeMillis() + REFUSAL_MS;
        try {
            while (true) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return null;
                JSONObject m = l.next(left);
                // The TV's next show_state says what the press did: the TVs page shows it at once (4o).
                if (receiverId != null) TvLevels.heard(receiverId, m);
                if ("error".equals(m.optString("t")) && "media_cmd".equals(m.optString("for"))) {
                    String d = m.optString("detail");
                    return d.isEmpty() ? m.optString("code", "refused") : d;
                }
            }
        } catch (SocketTimeoutException quiet) {
            return null;
        } finally {
            l.close();
        }
    }

    /**
     * Presses {@code b} on the TV {@code to}: only a paired one (the TV lets nobody else control another's show). The
     * refusal's detail, or null. Network: not on the main thread.
     */
    static String press(Context context, Luch.Receiver to, TvShow.Button b) {
        Link.Pins pins = Link.pins(context);
        if (pins.get(to.id) == null) return "pair with this TV first";
        try {
            JSONObject hello = Link.helloFrom(context, "control");
            return press(Link.open(context, to), hello, to, pins, b);
        } catch (IOException | JSONException | RuntimeException e) {
            Log.i(LuchService.TAG, "show control to " + to.name + " failed: " + e);
            return e.getMessage() == null ? "the TV did not answer" : e.getMessage();
        }
    }

    /**
     * The press on {@code l}, open to {@code to} (TLS for a paired TV): {@code hello} (want control) held to the TV's
     * pin in {@code pins}, then the command. The refusal's detail, or null. Plain Java: luch-parity opens the link with
     * an identity and pins of its own.
     */
    static String press(Link l, JSONObject hello, Luch.Receiver to, Link.Pins pins, TvShow.Button b) {
        try {
            l.hello(hello, to.id, pins, new Link.Ui() {
                @Override
                public void allowOnTv() {
                }

                @Override
                public String code() {
                    return null;   // a pin that no longer holds: this is no moment to pair
                }
            });
            String no = send(l, b.command(), to.id);
            l = null;
            return no;
        } catch (IOException | JSONException | InterruptedException | RuntimeException e) {
            Log.i(LuchService.TAG, "show control to " + to.name + " failed: " + e);
            return e.getMessage() == null ? "the TV did not answer" : e.getMessage();
        } finally {
            if (l != null) l.close();
        }
    }
}
