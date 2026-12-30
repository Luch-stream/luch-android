// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Photos from a sender (PROTOCOL.md, section 4a): the sender lists links to its files, this device fetches them from the
 * sender's own address only and shows them full screen. One at a time, like a mirroring session.
 */
final class PhotoSession {
    static final int MAX_ITEMS = 200;

    static volatile PhotoSession current;

    static final class Item {
        final String url, mime, name;
        /** The same photo as an HDR10 HEVC key frame (PROTOCOL.md 4a); null: none. */
        final String hdr;

        Item(String url, String mime, String name, String hdr) {
            this.url = url;
            this.mime = mime;
            this.name = name;
            this.hdr = hdr;
        }
    }

    final MirrorSession.Control control;
    final String address;
    /** The way to the sender's links (a link-local one through the control connection's interface); null: the system's. */
    final SenderPath path;
    final List<Item> items = new ArrayList<>();
    volatile int index;

    private PhotoSession(MirrorSession.Control control, String address) {
        this.control = control;
        this.address = address;
        this.path = SenderPath.of(control);
    }

    /** Takes the list, checks that every link points at the sender; the caller opens the screen (ScreenOpener). */
    static PhotoSession open(Context context, MirrorSession.Control control, String senderAddress, JSONObject msg) throws IOException {
        JSONArray list = msg.optJSONArray("items");
        if (list == null || list.length() == 0) throw new IOException("no items");
        PhotoSession s = new PhotoSession(control, senderAddress);
        for (int i = 0; i < Math.min(list.length(), MAX_ITEMS); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            String url = o.optString("url");
            onSender(url, senderAddress);
            JSONObject h = o.optJSONObject("hdr");
            String hdr = h != null && "video/hevc".equals(h.optString("mime")) ? h.optString("url") : null;
            if (hdr != null) onSender(hdr, senderAddress);
            s.items.add(new Item(url, o.optString("mime", "image/jpeg"), o.optString("name"), hdr));
        }
        if (s.items.isEmpty()) throw new IOException("no items");
        s.index = Math.max(0, Math.min(msg.optInt("index", 0), s.items.size() - 1));
        PhotoSession old = current;
        current = s;
        if (old != null) old.control.send(stop("replaced"));
        return s;
    }

    /**
     * Only plain http to the address the control connection came from: a link must not make this device fetch from
     * anywhere else on the network.
     */
    private static void onSender(String url, String senderAddress) throws IOException {
        java.net.URI u;
        try {
            u = new java.net.URI(url);
        } catch (java.net.URISyntaxException e) {
            throw new IOException("bad url");
        }
        // The host as an address (an IPv6 one in brackets, without a zone: PROTOCOL.md 2), the sender's.
        if (!"http".equals(u.getScheme()) || u.getHost() == null || !Address.sameHost(u.getHost(), senderAddress)) {
            throw new IOException("link not on the sender");
        }
    }

    static JSONObject stop(String reason) {
        try {
            return new JSONObject().put("t", "stop").put("by", "receiver").put("reason", reason);
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    /** The sender said stop, or its connection went. */
    static void closeFrom(MirrorSession.Control control) {
        PhotoSession s = current;
        if (s == null || s.control != control) return;
        current = null;
        PhotoActivity.finishFromOutside();
    }
}
