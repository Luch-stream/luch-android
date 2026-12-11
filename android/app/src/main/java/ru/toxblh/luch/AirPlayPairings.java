// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What AirPlay pairing keeps on this phone: its one long-term identity (a pairing id and an Ed25519 seed, made once,
 * the same for every TV, as an iPhone's), a MAC-like device id it gives itself in a session's SETUP, and per TV the
 * TV's pairing id and key from pair-setup, so the code is asked only once. Forgetting a TV drops its entry: the next
 * show asks for its code again. Plain logic over a {@link Store} (SharedPreferences in the app, a map in the tests).
 */
final class AirPlayPairings {
    /** Key-value storage. */
    interface Store {
        String get(String key);

        void put(String key, String value);

        void remove(String key);

        Map<String, String> all();
    }

    /** A TV this phone paired with: its id in the TVs list ("airplay:…") and its name when paired. */
    static final class Paired {
        final String tvId, name;

        Paired(String tvId, String name) {
            this.tvId = tvId;
            this.name = name;
        }
    }

    private static final String IDENTITY = "identity", DEVICE = "device_id", TV = "tv:";
    private final Store store;

    AirPlayPairings(Store store) {
        this.store = store;
    }

    /** In memory only (the JVM tests, a phone that has not set the app's store). */
    static AirPlayPairings memory() {
        Map<String, String> m = new HashMap<>();
        return new AirPlayPairings(new Store() {
            @Override
            public synchronized String get(String key) {
                return m.get(key);
            }

            @Override
            public synchronized void put(String key, String value) {
                m.put(key, value);
            }

            @Override
            public synchronized void remove(String key) {
                m.remove(key);
            }

            @Override
            public synchronized Map<String, String> all() {
                return new HashMap<>(m);
            }
        });
    }

    /**
     * The app's: private SharedPreferences, never backed up (allowBackup false, data_extraction_rules). Written at once
     * (commit, on the connection's thread): a pairing the TV keeps and the phone lost would ask for its code again.
     */
    @android.annotation.SuppressLint("ApplySharedPref")
    static AirPlayPairings of(Context context) {
        SharedPreferences p = context.getSharedPreferences("airplay_pairings", Context.MODE_PRIVATE);
        return new AirPlayPairings(new Store() {
            @Override
            public String get(String key) {
                return p.getString(key, null);
            }

            @Override
            public void put(String key, String value) {
                p.edit().putString(key, value).commit();
            }

            @Override
            public void remove(String key) {
                p.edit().remove(key).commit();
            }

            @Override
            public Map<String, String> all() {
                Map<String, String> out = new HashMap<>();
                for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
                    if (e.getValue() instanceof String) out.put(e.getKey(), (String) e.getValue());
                }
                return out;
            }
        });
    }

    /** This phone's identity, made the first time it is needed. */
    synchronized Hap.Identity identity() {
        String s = store.get(IDENTITY);
        if (s != null) {
            int bar = s.indexOf('|');
            byte[] seed = bar > 0 ? unhex(s.substring(bar + 1)) : null;
            if (seed != null && seed.length == 32) return new Hap.Identity(s.substring(0, bar), seed);
        }
        Hap.Identity fresh = Hap.Identity.fresh();
        store.put(IDENTITY, fresh.id + "|" + hex(fresh.seed));
        return fresh;
    }

    /** The MAC-like id this phone gives itself in a session's SETUP ("deviceID"), made once, locally administered. */
    synchronized String deviceId() {
        String s = store.get(DEVICE);
        if (s != null) return s;
        byte[] r = Hap.random(6);
        r[0] = (byte) ((r[0] & 0xFC) | 0x02);   // a locally administered, unicast address
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 6; i++) b.append(i == 0 ? "" : ":").append(String.format(Locale.ROOT, "%02X", r[i] & 0xFF));
        store.put(DEVICE, b.toString());
        return b.toString();
    }

    /** The pairing with {@code tvId}, null when there is none (or it was forgotten). */
    synchronized Hap.Pairing get(String tvId) {
        String s = store.get(TV + tvId);
        if (s == null) return null;
        try {
            JSONObject o = new JSONObject(s);
            byte[] id = unhex(o.getString("their_id")), key = unhex(o.getString("their_key"));
            if (id == null || key == null || key.length != 32) return null;
            Hap.Identity us = identity();
            return new Hap.Pairing(us.id, us.seed, id, key);
        } catch (JSONException broken) {
            return null;
        }
    }

    synchronized void put(String tvId, String name, Hap.Pairing p) {
        try {
            store.put(TV + tvId, new JSONObject().put("name", name).put("their_id", hex(p.theirId))
                    .put("their_key", hex(p.theirKey)).toString());
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    synchronized void forget(String tvId) {
        store.remove(TV + tvId);
    }

    /** The TVs paired with, by name. */
    synchronized List<Paired> paired() {
        List<Paired> out = new ArrayList<>();
        for (Map.Entry<String, String> e : store.all().entrySet()) {
            if (!e.getKey().startsWith(TV)) continue;
            String name;
            try {
                name = new JSONObject(e.getValue()).optString("name", "");
            } catch (JSONException broken) {
                name = "";
            }
            out.add(new Paired(e.getKey().substring(TV.length()), name));
        }
        java.util.Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return out;
    }

    static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format(Locale.ROOT, "%02x", x & 0xFF));
        return s.toString();
    }

    static byte[] unhex(String s) {
        if (s == null || s.length() % 2 != 0) return null;
        byte[] b = new byte[s.length() / 2];
        try {
            for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        } catch (NumberFormatException e) {
            return null;
        }
        return b;
    }
}
