// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Which paired computers hear of this phone's calls and may act on them (PROTOCOL.md 4r): none until the person
 * switches one on, each by the fingerprint of the certificate it paired with ({@link Gate}), so a computer that pairs
 * again with another key is off again. Forgetting a pairing forgets its switch ({@link #keep}). Also the two choices
 * that go with the feature: whether the caller's number and name are read at all, and the experimental voice.
 * Plain logic over a store, as {@link Gate}.
 */
final class CallsConsent {
    private final Gate.Store store;
    private final Set<String> on = new HashSet<>();
    private boolean who, voice, disclosed;

    CallsConsent(Gate.Store store) {
        this.store = store;
        try {
            String json = store.load();
            if (json != null && !json.isEmpty()) {
                JSONObject o = new JSONObject(json);
                JSONArray a = o.optJSONArray("on");
                for (int i = 0; a != null && i < a.length(); i++) on.add(a.getString(i));
                who = o.optBoolean("who");
                voice = o.optBoolean("voice");
                disclosed = o.optBoolean("disclosed");
            }
        } catch (JSONException bad) {
            on.clear();   // unreadable: nobody is on
        }
    }

    /** Whether calls are on for the computer whose certificate has this fingerprint. */
    synchronized boolean on(String fp) {
        return fp != null && on.contains(fp);
    }

    synchronized void set(String fp, boolean enabled) {
        if (fp == null) return;
        if (enabled ? on.add(fp) : on.remove(fp)) save();
    }

    /** Whether calls are on for any computer: only then is the telephony watched at all. */
    synchronized boolean any() {
        return !on.isEmpty();
    }

    /**
     * {@code paired}: the fingerprints still paired. The switch of every other one is forgotten, so that a computer
     * paired again later starts off. True when any was.
     */
    synchronized boolean keep(Collection<String> paired) {
        if (!on.retainAll(new HashSet<>(paired))) return false;
        save();
        return true;
    }

    /** "Show who is calling": the caller's number and name are read and sent. Off: a call is only a call. */
    synchronized boolean who() {
        return who;
    }

    synchronized void setWho(boolean enabled) {
        who = enabled;
        save();
    }

    /** The experimental voice over Luch (call_voice). */
    synchronized boolean voice() {
        return voice;
    }

    synchronized void setVoice(boolean enabled) {
        voice = enabled;
        save();
    }

    /** The person read what is shared and agreed, once. */
    synchronized boolean disclosed() {
        return disclosed;
    }

    synchronized void setDisclosed() {
        disclosed = true;
        save();
    }

    private void save() {
        try {
            store.save(new JSONObject().put("on", new JSONArray(on)).put("who", who).put("voice", voice)
                    .put("disclosed", disclosed).toString());
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
