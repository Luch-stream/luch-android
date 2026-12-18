// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phone calls on a computer, the phone's side (PROTOCOL.md 4r): who is told ({@link CallsConsent}: paired computers
 * the person switched on, over TLS only), what they are told ({@link CallTracker}) and what they may ask
 * ({@link CallActions}). {@code ControlServer} brings the connections, {@code CallsWatch} the telephony's events.
 * Plain logic, JVM-tested with a fake computer ({@code CallsHubTest}).
 *
 * <p>Nothing here writes a number or a name anywhere but into {@code calls}: the log lines go through
 * {@link CallRedact}.
 */
final class CallsHub {
    /** A computer's connection: where {@code calls} goes. */
    interface Sink {
        void send(JSONObject msg);
    }

    /** Which certificates are paired now ({@link Gate}). */
    interface Paired {
        Collection<String> fingerprints();
    }

    /** Told whether anyone is to hear of calls: the telephony is watched only then. */
    interface Watch {
        void watching(boolean on);
    }

    /** The log. */
    interface Lines {
        void line(String text);
    }

    /** The experimental voice: whether a call's sound can be had at all on this phone, and how. */
    interface Voices {
        /** Null when {@link #open} can work, else why not, in words for the computer's person. */
        String unavailable();

        /** The call's sound as PCM at {@code rate}, in frames of {@code frameMs}. */
        CallVoice.Port open(int rate, int frameMs) throws IOException;
    }

    private static final class Sub {
        final String fp;
        final Sink sink;

        Sub(String fp, Sink sink) {
            this.fp = fp;
            this.sink = sink;
        }
    }

    private final CallsConsent consent;
    private final Paired paired;
    private final CallActions actions;
    private final Watch watch;
    private final Voices voices;
    private final Lines log;
    private final CallTracker tracker = new CallTracker();
    private final Map<Object, Sub> subs = new LinkedHashMap<>();
    private String btName;
    private boolean watching;
    private CallVoice voice;
    private Object voiceOwner;

    CallsHub(CallsConsent consent, Paired paired, CallActions actions, Watch watch, Voices voices, Lines log) {
        this.consent = consent;
        this.paired = paired;
        this.actions = actions;
        this.watch = watch;
        this.voices = voices;
        this.log = log;
    }

    CallsConsent consent() {
        return consent;
    }

    /** At the receiver's start, and whenever a switch or a permission changed: watch the telephony, or stop. */
    synchronized void refresh() {
        consent.keep(paired.fingerprints());
        boolean on = consent.any();
        if (on != watching) {
            watching = on;
            watch.watching(on);
            log.line("calls: " + (on ? "watching the phone's calls for the computers switched on" : "not watching"));
        }
        if (!on) drop(null);
    }

    /** The person switched calls on or off for the computer paired under {@code fp}. */
    synchronized void set(String fp, boolean on) {
        consent.set(fp, on);
        if (!on) drop(fp);
        refresh();
    }

    /** The phone's Bluetooth name, when it may be read: by it a computer finds the phone among its devices. */
    synchronized void btName(String name) {
        btName = name;
    }

    /** Whether the computer of this certificate is told of calls now: paired, over TLS, switched on. */
    synchronized boolean allowed(String fp, boolean secure) {
        if (!secure || fp == null || !consent.on(fp)) return false;
        if (paired.fingerprints().contains(fp)) return true;
        consent.keep(paired.fingerprints());   // its pairing was forgotten: so is its switch
        return false;
    }

