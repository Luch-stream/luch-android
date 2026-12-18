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
 * Phone calls on a computer, the phone's side (PROTOCOL.md 4r): who is told ({@link CallsConsent}: each paired
 * computer's setting, off, notify or voice, over TLS only), what they are told ({@link CallTracker}), what they may
 * ask ({@link CallActions}), how a setting is asked for and changed (calls_setup, {@link Asker}) and the Bluetooth
 * pairing over Luch (calls_bt, {@link CallsBt}). {@code ControlServer} brings the connections, {@code CallsWatch} the telephony's events.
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

        /** Whether the phone may see its calls at all (READ_PHONE_STATE): without it no setting can be turned on. */
        default boolean permitted() {
            return true;
        }
    }

    /** The phone's person, asked whether a computer may have more of the calls than it has (calls_setup). */
    interface Asker {
        /** Shows "<name> wants ..." for {@code want} (notify or voice); exactly one of the answer's methods follows. */
        void ask(String fp, String name, String want, Answer answer);
    }

    interface Answer {
        void allow();

        /** {@code reason}: denied, dismissed or timeout. */
        void deny(String reason);
    }

    /** Tells a computer with no calls connection that its setting changed, on its ask port (4n's channel). */
    interface Teller {
        void tell(String fp, String mode);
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
        /** The same object for a whole pairing, so that leaving ends what was this connection's. */
        final CallsBt.Out bt;

        Sub(String fp, Sink sink) {
            this.fp = fp;
            this.sink = sink;
            this.bt = sink::send;
        }
    }

    private final CallsConsent consent;
    private final Paired paired;
    private final CallActions actions;
    private final Watch watch;
    private final Voices voices;
    private final Lines log;
    private Asker asker = (fp, name, want, answer) -> answer.deny("timeout");
    private Teller teller = (fp, mode) -> { };
    private CallsBt bt;
    private CallTracker.Clock clock = () -> System.nanoTime() / 1_000_000;
    /** A question is up on the phone: another computer's is busy. */
    private boolean asking;
    /** Per computer, when its questions were denied: three within an hour and it is not asked about for a while. */
    private final Map<String, java.util.ArrayDeque<Long>> denies = new java.util.HashMap<>();
    static final int DENIES = 3;
    static final long DENY_WINDOW_MS = 60 * 60_000L;
    private final CallTracker tracker = new CallTracker();
    private final Map<Object, Sub> subs = new LinkedHashMap<>();
    private String btName;
    private boolean watching;
    private CallVoice voice;
    private Object voiceOwner;
    private CallsBook.Source book = () -> null;
    /** When {@code contacts changed} was last sent, and whether one is owed since. */
    private long bookToldAt = Long.MIN_VALUE / 2;
    private boolean bookOwed;
    static final long BOOK_EVERY_MS = 60_000;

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

    /** The parts that reach outside the hub: the question on the phone, the ask port, Bluetooth, the clock. */
    synchronized void wire(Asker asker, Teller teller, CallsBt bt, CallTracker.Clock clock) {
        if (asker != null) this.asker = asker;
        if (teller != null) this.teller = teller;
        if (bt != null) this.bt = bt;
        if (clock != null) this.clock = clock;
    }

    /** Where the contacts and recent calls come from ({@link PhoneBook}). */
    synchronized void book(CallsBook.Source source) {
        if (source != null) book = source;
    }

    /**
     * A {@code contacts get} (4r, "Contacts and recent calls"): only a computer in {@code voice}, and only while the
     * person lets computers see who calls. The answer, in parts, goes to its sink; returned is only an error.
     * The book is read outside the hub's lock: a big one takes a moment.
     */
    JSONObject contacts(Object who, String fp, boolean secure, JSONObject msg) {
        Sub sub;
        CallsBook.Source from;
        synchronized (this) {
            sub = subs.get(who);
            if (sub == null || !allowed(fp, secure) || !CallsConsent.VOICE.equals(consent.mode(fp))) {
                return CallsWire.error("not_allowed", "contacts",
                        "Contacts go only to a computer that takes this phone's calls.");
            }
            if (!consent.who()) {
                return CallsWire.error("not_allowed", "contacts",
                        "The phone's person keeps who calls to the phone.");
            }
            from = book;
        }
        CallsBook.Book b = from.read();
        if (b == null) {
            return CallsWire.error("no_permission", "contacts", "The phone may not read its contacts.");
        }
        try {
            java.util.List<JSONObject> parts = CallsBook.answer(b, CallsBook.have(msg));
            for (JSONObject part : parts) sub.sink.send(part);
            log.line("calls: the book to a computer: " + b.contacts.size() + " contacts"
                    + (b.recent == null ? "" : ", " + b.recent.size() + " recent") + ", "
                    + parts.get(0).getString("state") + (parts.size() > 1 ? " in " + parts.size() + " parts" : ""));
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
        return null;
    }

    /**
     * The contacts or the call log changed: the computers in {@code voice} are told, at most once a minute; one
     * that comes sooner is told when the minute is up, on the next {@link #tick}.
     */
    synchronized void bookChanged() {
        bookOwed = true;
        bookTell();
    }

    /** A minute after a change: tells what {@link #bookChanged} still owes. */
    synchronized void bookDue() {
        bookTell();
    }

    private void bookTell() {
        long now = clock.now();
        if (!bookOwed || now - bookToldAt < BOOK_EVERY_MS) return;
        bookOwed = false;
        bookToldAt = now;
        int told = 0;
        for (Sub s : new ArrayList<>(subs.values())) {
            if (allowed(s.fp, true) && CallsConsent.VOICE.equals(consent.mode(s.fp)) && consent.who()) {
                s.sink.send(CallsBook.changed());
                told++;
            }
        }
        if (told > 0) log.line("calls: the book changed, " + told + " computer(s) told");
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
    }

    /** As {@link #set(String, String)}: on is {@code voice}. */
    synchronized void set(String fp, boolean on) {
        set(fp, on ? CallsConsent.VOICE : CallsConsent.OFF);
    }

    /**
     * The setting of the computer paired under {@code fp} is {@code mode} from now on (the person chose it on the
     * phone, or allowed what the computer asked for): its calls connections hear {@code set}, and the calls when it
     * now gets them; with no such connection the computer is told on its ask port.
     */
    synchronized void set(String fp, String mode) {
        String was = consent.mode(fp);
        consent.set(fp, mode);
        refresh();
        mode = consent.mode(fp);
        if (!CallsConsent.VOICE.equals(mode)) {
            for (Map.Entry<Object, Sub> e : subs.entrySet()) {
                if (fp.equals(e.getValue().fp) && voiceOwner == e.getKey()) stopVoice("stopped");
            }
        }
        if (mode.equals(was)) return;
        log.line("calls: a computer's setting is " + mode + " now (was " + was + ")");
        boolean told = false;
        for (Sub s : new ArrayList<>(subs.values())) {
            if (!fp.equals(s.fp)) continue;
            told = true;
            s.sink.send(CallsWire.setupSet(mode, welcome(fp, true)));
            if (CallsConsent.rank(was) == 0 && CallsConsent.rank(mode) > 0) {
                try {
                    s.sink.send(CallsWire.calls(tracker.current(), tracker.muted()));
                } catch (JSONException impossible) {
                    throw new IllegalStateException(impossible);
                }
            }
        }
        if (!told && paired.fingerprints().contains(fp)) teller.tell(fp, mode);
    }

    /** The computer's setting when it is paired and on TLS; {@code off} for anyone else. */
    synchronized String mode(String fp, boolean secure) {
        return known(fp, secure) ? consent.mode(fp) : CallsConsent.OFF;
    }

    /** A paired computer over TLS: the only kind that hears anything about calls, the setting included. */
    private boolean known(String fp, boolean secure) {
        if (!secure || fp == null) return false;
        if (paired.fingerprints().contains(fp)) return true;
        consent.keep(paired.fingerprints());   // its pairing was forgotten: so is its setting
        return false;
    }

    /**
     * A {@code calls_setup} from a computer's connection ({@code who}, as in {@link #joined}; {@code name}: its
     * hello's): less than it has is done at once, more is asked about on the phone. The answers go to its sink;
     * returned is only an {@code error} for what is no setup at all, else null.
     */
    synchronized JSONObject setup(Object who, String fp, boolean secure, String name, JSONObject msg) {
        Sub sub = subs.get(who);
        if (!known(fp, secure) || sub == null) {
            return CallsWire.error("not_allowed", "calls_setup", "Only a paired computer that wants calls sets them up.");
        }
        String want = CallsWire.setupWant(msg);
        if (want == null) return CallsWire.error("failed", "calls_setup", "no setting asked for");
        String now = consent.mode(fp);
        if (CallsConsent.rank(want) <= CallsConsent.rank(now)) {
            if (want.equals(now)) sub.sink.send(CallsWire.setupSet(now, welcome(fp, true)));
            else set(fp, want);
            return null;
        }
        long t = clock.now();
        java.util.ArrayDeque<Long> denied = denies.get(fp);
        while (denied != null && !denied.isEmpty() && t - denied.peekFirst() >= DENY_WINDOW_MS) denied.pollFirst();
        if (denied != null && denied.size() >= DENIES) {
            sub.sink.send(CallsWire.setupRefused(now, "denied"));
            return null;
        }
        if (asking) {
            sub.sink.send(CallsWire.setupRefused(now, "busy"));
            return null;
        }
        asking = true;
        sub.sink.send(CallsWire.setupAsking());
        log.line("calls: a computer asks for " + want + "; the person is asked");
        Asker a = asker;
        boolean[] answered = {false};
        a.ask(fp, name, want, new Answer() {
            @Override
            public void allow() {
                synchronized (CallsHub.this) {
                    if (answered[0]) return;
                    answered[0] = true;
                    asking = false;
                    if (!watch.permitted()) {
                        // Allowed, but the phone may not see its calls yet: its settings ask for that, then set it.
                        sub.sink.send(CallsWire.setupRefused(consent.mode(fp), "no_permission"));
                        return;
                    }
                    if (known(fp, true)) set(fp, want);
                }
            }

            @Override
            public void deny(String reason) {
                synchronized (CallsHub.this) {
                    if (answered[0]) return;
                    answered[0] = true;
                    asking = false;
                    if ("denied".equals(reason)) {
                        java.util.ArrayDeque<Long> d = denies.get(fp);
                        if (d == null) denies.put(fp, d = new java.util.ArrayDeque<>());
                        d.addLast(clock.now());
                    }
                    log.line("calls: the person did not allow it (" + reason + ")");
                    sub.sink.send(CallsWire.setupRefused(consent.mode(fp), reason));
                }
            }
        });
        return null;
    }

    /**
     * A {@code calls_bt} from a computer (pair with its adapter's address, or check): only in {@code voice}. The
     * states go to its sink; returned is an {@code error} to answer with, else null.
     */
    synchronized JSONObject bt(Object who, String fp, boolean secure, JSONObject msg) {
        Sub sub = subs.get(who);
        if (sub == null || bt == null || !CallsConsent.VOICE.equals(mode(fp, secure))) {
            return CallsWire.error("not_allowed", "calls_bt", "Bluetooth is paired only for a computer that takes the calls' voice.");
        }
        CallsWire.Bt b = CallsWire.bt(msg);
        CallsBt.Out out = sub.bt;
        if ("check".equals(b.what)) {
            bt.check(consent.adapter(fp), out);
        } else if ("pair".equals(b.what) && b.addr != null) {
            consent.setAdapter(fp, b.addr);
            log.line("calls: pairing Bluetooth with a computer");
            bt.pair(b.addr, out);
        } else {
            return CallsWire.error("failed", "calls_bt", "pair needs the adapter's address");
        }
        return null;
    }

    /**
     * The phone's person starts the Bluetooth pairing: the computer is asked to begin (it answers with its adapter's
     * address). False when no calls connection of that computer is up, or its setting is not {@code voice}.
     */
    synchronized boolean btBegin(String fp) {
        if (!CallsConsent.VOICE.equals(mode(fp, true))) return false;
        boolean asked = false;
        for (Sub s : subs.values()) {
            if (fp.equals(s.fp) && !asked) {
                s.sink.send(CallsWire.btPairPlease());
                asked = true;
            }
        }
        return asked;
    }

    /** Time passed (about once a second while {@link #btBusy}): a pairing's waits end here. */
    void tick() {
        CallsBt b = bt;
        if (b != null) b.tick();
        synchronized (this) {
            bookTell();
        }
    }

    /** The phone's page watches a pairing (null: no more). */
    void btWatch(CallsBt.Seen seen) {
        CallsBt b = bt;
        if (b != null) b.seen = seen;
    }

    boolean btBusy() {
        CallsBt b = bt;
        return b != null && b.busy();
    }

    /** Whether a calls connection of that computer is up. */
    synchronized boolean connected(String fp) {
        for (Sub s : subs.values()) if (s.fp.equals(fp)) return true;
        return false;
    }

    /** The phone's Bluetooth name, when it may be read: by it a computer finds the phone among its devices. */
    synchronized void btName(String name) {
        btName = name;
    }

    /** Whether the computer of this certificate is told of calls now: paired, over TLS, not {@code off}. */
    synchronized boolean allowed(String fp, boolean secure) {
        return known(fp, secure) && consent.on(fp);
    }

    /**
     * {@code welcome.calls} for this connection: to a paired computer over TLS its setting and what goes with it
     * ({@code off}: only that, so that the computer can offer the setup); null, nothing at all about calls, to
     * anyone else.
     */
    synchronized JSONObject welcome(String fp, boolean secure) {
        if (!known(fp, secure)) return null;
        try {
            return CallsWire.welcome(consent.mode(fp), actions.can(), voiceWorks(), btName);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private boolean voiceWorks() {
        return consent.voice() && voices.unavailable() == null;
    }

    /**
     * A connection whose hello wants {@code calls} was let in: it hears the calls now and on every change, unless
     * its setting is {@code off}: then it is here for the setup only and hears no call. False (and nothing kept)
     * when it is no paired computer over TLS.
     */
    synchronized boolean joined(Object who, String fp, boolean secure, Sink sink) {
        if (!known(fp, secure)) return false;
        subs.put(who, new Sub(fp, sink));
        if (consent.on(fp)) {
            try {
                sink.send(CallsWire.calls(tracker.current(), tracker.muted()));
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        log.line("calls: a computer listens (" + subs.size() + " now, its setting " + consent.mode(fp) + ")");
        return true;
    }

    synchronized void left(Object who) {
        if (voiceOwner == who) stopVoice(null);
        Sub s = subs.remove(who);
        if (s == null) return;
        if (bt != null) bt.left(s.bt);
        log.line("calls: a computer left (" + subs.size() + " now)");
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
        // notify: the card and Decline, nothing else.
        if (c.bad == null && CallsConsent.NOTIFY.equals(consent.mode(fp)) && !"decline".equals(c.what)) {
            return CallsWire.error("cannot", "call_cmd", "This computer only shows this phone's calls.");
        }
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
        if (!CallsConsent.VOICE.equals(mode(fp, secure))) {
            return CallsWire.error("not_allowed", "call_voice", "This computer does not take this phone's calls.");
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
