// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * The receivers added by their address (the scan screen's "Enter IP address"): mDNS and the sweep stop at this phone's
 * own LAN, a TV on another network that is routed to stays unseen. Kept on this phone, newest first, and asked on
 * every sweep like the sweep's own finds (LanSweep), on whatever network they are: listed while they answer.
 */
final class ByAddress {
    private ByAddress() {}

    static final String KEY = "by_address";
    /** The most kept; the oldest goes. */
    static final int MAX = 16;
    /** A routed network answers slower than the LAN's 400 ms (LanSweep.CONNECT_MS). */
    static final int CONNECT_MS = 2500;

    /** One address kept, and the id of the receiver that answered there (its row elsewhere: mDNS lists it too). */
    static final class Kept {
        final String host, id;
        final int port;

        Kept(String host, int port, String id) {
            this.host = host;
            this.port = port;
            this.id = id == null ? "" : id;
        }

        boolean at(String h, int p) {
            return port == p && (host.equals(h) || Address.sameHost(host, h));
        }

        JSONObject json() throws JSONException {
            return new JSONObject().put("host", host).put("port", port).put("id", id);
        }
    }

    /** The addresses kept, from their JSON (an array of {host, port, id}); what is not an address is skipped. */
    static List<Kept> read(String json) {
        List<Kept> out = new ArrayList<>();
        if (json == null || json.isEmpty()) return out;
        try {
            JSONArray a = new JSONArray(json);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String host = o.optString("host", "");
                int port = o.optInt("port", 0);
                if (Address.readLink(text(host, port), Luch.PORT) != null) out.add(new Kept(host, port, o.optString("id", "")));
            }
        } catch (JSONException broken) {
            // nothing kept that can be read
        }
        return out;
    }

    /** {@code kept} with this address (and the id that answered there) first: once, at most {@link #MAX}. */
    static String with(String kept, String host, int port, String id) {
        JSONArray out = new JSONArray();
        try {
            out.put(new Kept(host, port, id).json());
            for (Kept l : read(kept)) {
                if (out.length() >= MAX) break;
                if (l.at(host, port)) continue;
                out.put(l.json());
            }
        } catch (JSONException impossible) {
            // plain strings and numbers
        }
        return out.toString();
    }

    /** {@code kept} without the addresses where this receiver answered. */
    static String without(String kept, String id) {
        JSONArray out = new JSONArray();
        try {
            for (Kept l : read(kept)) {
                if (l.id.equals(id)) continue;
                out.put(l.json());
            }
        } catch (JSONException impossible) {
            // plain strings and numbers
        }
        return out.toString();
    }

    /** As typed back: {@code host}, {@code host:port}, an IPv6 one in brackets with a port. */
    static String text(String host, int port) {
        boolean v6 = host.indexOf(':') >= 0;
        if (port == Luch.PORT) return host;
        return (v6 ? "[" + host + "]" : host) + ":" + port;
    }

    /** The QR link for this address, as if its code was scanned (StatusActivity.openLink). */
    static String link(String host, int port, String name) {
        String h = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        String l = "luch://connect?host=" + h + "&port=" + port;
        if (name == null || name.isEmpty()) return l;
        try {
            return l + "&name=" + java.net.URLEncoder.encode(name, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            return l;
        }
    }

    static List<Kept> kept(Context context) {
        return read(context.getSharedPreferences("luch", Context.MODE_PRIVATE).getString(KEY, ""));
    }

    static void keep(Context context, String host, int port, String id) {
        android.content.SharedPreferences p = context.getSharedPreferences("luch", Context.MODE_PRIVATE);
        p.edit().putString(KEY, with(p.getString(KEY, ""), host, port, id)).apply();
    }

    static void forget(Context context, String id) {
        android.content.SharedPreferences p = context.getSharedPreferences("luch", Context.MODE_PRIVATE);
        p.edit().putString(KEY, without(p.getString(KEY, ""), id)).apply();
    }

    /** Whether this receiver was added by its address: by its id, however it is listed now (mDNS, the sweep). */
    static boolean isKept(Context context, Luch.Receiver r) {
        return isKept(kept(context), r.id);
    }

    static boolean isKept(List<Kept> kept, String id) {
        for (Kept k : kept) if (!k.id.isEmpty() && k.id.equals(id)) return true;
        return false;
    }

    /**
     * The probe of PROTOCOL.md 1b at one address, on whatever route this phone has to it (no LAN's network bound: the
     * person asked for it by name, through a VPN too). Null when nothing there speaks Luch. Not on the main thread.
     */
    static Luch.Receiver probe(Context context, String host, int port) {
        try (Socket s = new Socket()) {
            JSONObject w = LanSweep.ask(s, new InetSocketAddress(host, port), Link.helloFrom(context), CONNECT_MS);
            Luch.Receiver r = LanSweep.receiverFrom(w, host, port);
            return r == null || r.id.equals(Luch.id(context)) ? null : r;
        } catch (IOException | JSONException | RuntimeException nobody) {
            return null;
        }
    }
}