    /** {@code welcome.calls} for this connection, null (nothing at all about calls) unless it is {@link #allowed}. */
    synchronized JSONObject welcome(String fp, boolean secure) {
        if (!allowed(fp, secure)) return null;
        try {
            return CallsWire.welcome(actions.can(), voiceWorks(), btName);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private boolean voiceWorks() {
        return consent.voice() && voices.unavailable() == null;
    }

    /**
     * A connection whose hello wants {@code calls} was let in: it hears the calls now and on every change. False
     * (and nothing sent) when it is not {@link #allowed}.
     */
    synchronized boolean joined(Object who, String fp, boolean secure, Sink sink) {
        if (!allowed(fp, secure)) return false;
        subs.put(who, new Sub(fp, sink));
        try {
            sink.send(CallsWire.calls(tracker.current(), tracker.muted()));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        log.line("calls: a computer listens (" + subs.size() + " now)");
        return true;
    }

    synchronized void left(Object who) {
        if (voiceOwner == who) stopVoice(null);
        if (subs.remove(who) != null) log.line("calls: a computer left (" + subs.size() + " now)");
    }

    /** Those of {@code fp} (null: all) hear no more. */
    private void drop(String fp) {
        for (java.util.Iterator<Map.Entry<Object, Sub>> i = subs.entrySet().iterator(); i.hasNext(); ) {
            Map.Entry<Object, Sub> e = i.next();
            if (fp == null || fp.equals(e.getValue().fp)) {
                if (voiceOwner == e.getKey()) stopVoice("stopped");
                i.remove();
            }
        }
    }

    // What the telephony says (CallsWatch).

    synchronized void phone(CallTracker.Phone state) {
        if (tracker.phone(state)) tell();
    }

    /** The state the telephony was in when the watching began: a call already up is of unknown direction. */
    synchronized void found(CallTracker.Phone state) {
        if (tracker.found(state)) tell();
    }

    /** Who the other side is; ignored unless the person chose "Show who is calling". */
    synchronized void identity(String number, String name) {
        if (!consent.who()) return;
        if (tracker.identity(number, name)) tell();
    }

    synchronized void line(String label) {
        if (tracker.line(label)) tell();
    }

    synchronized void muted(boolean on) {
        if (tracker.muted(on) && tracker.any()) tell();
    }

    private void tell() {
        List<CallTracker.Call> calls = tracker.take();
        log.line("calls: " + CallRedact.calls(calls) + (tracker.muted() ? ", muted" : ""));
        JSONObject msg;
        try {
            msg = CallsWire.calls(calls, tracker.muted());
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        for (Sub s : new ArrayList<>(subs.values())) {
            if (allowed(s.fp, true)) s.sink.send(msg);
        }
        if (voice != null && !tracker.any()) stopVoice("call_ended");
    }

    /**
     * A {@code call_cmd} from the connection of certificate {@code fp}: carried out (null: the next {@code calls}
     * says it), or the {@code error} to answer with.
     */
    synchronized JSONObject command(String fp, boolean secure, JSONObject msg) {
        if (!allowed(fp, secure)) {
            return CallsWire.error("not_allowed", "call_cmd", "Phone calls are not switched on for this computer.");
        }
        CallsWire.Cmd c = CallsWire.cmd(msg);
        if (c.bad != null) {
            return CallsWire.error(c.what == null || !CallsWire.DOS.contains(c.what) ? "cannot" : "failed",
                    "call_cmd", c.bad);
        }
        if (!actions.can().contains(c.what)) {
            return CallsWire.error("cannot", "call_cmd", "This phone cannot do that.");
        }
        String failed;
        switch (c.what) {
            case "answer":
            case "decline": {
                CallTracker.Call call = tracker.live(c.id);
                if (call == null || !"ringing".equals(call.state)) return noCall();
                if (c.what.equals("answer")) {
                    tracker.answered();
                    failed = actions.answer();
                } else {
                    tracker.declined();
                    failed = actions.decline();
                }
                break;
            }
            case "hangup": {
                CallTracker.Call call = c.id == null ? null : tracker.live(c.id);
                if (c.id == null ? !tracker.any() : call == null) return noCall();
                // Android ends a ringing call by declining it.
                if (call != null && "ringing".equals(call.state)) tracker.declined();
                else tracker.hungUp();
                failed = actions.hangup();
                break;
            }
            case "dial":
                tracker.dialed(c.number);
                failed = actions.dial(c.number);
                break;
            case "mute":
                if (!tracker.any()) return noCall();
                failed = actions.mute(c.on);
                if (failed == null && tracker.muted(c.on)) tell();
                break;
            default:
                failed = "cannot";
                break;
        }
        log.line("calls: " + CallRedact.cmd(c) + " from a computer: " + (failed == null ? "done" : failed));
        if (failed == null) return null;
        tracker.unmarked();
        return CallsWire.error(failed, "call_cmd", failed.equals("no_permission")
                ? "The permission for it was taken away on the phone." : "The phone did not do it.");
    }

    private static JSONObject noCall() {
        return CallsWire.error("no_call", "call_cmd", "That call is over.");
    }

    /**
     * A {@code call_voice} from a connection ({@code who}, as in {@link #joined}) at {@code peer}: the answer to
     * send, never null. Experimental: {@code voice_unavailable} wherever the phone cannot hand out a call's sound.
     */
    synchronized JSONObject voice(Object who, String fp, boolean secure, InetAddress peer, JSONObject msg) {
        if (!allowed(fp, secure)) {
            return CallsWire.error("not_allowed", "call_voice", "Phone calls are not switched on for this computer.");
        }
        CallsWire.Voice v = CallsWire.voice(msg);
        if ("stop".equals(v.what)) {
            if (voiceOwner == who) stopVoice(null);
            return CallsWire.voiceStopped("stopped");
        }
        if (v.bad != null) return CallsWire.error("failed", "call_voice", v.bad);
        if (!consent.voice()) {
            return CallsWire.error("voice_unavailable", "call_voice", "Call voice through Luch is off on this phone.");
        }
        String why = voices.unavailable();
        if (why != null) return CallsWire.error("voice_unavailable", "call_voice", why);
        if (tracker.live(v.id) == null) return CallsWire.error("no_call", "call_voice", "That call is over.");
        if (voice != null && voiceOwner != who) {
            return CallsWire.error("busy", "call_voice", "Another computer has this call's voice.");
        }
        if (!"audio/pcm".equals(v.codec) || !CallVoice.fits(v.rate, v.frameMs)) {
            return CallsWire.error("codec", "call_voice", String.valueOf(v.codec));
        }
        if (voice != null) stopVoice(null);
        try {
            CallVoice.Port port = voices.open(v.rate, v.frameMs);
            CallVoice session = new CallVoice(peer, v.port, port, v.rate, v.frameMs, () -> voiceEnded(who));
            int local = session.start();
            voice = session;
            voiceOwner = who;
            log.line("calls: voice over Luch started for call " + v.id);
            return CallsWire.voiceReady(v.id, local, session.key, session.keyUp, "audio/pcm", v.rate, v.frameMs);
        } catch (IOException | JSONException | RuntimeException e) {
            log.line("calls: voice over Luch failed to start: " + CallRedact.failure(e));
            return CallsWire.error("voice_unavailable", "call_voice", "The phone could not open the call's sound.");
        }
    }

    /** The port's sound ended by itself. */
    private synchronized void voiceEnded(Object who) {
        if (voiceOwner == who) stopVoice("failed");
    }

    /** Ends the voice streams; {@code reason} non-null: their computer is told {@code stopped}. */
    private void stopVoice(String reason) {
        if (voice == null) return;
        voice.stop();
        log.line("calls: voice over Luch ended (" + (reason == null ? "stop" : reason) + "): " + voice.sent
                + " frames down, " + voice.played + " up, " + voice.dropped + " dropped");
        Sub s = subs.get(voiceOwner);
        voice = null;
        voiceOwner = null;
        if (reason != null && s != null) s.sink.send(CallsWire.voiceStopped(reason));
    }

    /** For the tests. */
    synchronized CallVoice voiceSession() {
        return voice;
    }
}
