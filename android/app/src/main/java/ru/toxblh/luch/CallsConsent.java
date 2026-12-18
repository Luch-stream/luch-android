// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/**
 * What each paired computer gets of this phone's calls (PROTOCOL.md 4r, "Three settings"): {@code off} (the
 * default: nothing), {@code notify} (the card and Decline) or {@code voice} (everything, the voice over Bluetooth),
 * each by the fingerprint of the certificate the computer paired with ({@link Gate}), so a computer that pairs again
 * with another key is off again. Forgetting a pairing forgets its setting ({@link #keep}). Also the two choices that
 * go with the feature: whether the caller's number and name are read at all, and the experimental voice over Luch.
 * Plain logic over a store, as {@link Gate}.
 */
final class CallsConsent {
    static final String OFF = "off", NOTIFY = "notify", VOICE = "voice";
    private final Gate.Store store;
    private final Map<String, String> modes = new HashMap<>();
    /** The Bluetooth adapter each computer told for the pairing (calls_bt): what a later check is about. */
    private final Map<String, String> adapters = new HashMap<>();
    private boolean who, voice, shellPassed;

    CallsConsent(Gate.Store store) {
        this.store = store;
        try {
            String json = store.load();
            if (json != null && !json.isEmpty()) {
                JSONObject o = new JSONObject(json);
                JSONObject m = o.optJSONObject("modes");
                for (java.util.Iterator<String> i = m == null ? null : m.keys(); i != null && i.hasNext(); ) {
                    String fp = i.next();
                    String mode = m.optString(fp);
                    if (mode.equals(NOTIFY) || mode.equals(VOICE)) modes.put(fp, mode);
                }
                JSONObject b = o.optJSONObject("bt");
                for (java.util.Iterator<String> i = b == null ? null : b.keys(); i != null && i.hasNext(); ) {
                    String fp = i.next();
                    if (modes.containsKey(fp)) adapters.put(fp, b.optString(fp));
                }
                who = o.optBoolean("who");
                voice = o.optBoolean("voice");
                shellPassed = o.optBoolean("shell_passed");
            }
        } catch (JSONException bad) {
            modes.clear();   // unreadable: every computer is off
        }
    }

    /** How much more one setting gives than another: off 0, notify 1, voice 2; anything else 0. */
    static int rank(String mode) {
        return VOICE.equals(mode) ? 2 : NOTIFY.equals(mode) ? 1 : 0;
    }

    /** The setting for the computer whose certificate has this fingerprint. */
    synchronized String mode(String fp) {
        String m = fp == null ? null : modes.get(fp);
        return m == null ? OFF : m;
    }

    /** Whether that computer hears of calls at all. */
    synchronized boolean on(String fp) {
        return rank(mode(fp)) > 0;
    }

    synchronized void set(String fp, String mode) {
        if (fp == null) return;
        if (rank(mode) == 0) {
            adapters.remove(fp);
            if (modes.remove(fp) == null) return;
        } else if (mode.equals(modes.put(fp, mode))) {
            return;
        }
        save();
    }

    /** The Bluetooth adapter the computer told for its pairing, or null. */
    synchronized String adapter(String fp) {
        return fp == null ? null : adapters.get(fp);
    }

    synchronized void setAdapter(String fp, String addr) {
        if (fp == null || addr == null || addr.equals(adapters.put(fp, addr))) return;
        save();
    }

    /** Whether any computer hears of calls: only then is the telephony watched at all. */
    synchronized boolean any() {
        return !modes.isEmpty();
    }

    /**
     * {@code paired}: the fingerprints still paired. The setting of every other one is forgotten, so that a computer
     * paired again later starts off. True when any was.
     */
    synchronized boolean keep(Collection<String> paired) {
        adapters.keySet().retainAll(new HashSet<>(paired));
        if (!modes.keySet().retainAll(new HashSet<>(paired))) return false;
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

    /** The experimental voice over Luch (call_voice): the person turned it on. */
    synchronized boolean voice() {
        return voice;
    }

    synchronized void setVoice(boolean enabled) {
        voice = enabled;
        save();
    }

    /** The shell's self-test of the call's sound passed on this firmware ({@code ShellSteps}). */
    synchronized boolean shellPassed() {
        return shellPassed;
    }

    synchronized void setShellPassed(boolean passed) {
        shellPassed = passed;
        save();
    }

    private void save() {
        try {
            store.save(new JSONObject().put("modes", new JSONObject(modes))
                    .put("bt", new JSONObject(adapters)).put("who", who).put("voice", voice)
                    .put("shell_passed", shellPassed).toString());
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
