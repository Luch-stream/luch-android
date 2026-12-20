// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Videos and sound by link on an AirPlay TV, the TV fetching the file from the phone itself, as luch-linux's
 * airplay/play.rs and session.rs do it:
 * <ul>
 * <li>An AirPlay 2 TV (HomeKit pairing; LG, Samsung, Sony and other makers' TVs, an Apple TV) is paired first:
 * pair-verify with a kept pairing; else a transient pairing where the TV lets anyone play; else the code it shows after
 * {@code /pair-pin-start} (or its AirPlay password), typed on the phone ({@link Link.Ui#airPlayCode}), pair-setup M1-M6,
 * the pairing kept ({@link AirPlayPairings}) so the code is asked once. A wrong code is asked again with why; a TV that
 * locks out after wrong codes is not asked again. Then the connection is sealed both ways.</li>
 * <li>On that connection, the <b>play queue</b> (feature 49): a session {@code SETUP} (NTP timing answered here, the
 * events connection the TV tells its state on, {@code RECORD}, {@code /feedback} every 2 s), a remote-control stream
 * (type 130), {@code POST /command}: {@code insertPlayQueueItem}, {@code setRate}, {@code seek}, {@code playbackInfo},
 * {@code stop}. Without feature 49, AirPlay 1's {@code /play} on the same sealed connection.</li>
 * <li>A TV of the old way (no HomeKit pairing; XGIMI's projectors) takes AirPlay 1's {@code POST /play} unpaired, its
 * {@code /rate}, {@code /scrub}, {@code /stop}, {@code GET /playback-info} polled (many say nothing there: it is then
 * taken as playing until stopped).</li>
 * </ul>
 * Plain Java.
 */
final class AirPlayPlay implements OtherLink.Player {
    /** Why a code is asked again: the last one was wrong; the TV forgot this phone's pairing. */
    static final String WRONG_CODE = "wrong", FORGOTTEN = "forgotten";

    /** The why of a code asked again after a wrong one at {@code step}: "wrong (M4)" ({@link #wrongStep}). */
    static String wrongAt(String step) {
        return Hap.at(WRONG_CODE, step);
    }

    /** Whether {@code why} is a wrong code's ({@link #wrongAt}); its step, M4 when it names none. */
    static String wrongStep(String why) {
        if (why == null || !why.startsWith(WRONG_CODE)) return null;
        String step = Hap.stepIn(why);
        return step != null ? step : Hap.M4;
    }
    /**
     * Why the same code is asked for again: the TV refuses tries for a while yet (HomeKit's backoff at M2), the code on
     * its screen is checked after that; the code was typed before that wait was over (kept, nothing sent).
     */
    static final String WAIT = "wait", EARLY = "early";
    /** How many codes are asked for one show before giving up (each wrong one may count towards the TV's lockout). */
    static final int CODE_TRIES = 3;
    /** The client type of the remote-control stream (Apple's, from the receivers' own code: pyatv, dart_cast). */
    private static final String CLIENT_TYPE = "A6B27562-B43A-4F2D-B75F-82391E250194";
    private static final long FEEDBACK_MS = 2000;

    /** The phone's pairings and its name to TVs; set by the app (LuchApp), in memory until then and in the tests. */
    static volatile AirPlayPairings pairings = AirPlayPairings.memory();
    static volatile String ourName = "Luch";

    private final OtherTv tv;
    /** The connection the show goes on; volatile: closed from another thread while a request waits. */
    private volatile AirPlayConn conn;
    private volatile AirPlayConn events;
    private volatile DatagramSocket timing;
    private volatile boolean closed;
    /** Who types a code: kept for the stills' own session. */
    private volatile Link.Ui ui;
    /** Photos as stills over a mirroring session, on a TV without PUT /photo (AirPlayStills); null until one. */
    private volatile AirPlayStills stills;
    /** /info's dictionary (empty when the TV had none). */
    private volatile Map<String, Object> info = Collections.emptyMap();
    /** "plain" (the old way), "transient" or "paired". */
    String how = "plain";
    /** The play queue's stream id, null on AirPlay 1's /play. */
    private volatile String streamId;
    /** The uuid of the item last given to the TV: seek names it. */
    private volatile String item = upperUuid();
    private long seekId = 1, messageId = 1;
    private volatile long lastFeedback;
    private final NtpClock clock = new NtpClock();

    // what the TV last said (under this)
    private String state, detail;
    private double pos = -1, dur, rate = 1;
    private long posAt;
    private boolean played;
    private int askedInfo = -1;

    AirPlayPlay(OtherTv tv) {
        this.tv = tv;
    }

    @Override
    public JSONObject connect() throws IOException {
        return connect(null);
    }

    @Override
    public JSONObject connect(Link.Ui ui) throws IOException {
        this.ui = ui;
        AirPlayConn c = tv.homekit() ? link(ui) : AirPlayConn.open(tv.address, tv.port);
        conn = c;
        if (closed) {   // closed while the code was typed: nothing is left open
            c.close();
            conn = null;
            throw new IOException("closed");
        }
        return null;   // the TV tells no volume
    }

    /**
     * The paired, sealed connection a mirroring session goes on ({@link AirPlayScreen}): the same pairing as a video's
     * (a kept one verified, transient where allowed, else the TV's code asked through {@code ui}), one try at a time.
     */
    AirPlayConn screenLink(Link.Ui ui) throws IOException {
        AirPlayConn c = link(ui);
        conn = c;
        if (closed) {
            c.close();
            conn = null;
            throw new IOException("closed");
        }
        return c;
    }

    /** The pairing's secret of the last link: the keys of the picture, the sound's events and more come from it. */
    byte[] secret() {
        return secret;
    }

    /** The TV's /info, asked before the pairing (empty when it had none). */
    Map<String, Object> info() {
        return info;
    }

    // ---------- the link: /info, pairing, sealing ----------

    private static final Map<String, String> HKP3 = Collections.singletonMap("X-Apple-HKP", "3");

    /** The try to this TV that AirPlayGate let through, while link() goes on. */
    private AirPlayGate.Try gate;

    /** Pairing and sealing, one try at a time to this TV (AirPlayGate): nothing sent while its code waits elsewhere. */
    private AirPlayConn link(Link.Ui ui) throws IOException {
        AirPlayGate.Try t = AirPlayGate.enter(tv, ui, () -> closed);
        gate = t;
        try {
            return linkGated(ui);
        } finally {
            gate = null;
            AirPlayGate.leave(t);
        }
    }

    private AirPlayConn linkGated(Link.Ui ui) throws IOException {
        AirPlayPairings store = pairings;
        String why = null;
        // the step pair-verify last failed at: the pairing the TV would not take is said with it
        String verifyStep = null;
        for (int round = 0; round < 3; round++) {
            AirPlayConn c = AirPlayConn.open(tv.address, tv.port);
            try {
                AirPlayConn.Message r = c.request("GET", "/info", null, null, null);
                Object i = BPlist.decodeAny(r.body);
                @SuppressWarnings("unchecked")
                Map<String, Object> d = i instanceof Map ? (Map<String, Object>) i : Collections.<String, Object>emptyMap();
                info = d;
                long flags = d.get("statusFlags") instanceof Number ? ((Number) d.get("statusFlags")).longValue() : tv.statusFlags;
                if ((flags & OtherTv.SF_BUSY) != 0) throw new Link.Failure("busy", "it is busy playing for another device");
                long features = d.get("features") instanceof Number ? ((Number) d.get("features")).longValue() : tv.features;
                Hap.Pairing kept = why == null ? store.get(tv.id) : null;
                if (kept != null) {
                    try {
                        secret = verify(c, kept);
                        c.seal(secret);
                        how = "paired";
                        return c;
                    } catch (Hap.Unpaired gone) {
                        // reset, or it forgot this phone: paired again with its code (the kept pairing stays until
                        // the new one replaces it, so a stranger at its address cannot make the phone drop it)
                        c.close();
                        verifyStep = Hap.stepIn(gone.getMessage());
                        why = FORGOTTEN;
                        continue;
                    }
                }
                if (tv.homeOnly) {
                    throw new Link.Failure("not_allowed", "it lets only the people of its Apple Home use it: allow "
                            + "everyone on the same network in its AirPlay settings or in the Home app");
                }
                if ((flags & OtherTv.SF_PASSWORD) != 0) {
                    c.close();
                    AirPlayGate.asksPassword(tv.id);
                    pairWithCode(ui, true, why);
                    why = null;
                    continue;
                }
                // a TV that showed a code in this run is asked for it straight away: a transient pairing tried first
                // would fail there anyway, and it may count as a wrong code. "Pair once" (0x200: an LG's 0x244, an
                // Apple TV for other people's devices) means pairing is needed, as OwnTone and pyatv read it: a
                // transient try is checked against the code by such a TV and counted as a wrong one (LG field report,
                // luchd 0.7.3), so its code straight away too, on another maker's TV (feature bit 26 or 51). An Apple
                // device saying it (a Mac's 0x204) takes a transient pairing when it allows anyone: that goes first
                boolean pairOnce = (flags & OtherTv.SF_ONE_TIME_PAIRING) != 0 && OtherTv.thirdParty(features);
                if ((flags & OtherTv.SF_PIN) != 0 || pairOnce || why != null || AirPlayGate.showedCode(tv.id)) {
                    c.close();
                    pairWithCode(ui, false, why);
                    why = null;
                    continue;
                }
                try {
                    secret = transientPairing(c);
                    c.seal(secret);
                    how = "transient";
                    return c;
                } catch (Link.Failure refused) {
                    // a TV that wants to be paired once (an Apple TV, a TV set so) may show a code; a busy one is
                    // told, never asked for a code
                    c.close();
                    if ("password".equals(refused.code)) {
                        AirPlayGate.asksPassword(tv.id);
                        pairWithCode(ui, true, null);
                        continue;
                    }
                    // an Apple device that wants to be paired once (an Apple TV, a Mac for its own user) may show a code
                    boolean code = "code_first".equals(refused.code) || (flags & OtherTv.SF_ONE_TIME_PAIRING) != 0
                            && "not_allowed".equals(refused.code);
                    if (!code) throw refused;
                    pairWithCode(ui, false, null);
                }
            } catch (IOException | RuntimeException e) {
                c.close();
                throw e;
            }
        }
        String words = "it did not take this phone's pairing";
        throw new Link.Failure("not_allowed", verifyStep == null ? words : Hap.at(words, verifyStep));
    }

    /** POST of a TLV8 body to a pairing path; a refusal in HTTP terms as a Link.Failure. */
    private static byte[] postTlv(AirPlayConn c, String path, byte[] body, Map<String, String> hkp) throws IOException {
        AirPlayConn.Message r = c.request("POST", path, hkp, "application/octet-stream", body);
        switch (r.code()) {
            case 200: return r.body;
            case 470: throw new Link.Failure("code_first", "it asks for a code first");
            case 401: throw new Link.Failure("password", "it asks for its AirPlay password");
            case 453: throw new Link.Failure("busy", "it is busy playing for another device");
            case 403: throw new Link.Failure("not_allowed", "it refused this phone: allow AirPlay from everyone on the "
                    + "same network in its AirPlay settings");
            default: throw new IOException("it answered " + path + " with " + r.code());
        }
    }

    /** Pair-verify with a kept pairing, V1 to V4; a failure with its step (strict: pyatv's verify1 checks it too). */
    private byte[] verify(AirPlayConn c, Hap.Pairing p) throws IOException {
        Hap.Verify v = new Hap.Verify();
        String step = Hap.V2;
        try {
            byte[][] m3 = v.m3(postTlv(c, "/pair-verify", v.m1, HKP3), p);
            step = Hap.V4;
            byte[] m4;
            try {
                m4 = postTlv(c, "/pair-verify", m3[0], HKP3);
            } catch (Link.Failure refused) {
                // busy stays busy; a TV that will not have this pairing any more wants a new one
                if ("busy".equals(refused.code)) throw refused;
                throw new Hap.Unpaired(refused.detail != null ? refused.detail : refused.getMessage());
            }
            Hap.Verify.m4(m4);
            return m3[1];
        } catch (IOException e) {
            IOException named = at(e, step);
            AirPlayGate.say.line(tv.name + ": AirPlay pairing: pair-verify: " + words(named));
            throw named;
        }
    }

    /**
     * {@code e} with the pairing step it happened at in its words ("... (M6)"), its kind kept: a refusal stays one (a
     * lockout, busy), a kept pairing the TV no longer takes stays {@link Hap.Unpaired}, the person's cancel as it is.
     */
    static IOException at(IOException e, String step) {
        if (e instanceof Link.Refused) return e;
        if (Hap.endsWithStep(e.getMessage())) return e;
        if (e instanceof Hap.Refusal) return ((Hap.Refusal) e).at(step);
        if (e instanceof Hap.Unpaired) return new Hap.Unpaired(Hap.at(e.getMessage(), step));
        if (e instanceof Link.Failure) {
            Link.Failure f = (Link.Failure) e;
            return new Link.Failure(f.code, Hap.at(f.detail != null ? f.detail : "it refused", step), f.said);
        }
        return new IOException(Hap.at(e.getMessage(), step), e);
    }

    /** What the log says of {@code e}: a Link.Failure's own words, without its code ("busy: ..."). */
    static String words(IOException e) {
        return e instanceof Link.Failure && ((Link.Failure) e).detail != null ? ((Link.Failure) e).detail : e.getMessage();
    }

    /** Said before a transient pairing's failure: its words are said as they are (PairWords), no new code coming. */
    static final String ONE_SESSION = "the pairing for this session: ";

    /** {@code e}, a transient pairing's failure, said as it is: a lockout keeps its words, a refusal its kind. */
    static IOException oneSession(IOException e) {
        if (e instanceof Link.Refused) return e;
        if (e instanceof Link.Failure) {
            Link.Failure f = (Link.Failure) e;
            if ("airplay_locked".equals(f.code) || f.detail == null) return e;
            return new Link.Failure(f.code, ONE_SESSION + f.detail, f.said);
        }
        return new IOException(ONE_SESSION + e.getMessage(), e);
    }

    /** Transient pair-setup: the session's secret. HKP 4 as Apple's senders use with Apple's TVs; another maker's takes 3. */
    private byte[] transientPairing(AirPlayConn c) throws IOException {
        Map<String, String> hkp = Collections.singletonMap("X-Apple-HKP",
                OtherTv.thirdParty(tv.features) ? "3" : "4");
        String step = Hap.M2;
        try {
            Hap.Setup s = new Hap.Setup(postTlv(c, "/pair-setup", Hap.setupM1(true), hkp), Hap.TRANSIENT_CODE);
            step = Hap.M4;
            return s.m4(postTlv(c, "/pair-setup", s.m3, hkp));
        } catch (Hap.Refusal plain) {
            Hap.Refusal r = plain.at(step);
            if (r.code == Tlv8.ERR_AUTHENTICATION) {
                // it does not take the fixed code of a pairing for one session: it wants its own (a step, no failure)
                AirPlayGate.say.line(tv.name + ": AirPlay pairing (for this session): " + step + ": it does not take "
                        + "the fixed code: pairing with its code");
                throw new Link.Failure("code_first", Hap.at("it does not take the fixed code of a pairing for one "
                        + "session", step));
            }
            AirPlayGate.say.line(tv.name + ": AirPlay pairing (for this session): " + r.getMessage());
            throw oneSession(refusal(tv, r));
        } catch (Link.Refused cancelled) {
            throw cancelled;
        } catch (IOException e) {
            // a code first, its password, busy, not allowed keep their kind (Link.Failure's code), named by step
            IOException named = at(e, step);
            if (named instanceof Link.Failure && ("code_first".equals(((Link.Failure) named).code)
                    || "password".equals(((Link.Failure) named).code))) {
                // a TV that wants its code or password asks for it: the next step, no failure
                AirPlayGate.say.line(tv.name + ": AirPlay pairing (for this session): " + step + ": "
                        + ((Link.Failure) named).detail + ": pairing with its " + ((Link.Failure) named).code
                        .replace("code_first", "code"));
                throw named;
            }
            AirPlayGate.say.line(tv.name + ": AirPlay pairing (for this session): " + words(named));
            throw oneSession(named);
        }
    }

    /** The longest backoff at M2 the phone waits out by itself before M1 again, the code typed (as luchd's). */
    static final long FINISH_WAITS_MS = 15_000;
    /**
     * The longest backoff a code on the TV's screen is kept through: it is asked for again with the wait, M1 on the same
     * connection once it is typed after it. A longer one is the lockout (AirPlayGate.lock).
     */
    static final long KEEP_CODE_FOR_MS = 120_000;

    private static final String ALLOW_EVERYONE = "it refused this phone: allow AirPlay from everyone on the same "
            + "network in its AirPlay settings";

    /**
     * Pair-setup with the code the TV shows or its password, typed by the person; asked again with why after a wrong
     * one, never after the TV locked new tries out. The pairing is kept. A code: {@code /pair-pin-start} only, and
     * pair-setup M1 to M6 on that connection once it is typed, as Apple's senders and pyatv ({@code start_pairing},
     * {@code finish_pairing}) do: an LG counts each code it shows as a try and throttles M1 after it (HomeKit's backoff:
     * 1 s, then 2, 4, 8...), so an M1 sent at once met that backoff every time while the code stayed on its screen.
     */
    private void pairWithCode(Link.Ui ui, boolean password, String why) throws IOException {
        AirPlayGate.Try t = gate;
        String wrongAt = Hap.M4;   // the step the TV last said the code was wrong at
        for (int tries = 0; tries < CODE_TRIES; tries++) {
            AirPlayConn c = AirPlayConn.open(tv.address, tv.port);
            try {
                byte[] m2 = null, code;
                if (!password) {
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: asking it to show a code");
                    AirPlayConn.Message r;
                    try {
                        r = c.request("POST", "/pair-pin-start", HKP3, null, null);
                    } catch (Link.Refused cancelled) {
                        throw cancelled;
                    } catch (IOException e) {
                        IOException named = at(e, Hap.PIN_START);
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + words(named));
                        throw named;
                    }
                    if (r.code() == 401) {
                        // it asks for its AirPlay password now (its settings changed): that is what is typed
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: it asks for its password instead");
                        AirPlayGate.asksPassword(tv.id);
                        password = true;
                        tries--;
                        continue;
                    }
                    // a Mac allowing only its own user, a TV set to its Home only
                    if (r.code() == 403) {
                        Link.Failure f = new Link.Failure("not_allowed", Hap.at(ALLOW_EVERYONE, Hap.PIN_START));
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + f.detail);
                        throw f;
                    }
                    if (r.code() == 453) {
                        Link.Failure f = new Link.Failure("busy", Hap.at("it is busy playing for another device",
                                Hap.PIN_START));
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + f.detail);
                        throw f;
                    }
                    if (r.code() != 200) {
                        String w = Hap.at("the TV did not show a code: it answered the request to show a code with "
                                + r.code(), Hap.PIN_START);
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + w);
                        throw new IOException(w);
                    }
                    if (t != null) AirPlayGate.codeShown(t, false);
                    String[] typed = new String[1];
                    m2 = codeTyped(ui, c, why, t, typed);
                    code = typed[0].getBytes(java.nio.charset.StandardCharsets.UTF_8);
                } else {
                    try {
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing with its password (pair-setup M1)");
                        m2 = postTlv(c, "/pair-setup", Hap.setupM1(false), HKP3);
                        // a TV that refuses at once (busy, locked out: LUCH-5J) says so at M2, before anything is typed
                        Hap.refused(m2);
                    } catch (Hap.Refusal plain) {
                        Hap.Refusal r = plain.at(Hap.M2);
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: it refused pair-setup: " + r.getMessage());
                        throw refusal(tv, r);
                    } catch (Link.Refused cancelled) {
                        throw cancelled;
                    } catch (IOException e) {
                        IOException named = at(e, Hap.M2);
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + words(named));
                        throw named;
                    }
                    if (t != null) AirPlayGate.codeShown(t, true);
                    code = askWatching(ui, c, true, why, t, 0).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                }
                AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + (password ? "password" : "code") + " typed ("
                        + code.length + " characters), sending M3");
                // this phone's identity and the pairing's storage are no step of the TV's: their failures are said
                // as they are
                Hap.Identity us = pairings.identity();
                String step = Hap.M2;
                Hap.Setup s;
                Hap.Pairing p;
                try {
                    s = new Hap.Setup(m2, code);
                    step = Hap.M4;
                    s.m4(postTlv(c, "/pair-setup", s.m3, HKP3));
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: M4: the code is right, sending our identity (M5)");
                    step = Hap.M6;
                    p = s.m6(postTlv(c, "/pair-setup", s.m5(us), HKP3), us);
                } catch (Hap.Refusal plain) {
                    Hap.Refusal r = plain.at(step);
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + step + ": " + r.getMessage());
                    if (r.code != Tlv8.ERR_AUTHENTICATION) throw refusal(tv, r);
                    wrongAt = step;
                    why = wrongAt(step);
                    continue;
                } catch (Link.Refused cancelled) {
                    throw cancelled;
                } catch (IOException e) {
                    IOException named = at(e, step);
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + step + ": " + words(named));
                    throw named;
                }
                pairings.put(tv.id, tv.name, p);
                if (s.m6Warning != null) {
                    // kept all the same (Hap.Setup.m6: LG's AirPlay SDK; pyatv does not verify M6)
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: M6: warning: " + s.m6Warning
                            + "; paired all the same, as pyatv pairs with LG's AirPlay SDK (pair-verify checks the"
                            + " TV with this key next time)");
                } else {
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: M6: paired");
                }
                return;
            } finally {
                c.close();
            }
        }
        throw new Link.Failure("airplay_wrong_code", Hap.at("the code was wrong " + CODE_TRIES + " times", wrongAt));
    }

    /**
     * The code shown ({@code /pair-pin-start} done on {@code c}) asked for, and pair-setup M1 sent with it typed: M2
     * ready for M3, the code in {@code typed[0]}. A backoff at M2 up to {@link #FINISH_WAITS_MS} is waited out and M1
     * goes again on the same connection (no new code: the one on the screen stays valid); up to
     * {@link #KEEP_CODE_FOR_MS} the same code is asked for again with the wait ({@link #WAIT}), a code typed while more
     * than {@link #FINISH_WAITS_MS} of it is left is kept and asked for again ({@link #EARLY}), nothing sent; longer, or
     * the connection gone, the lockout. An ask ended while the TV still refuses tries leaves its lockout in AirPlayGate.
     */
    private byte[] codeTyped(Link.Ui ui, AirPlayConn c, String why, AirPlayGate.Try t, String[] typed) throws IOException {
        long waitUntil = 0;
        while (true) {
            long left = waitUntil - AirPlayGate.MONOTONIC.now();
            String code;
            try {
                code = askWatching(ui, c, false, why, t, Math.max(0, left));
            } catch (IOException over) {
                left = waitUntil - AirPlayGate.MONOTONIC.now();
                if (left > 0) AirPlayGate.lock(tv.id, tv.name, left);   // nothing to it until then, from any show
                throw over;
            }
            left = waitUntil - AirPlayGate.MONOTONIC.now();
            if (left > FINISH_WAITS_MS) {
                AirPlayGate.say.line(tv.name + ": AirPlay pairing: a code typed while the TV refuses tries: not sent yet ("
                        + tv.name + " refuses tries for " + AirPlayGate.words(left)
                        + ": then type the code on its screen again)");
                if (t != null) AirPlayGate.codeShown(t, false);
                why = EARLY;
                continue;
            }
            if (left > 0) pause(left + RETRY_PAD_MS);
            // a wait already done before M1 is the one waited out here: no second one after it
            boolean waited = left > 0;
            while (true) {
                AirPlayGate.say.line(tv.name + ": AirPlay pairing: pair-setup M1 for the code typed");
                byte[] m2;
                try {
                    m2 = postTlv(c, "/pair-setup", Hap.setupM1(false), HKP3);
                } catch (Link.Refused cancelled) {
                    throw cancelled;
                } catch (IOException e) {
                    IOException named = at(e, Hap.M2);
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + words(named));
                    throw named;
                }
                Long d = Hap.lockout(m2);
                if (d == null) {
                    try {
                        Hap.refused(m2);
                    } catch (Hap.Refusal plain) {
                        Hap.Refusal r = plain.at(Hap.M2);
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: it refused pair-setup: " + r.getMessage());
                        throw refusal(tv, r);
                    } catch (IOException short_) {
                        // an M2 that is no TLV8 (cut short): said at M2
                        IOException named = at(short_, Hap.M2);
                        AirPlayGate.say.line(tv.name + ": AirPlay pairing: " + words(named));
                        throw named;
                    }
                    typed[0] = code;
                    return m2;
                }
                boolean open = !c.peerClosed(1);
                if (!waited && d <= FINISH_WAITS_MS && open) {
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: M2: it refuses tries for " + AirPlayGate.words(d)
                            + ": M1 again after that, same code");
                    waited = true;
                    pause(d + RETRY_PAD_MS);
                    continue;
                }
                if (d <= KEEP_CODE_FOR_MS && open) {
                    AirPlayGate.say.line(tv.name + ": AirPlay pairing: M2: it refuses tries for " + AirPlayGate.words(d)
                            + ": the code is kept for then");
                    waitUntil = AirPlayGate.MONOTONIC.now() + d;
                    if (t != null) AirPlayGate.codeShown(t, false);
                    why = WAIT;
                    break;
                }
                AirPlayGate.say.line(tv.name + ": AirPlay pairing: it refused pair-setup: it refuses new tries for a "
                        + "while after wrong codes (M2): try again in " + AirPlayGate.words(d));
                throw refusal(tv, new Hap.Refusal(Tlv8.ERR_BACKOFF, d).at(Hap.M2));
            }
        }
    }

    /** Waits {@code ms}; a stopped show (closed, or interrupted) gives up, nothing more sent to the TV. */
    private void pause(long ms) throws IOException {
        long end = AirPlayGate.MONOTONIC.now() + ms;
        try {
            for (long left = ms; left > 0; left = end - AirPlayGate.MONOTONIC.now()) {
                if (closed) throw new Link.Refused("cancelled", "stopped while the TV refused tries", 0);
                Thread.sleep(Math.min(left, AirPlayGate.LOOK_MS));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Link.Refused("cancelled", "interrupted", 0);
        }
        if (closed) throw new Link.Refused("cancelled", "stopped while the TV refused tries", 0);
    }

    /** Past a TV's retry delay: it may round it down or count from its answer. */
    private static final long RETRY_PAD_MS = 250;

    /** How often pair-setup's connection is looked at while the code waits: the TV closing it takes the code away. */
    static volatile int watchMs = 500;

    /**
     * {@link #ask}, while a watcher looks at pair-setup's connection {@code c}: the TV closing it (its code taken away)
     * ends the ask ({@code airplay_code_gone}). The code waits no more when this returns.
     */
    private String askWatching(Link.Ui ui, AirPlayConn c, boolean password, String why, AirPlayGate.Try t,
                               long waitMs) throws IOException {
        Thread asking = Thread.currentThread();
        final Object lock = new Object();
        final boolean[] gone = {false}, done = {false};
        Thread watch = new Thread(() -> {
            while (true) {
                synchronized (lock) {
                    if (done[0]) return;
                }
                if (c.peerClosed(watchMs)) {
                    synchronized (lock) {
                        if (done[0]) return;
                        gone[0] = true;
                        asking.interrupt();
                    }
                    return;
                }
            }
        }, "luch-airplay-code");
        watch.setDaemon(true);
        watch.start();
        boolean taken = false;
        try {
            String typed = ask(ui, password, why, waitMs);
            taken = true;
            if (t != null) AirPlayGate.codeOver(t, waitMs > 0 ? "a code typed while the TV refused tries"
                    : "the code typed goes to the TV");
            return typed;
        } catch (Link.Refused r) {
            boolean tvGone;
            synchronized (lock) {
                done[0] = true;
                tvGone = gone[0];
            }
            if (tvGone) {
                Thread.interrupted();   // the watcher's, not the person's
                if (t != null) AirPlayGate.codeOver(t, "the TV took its code away (it closed pair-setup's connection)");
                if (password) throw new IOException("it closed the connection while its password was asked for");
                throw new Link.Failure("airplay_code_gone", "it no longer shows that code: show on it again for a new one");
            }
            if (t != null) AirPlayGate.codeOver(t, "given up (" + r.getMessage() + ")");
            throw r;
        } finally {
            synchronized (lock) {
                done[0] = true;
            }
            try {
                watch.join(watchMs + 1000L);
            } catch (InterruptedException e) {
                if (!gone[0]) Thread.currentThread().interrupt();
            }
            if (taken && gone[0]) Thread.interrupted();   // closed just after the code came: M3 will say so
        }
    }

    private static Link.Failure refusal(OtherTv tv, Hap.Refusal r) {
        if (r.lockedOut()) {
            // kept: nothing goes to it until then, from any show (AirPlayGate)
            AirPlayGate.lock(tv.id, tv.name, r.lockedMs);
            return AirPlayGate.locked(r.lockedMs, r.step);
        }
        if (r.code == Tlv8.ERR_BUSY) return new Link.Failure("busy", r.getMessage());
        return new Link.Failure("not_allowed", r.getMessage());
    }

    /** The code (cleaned) or password the person typed; a show nobody typed one for is cancelled, said as nothing. */
    private String ask(Link.Ui ui, boolean password, String why, long waitMs) throws IOException {
        String typed;
        try {
            typed = ui == null ? null : ui.airPlayCode(tv.name, password, password ? null : tv.codeHint(), why, waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Link.Refused("cancelled", "interrupted", 0);
        }
        if (typed == null) throw new Link.Refused("cancelled", "no code typed", 0);
        if (password) return typed;
        String digits = AirPlayCodes.clean(typed);
        if (digits == null) throw new Link.Refused("cancelled", "not a code: " + typed.length() + " characters", 0);
        return digits;
    }

    // ---------- showing ----------

    @Override
    public void show(OtherLink.Item item) throws IOException {
        AirPlayConn c = conn;
        if (c == null) throw new IOException("not connected");
        if (item.photo) {
            photo(c, item);
            return;
        }
        photoUp = false;
        boolean queue = c.sealed() && OtherTv.bit(features(), OtherTv.F_VIDEO_V2);
        // what the TV says from now on is about this item: forgotten before it is sent, not after
        synchronized (this) {
            played = false;
            state = null;
            pos = -1;
            dur = 0;
        }
        String uuid = upperUuid();
        this.item = uuid;
        if (queue && streamId == null) {
            queue(c, item, uuid);
        } else if (queue) {
            int code = command(c, cmd("type", "insertPlayQueueItem", "item", queueItem(item, uuid)));
            if (code != 200) throw refused(code, "the link");
            setRate(c, item.paused ? 0 : 1);
        } else {
            playV1(c, item, uuid);
        }
    }

    /** What is said when a photo cannot go: the TV shows none by its bytes, or refused this one (luchd's NO_PHOTO). */
    static final String NO_PHOTO = "it shows no photos by link";
    /**
     * The most of a photo's bytes sent: what is read is held whole while it goes (sealed block by block). A photo made
     * to fit 3840x2160 (PhotoFit) is a few MB; an original phone JPEG may be more. Not final: the tests lower it.
     */
    static volatile int photoMax = 16 << 20;
    /** How long a TV may take to answer a photo's PUT (a big JPEG, a slow TV) before the connection is given up. */
    static final int PHOTO_ANSWER_MS = 30000;
    /** The whole PUT, writing included (a socket's write has no time limit): the connection is closed after it. */
    static final long PHOTO_ALL_MS = 60000;
    /** A photo is up (not a video): nothing is asked of the TV while it is, as luchd. */
    private volatile boolean photoUp;

    @Override
    public boolean sendsPhotoBytes() {
        return true;
    }

    /**
     * A photo as luchd's play.rs shows it: {@code PUT /photo} with the JPEG's bytes (read from this phone's own link to
     * it: ShareServer.readOwn), each its own {@code X-Apple-AssetKey}, on the paired, sealed connection of a TV with
     * feature 1. Anything but a JPEG is refused, never sent (AirPlay's image_types is image/jpeg alone, so the plan makes
     * other kinds a JPEG). A video's play queue is ended first: the photo replaces it. While a photo is up nothing is
     * asked of the TV (as luchd, on every TV: photoUp): a TV gone is found at the next photo or stop.
     */
    private void photo(AirPlayConn c, OtherLink.Item item) throws IOException {
        if (!c.sealed() || !OtherTv.bit(features(), OtherTv.F_PHOTO) || photoRefused) {
            // a TV that mirrors shows it as a still picture (luchd's still.rs)
            if (AirPlayStills.possible(tv, features())) {
                still(item);
                return;
            }
            throw new Link.Failure("unsupported", NO_PHOTO);
        }
        byte[] jpeg;
        try {
            jpeg = ShareServer.readOwn(item.url, photoMax);
        } catch (ShareServer.TooBig big) {
            throw new Link.Failure("unsupported", "the photo is " + big.getMessage() + " to send to an AirPlay TV");
        }
        if (!isJpeg(jpeg)) throw new Link.Failure("unsupported", NO_PHOTO + ": only a JPEG goes as it is");
        if (streamId != null) {
            try {
                stop();
            } catch (IOException gone) {
                // the connection is closed with it: the photo cannot go on it
                throw new IOException("the TV did not end the video before the photo: " + gone.getMessage(), gone);
            }
        }
        photoUp = true;
        synchronized (this) {
            played = false;
            state = null;
            detail = null;
            pos = -1;
            dur = 0;
        }
        try {
            putPhoto(c, jpeg);
        } catch (Link.Failure refused) {
            // a TV that announces photos and refuses PUT /photo mirrors it as a still, as luchd does on NO_PHOTO
            if (!AirPlayStills.possible(tv, features())) throw refused;
            photoRefused = true;
            still(item);
        }
    }

    /** The TV refused PUT /photo once: the rest of the photos go as stills at once. */
    private volatile boolean photoRefused;

    /** A photo as a still over a mirroring session of its own (AirPlayStills), made at the first one. */
    private void still(OtherLink.Item item) throws IOException {
        byte[] jpeg;
        try {
            jpeg = ShareServer.readOwn(item.url, photoMax);
        } catch (ShareServer.TooBig big) {
            throw new Link.Failure("unsupported", "the photo is " + big.getMessage() + " to send to an AirPlay TV");
        }
        if (streamId != null) stop();
        AirPlayStills s = stills;
        if (s == null) stills = s = new AirPlayStills(tv, ui);
        photoUp = true;
        try {
            s.show(jpeg);
        } catch (IOException e) {
            s.close();
            if (stills == s) stills = null;
            throw e;
        }
    }

    /** The stills' session ended, when there was one. */
    private void endStills() {
        AirPlayStills s = stills;
        stills = null;
        if (s != null) s.close();
    }

    static boolean isJpeg(byte[] b) {
        return b.length >= 4 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8;
    }

    /** {@code PUT /photo} with a JPEG's bytes, its own asset key; anything but 200 said as luchd says it. */
    static void putPhoto(AirPlayConn c, byte[] jpeg) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-Apple-AssetKey", upperUuid());
        h.put("X-Apple-Transition", "Dissolve");
        // a TV that stops reading mid-photo would hold the write for ever: the connection is closed after PHOTO_ALL_MS
        Thread dog = new Thread(() -> {
            try {
                Thread.sleep(PHOTO_ALL_MS);
                c.close();
            } catch (InterruptedException done) {
                // answered in time
            }
        }, "luch-airplay-photo-deadline");
        dog.setDaemon(true);
        dog.start();
        AirPlayConn.Message r;
        try {
            r = c.request("PUT", "/photo", h, "image/jpeg", jpeg, PHOTO_ANSWER_MS);
        } finally {
            dog.interrupt();
        }
        if (r.code() != 200) throw new Link.Failure("unsupported", NO_PHOTO + " (it answered " + r.code() + ")");
    }

    /** The TV's feature bits: its /info, else what it announced. */
    private long features() {
        Object f = info.get("features");
        if (f instanceof Number) return ((Number) f).longValue();
        return tv.features;
    }

    private void playV1(AirPlayConn c, OtherLink.Item item, String uuid) throws IOException {
        AirPlayConn.Message a = c.request("POST", "/play", null, BPlist.MIME, playBody(item, uuid));
        if (a.code() == 401 || a.code() == 403 || a.code() == 470) {
            throw new Link.Failure("not_allowed", tv.homekit() && !c.sealed()
                    ? "this AirPlay TV wants to be paired first"
                    : "this AirPlay TV wants a password or its own allowance first");
        }
        if (a.code() != 200) throw new IOException("the TV answered /play with " + a.code());
    }

    /** The {@code /play} body: the link, where to start, the item's id, playing or paused. */
    static byte[] playBody(OtherLink.Item item, String uuid) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("Content-Location", item.url);
        d.put("Start-Position-Seconds", 0.0);
        d.put("uuid", uuid);
        d.put("rate", item.paused ? 0.0 : 1.0);
        return BPlist.encode(d);
    }

    /** The session (NTP timing on our port, the events connection, RECORD), the remote-control stream, the item. */
    private void queue(AirPlayConn c, OtherLink.Item item, String uuid) throws IOException {
        try {
            startQueue(c, item, uuid);
        } catch (IOException | RuntimeException e) {
            endSession();
            throw e;
        }
    }

    /** The timing socket and the events connection closed, and no stream: the next show sets them up again. */
    private void endSession() {
        streamId = null;
        DatagramSocket t = timing;
        timing = null;
        if (t != null) t.close();
        AirPlayConn ev = events;
        events = null;
        if (ev != null) ev.close();
    }

    private void startQueue(AirPlayConn c, OtherLink.Item item, String uuid) throws IOException {
        DatagramSocket t = new DatagramSocket(new InetSocketAddress(c.local, 0));
        timing = t;
        Thread answer = new Thread(() -> answerTiming(t), "luch-airplay-timing");
        answer.setDaemon(true);
        answer.start();
        AirPlayPairings store = pairings;
        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("deviceID", store.deviceId());
        setup.put("macAddress", store.deviceId());
        setup.put("sessionUUID", upperUuid());
        setup.put("sessionCorrelationUUID", upperUuid());
        setup.put("timingPort", (long) t.getLocalPort());
        setup.put("timingProtocol", "NTP");
        setup.put("name", ourName);
        setup.put("model", "Luch");
        setup.put("osName", "Android");
        setup.put("sourceVersion", "870.14.1");
        Map<String, Object> p = answer(c.request("SETUP", null, null, BPlist.MIME, BPlist.encodeAny(setup)), "SETUP");
        Object port = p.get("eventPort");
        if (port instanceof Number && ((Number) port).intValue() > 0) {
            try {
                AirPlayConn ev = AirPlayConn.events(tv.address, ((Number) port).intValue(), secret);
                events = ev;
                Thread listen = new Thread(() -> listen(ev), "luch-airplay-events");
                listen.setDaemon(true);
                listen.start();
            } catch (IOException e) {
                // without it the state is only what was asked; playing goes on
            }
        }
        AirPlayConn.Message r = c.request("RECORD", null, null, null, null);
        if (r.code() != 200) throw refused(r.code(), "RECORD");
        lastFeedback = System.currentTimeMillis();
        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put("type", 130L);
        stream.put("controlType", 1L);
        stream.put("channelID", deviceIdOf() + "-RCS-2");
        stream.put("clientUUID", upperUuid());
        stream.put("clientTypeUUID", CLIENT_TYPE);
        Map<String, Object> streams = new LinkedHashMap<>();
        streams.put("streams", Collections.singletonList(stream));
        Map<String, Object> a = answer(c.request("SETUP", null, null, BPlist.MIME, BPlist.encodeAny(streams)),
                "the remote-control SETUP");
        Object list = a.get("streams");
        Object id = list instanceof List && !((List<?>) list).isEmpty() && ((List<?>) list).get(0) instanceof Map
                ? ((Map<?, ?>) ((List<?>) list).get(0)).get("streamID") : null;
        if (!(id instanceof Number)) throw new IOException("the remote-control SETUP: no stream id");
        streamId = String.valueOf(id);
        int code = command(c, cmd("type", "insertPlayQueueItem", "item", queueItem(item, uuid)));
        if (code != 200) throw refused(code, "the link");
        // pause at the end rather than go on to nothing, as iOS and macOS do; then play (or stay paused)
        command(c, cmd("type", "setProperty", "property", "actionAtItemEnd", "value", 1L));
        code = setRate(c, item.paused ? 0 : 1);
        if (code != 200) throw refused(code, "setRate");
    }

    /** The pairing's secret (transient or verified): the events connection's keys come from it too. */
    private volatile byte[] secret;

    /** The device id as its channel name wants it: from its /info, else from its id here ("A2:8C:C9:00:40:60"). */
    private String deviceIdOf() {
        Object d = info.get("deviceID");
        if (d instanceof String) return ((String) d).toUpperCase(Locale.ROOT);
        String hex = tv.id.substring(tv.id.indexOf(':') + 1).toUpperCase(Locale.ROOT);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i + 1 < hex.length(); i += 2) b.append(i == 0 ? "" : ":").append(hex, i, i + 2);
        return b.toString();
    }

    private static Map<String, Object> answer(AirPlayConn.Message r, String what) throws IOException {
        if (r.code() != 200) throw refused(r.code(), what);
        Object p = BPlist.decodeAny(r.body);
        @SuppressWarnings("unchecked")
        Map<String, Object> m = p instanceof Map ? (Map<String, Object>) p : new LinkedHashMap<>();
        return m;
    }

    private static IOException refused(int code, String what) {
        if (code == 453) return new Link.Failure("busy", "it is busy playing for another device");
        if (code == 403 || code == 401) return new Link.Failure("not_allowed", "it refused " + what);
        return new IOException("it answered " + what + " with " + code);
    }

    /** The play queue's item: the link, file or streaming (HLS), where to start as a CMTime. */
    static Map<String, Object> queueItem(OtherLink.Item item, String uuid) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("uuid", uuid);
        d.put("Content-Location", item.url);
        d.put("playbackRestrictions", 0L);
        d.put("referenceRestrictions", 3L);
        d.put("supportsIntegratedTimeline", false);
        d.put("allowedCommonMediaClientDataKeys", 0L);
        d.put("snapTimeToPausePlayback", false);
        d.put("clientBundleID", "org.luch.sender");
        if (hls(item)) {
            Map<String, Object> invalid = cmtimeInvalid();
            d.put("mediaType", "streaming");
            d.put("timeToPausePlayback", invalid);
            d.put("timeToPauseBuffering", cmtimeInvalid());
        } else {
            d.put("mediaType", "file");
            d.put("Start-Position", cmtime(0));
        }
        if (!item.title.isEmpty()) d.put("title", item.title);
        return d;
    }

    /** HLS goes as "streaming" (a live playlist sent as "file" never starts), anything else as "file". */
    static boolean hls(OtherLink.Item item) {
        String path = item.url.split("[?#]")[0].toLowerCase(Locale.ROOT);
        return item.playlist || path.endsWith(".m3u8") || path.endsWith(".m3u") || item.mime.contains("mpegurl");
    }

    static Map<String, Object> cmtime(double secs) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("flags", 1L);
        t.put("value", (long) (Math.max(0, secs) * 1e9));
        t.put("epoch", 0L);
        t.put("timescale", 1_000_000_000L);
        return t;
    }

    private static Map<String, Object> cmtimeInvalid() {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("flags", 0L);
        t.put("value", 0L);
        t.put("epoch", 0L);
        t.put("timescale", 0L);
        return t;
    }

    /** Seconds of a CMTime (valid when bit 0 of its flags is set) or of a plain number; null otherwise. */
    static Double seconds(Object p) {
        if (p instanceof Number) {
            double d = ((Number) p).doubleValue();
            return Double.isNaN(d) || Double.isInfinite(d) ? null : d;
        }
        if (!(p instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) p;
        Object flags = m.get("flags"), value = m.get("value"), scale = m.get("timescale");
        if (flags instanceof Number && (((Number) flags).longValue() & 1) == 0) return null;
        if (!(value instanceof Number) || !(scale instanceof Number) || ((Number) scale).doubleValue() <= 0) return null;
        return ((Number) value).doubleValue() / ((Number) scale).doubleValue();
    }

    static Map<String, Object> cmd(Object... kv) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) d.put((String) kv[i], kv[i + 1]);
        return d;
    }

    /** A command on the remote-control stream: its property list inside params.data. */
    static byte[] commandBody(Map<String, Object> cmd) {
        return BPlist.encodeAny(Collections.singletonMap("params",
                Collections.singletonMap("data", BPlist.encodeAny(cmd))));
    }

    private int command(AirPlayConn c, Map<String, Object> cmd) throws IOException {
        if (streamId == null) throw new IOException("no remote-control stream");
        return c.request("POST", "/command", Collections.singletonMap("X-Apple-StreamID", streamId), BPlist.MIME,
                commandBody(cmd)).code();
    }

    private int setRate(AirPlayConn c, double r) throws IOException {
        return command(c, cmd("type", "setRate", "rate", r));
    }

    @Override
    public void command(String what, double at) throws IOException {
        AirPlayConn c = conn;
        if (c == null) throw new IOException("not connected");
        if (streamId == null) {
            String path = "seek".equals(what) ? String.format(Locale.ROOT, "/scrub?position=%.6f", at)
                    : String.format(Locale.ROOT, "/rate?value=%.6f", "pause".equals(what) ? 0.0 : 1.0);
            c.request("POST", path, null, null, null);
            return;
        }
        int code;
        if ("seek".equals(what)) {
            code = command(c, cmd("type", "seek", "time", cmtime(at), "item", cmd("uuid", item), "SeekID", seekId++));
            synchronized (this) {
                pos = at;
                posAt = System.currentTimeMillis();
            }
            // without the rate again a TV's player stays "loading" after a seek (dart_cast)
            if (code == 200 && "playing".equals(stateNow())) code = setRate(c, 1);
        } else {
            code = setRate(c, "pause".equals(what) ? 0 : 1);
        }
        if (code != 200) throw new IOException("the TV answered " + code);
        askInfo(c);
    }

    private synchronized String stateNow() {
        return state;
    }

    @Override
    public JSONObject setVolume(Integer level, Boolean muted) throws IOException {
        AirPlayConn c = conn;
        if (c == null || !c.sealed() || level == null && muted == null) throw new IOException("no volume control on this TV");
        int l = level == null ? 50 : level;
        double db = Boolean.TRUE.equals(muted) || l <= 0 ? -144.0 : -30.0 + 0.3 * l;
        AirPlayConn.Message r = c.request("SET_PARAMETER", null, null, "text/parameters",
                String.format(Locale.ROOT, "volume: %.6f\r\n", db).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        if (r.code() != 200) throw new IOException("the TV answered the volume with " + r.code());
        return null;
    }

    @Override
    public OtherLink.Seen poll(long waitMs) throws IOException {
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        AirPlayConn c = conn;
        if (c == null) throw new IOException("not connected");
        if (photoUp) return new OtherLink.Seen();   // a still's session ending is said at the next photo   // a photo says nothing, and nothing is asked (luchd)
        if (streamId != null) return pollQueue(c);
        if (c.sealed() && OtherTv.bit(features(), OtherTv.F_VIDEO_V2)) return new OtherLink.Seen();   // a session ended
        return pollV1(c);
    }

    private OtherLink.Seen pollV1(AirPlayConn c) throws IOException {
        AirPlayConn.Message a = c.request("GET", "/playback-info", null, null, null);
        OtherLink.Seen s = new OtherLink.Seen();
        Map<String, Object> info = BPlist.decode(a.body);
        Double d = BPlist.number(info, "duration"), p = BPlist.number(info, "position"), r = BPlist.number(info, "rate");
        if (d == null || d <= 0) return s;   // it says nothing: as it was
        s.dur = d;
        s.pos = p == null ? -1 : p;
        double rr = r == null ? 0 : r;
        synchronized (this) {
            if (rr > 0) played = true;
            // stopped at its end: played out
            s.state = rr == 0 && played && p != null && p >= d - 0.5 ? "ended" : rr > 0 ? "playing" : "paused";
        }
        return s;
    }

    /** The play queue: feedback to keep the session, the state asked (its answer comes as an event), what is known. */
    private OtherLink.Seen pollQueue(AirPlayConn c) throws IOException {
        long now = System.currentTimeMillis();
        if (now - lastFeedback >= FEEDBACK_MS) {
            c.request("POST", "/feedback", null, null, null);
            lastFeedback = now;
        }
        String now0;
        synchronized (this) {
            now0 = state;
        }
        // asked while it plays or loads, as Apple's senders ask; a paused or ended item changes only when told
        if (now0 == null || "playing".equals(now0) || "loading".equals(now0)) askInfo(c);
        OtherLink.Seen s = new OtherLink.Seen();
        synchronized (this) {
            if (events == null && state == null) return s;   // no events connection: it says nothing
            s.state = state;
            s.detail = detail;
            s.dur = dur;
            s.rate = rate;
            s.pos = pos < 0 ? -1 : "playing".equals(state) ? pos + (System.currentTimeMillis() - posAt) / 1000.0 * rate : pos;
        }
        return s;
    }

    private void askInfo(AirPlayConn c) throws IOException {
        int id;
        synchronized (this) {
            id = (int) messageId++;
            askedInfo = id;
        }
        command(c, cmd("type", "playbackInfo", "kind", "request", "messageID", (long) id));
    }

    /** The events connection: each request the TV sends is answered 200, then read. Ends when it closes. */
    private void listen(AirPlayConn ev) {
        try {
            while (!closed) {
                AirPlayConn.Message m = ev.readMessage();
                String cseq = m.headers.containsKey("cseq") ? m.headers.get("cseq") : "0";
                ev.write(("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nContent-Length: 0\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                Map<String, Object> p = eventBody(m.body);
                if (p != null) event(p);
            }
        } catch (IOException gone) {
            if (!closed && events == ev) {   // not one this phone ended itself (a stop, a session set up again)
                synchronized (this) {
                    // the TV ended the session (on its remote, or another device took it over)
                    if (!"ended".equals(state)) {
                        state = "idle";
                        detail = "the TV ended the session";
                    }
                }
            }
        }
    }

    /** A POST /command's property list, and inside params.data the command of a media stream (pyatv). */
    @SuppressWarnings("unchecked")
    static Map<String, Object> eventBody(byte[] body) {
        Object outer = BPlist.decodeAny(body);
        if (!(outer instanceof Map)) return null;
        Object params = ((Map<String, Object>) outer).get("params");
        Object data = params instanceof Map ? ((Map<String, Object>) params).get("data") : null;
        if (data instanceof byte[]) {
            Object inner = BPlist.decodeAny((byte[]) data);
            return inner instanceof Map ? (Map<String, Object>) inner : null;
        }
        return (Map<String, Object>) outer;
    }

    /** What a playbackState, a notification or the answer to playbackInfo says. */
    @SuppressWarnings("unchecked")
    synchronized void event(Map<String, Object> p) {
        Object params = p.get("params");
        Map<String, Object> pm = params instanceof Map ? (Map<String, Object>) params : Collections.<String, Object>emptyMap();
        String type = str(p.get("type")), name = str(p.get("name")), kind = str(p.get("kind"));
        if ("notification".equals(type) && "itemPlayedToEnd".equals(name)) {
            state = "ended";
            pos = dur;
            return;
        }
        if ("notification".equals(type) && "itemFailedToPlayToEnd".equals(name)) {
            state = "error";
            Object why = pm.containsKey("error") ? pm.get("error") : pm.get("errorDescription");
            detail = why instanceof String ? "the TV could not play it: " + why : "the TV could not play it";
            return;
        }
        Map<String, Object> from;
        String st;
        if ("playbackState".equals(type)) {
            from = pm.isEmpty() ? p : pm;
            st = name != null ? name : str(from.get("playbackState"));
        } else if ("response".equals(kind)) {
            Object id = p.get("messageID");
            if (!(id instanceof Number) || ((Number) id).intValue() != askedInfo) return;
            Object i = p.containsKey("info") ? p.get("info") : p.get("response");
            from = i instanceof Map ? (Map<String, Object>) i : p;
            st = str(from.get("playbackState"));
        } else {
            return;
        }
        Double at = seconds(from.get("position"));
        if (at == null) at = seconds(from.get("currentTime"));
        Double d = seconds(from.get("duration"));
        Object r = from.get("rate");
        if (d != null && d > 0) dur = d;
        if (at != null) {
            pos = at;
            posAt = System.currentTimeMillis();
        }
        if (st == null) return;
        switch (st) {
            case "playing":
                if (r instanceof Number && ((Number) r).doubleValue() > 0) rate = ((Number) r).doubleValue();
                if (!"playing".equals(state)) posAt = System.currentTimeMillis();
                state = "playing";
                played = true;
                break;
            case "paused":
                if ("playing".equals(state) && at == null) pos += (System.currentTimeMillis() - posAt) / 1000.0 * rate;
                state = "paused";
                break;
            case "loading":
            case "waiting":
            case "buffering":
                state = "loading";
                break;
            case "stopped":
            case "ended":
                String reason = str(p.get("reason"));
                if ("ended".equals(st) || "ended".equals(reason)) {
                    state = "ended";
                    pos = dur;
                } else if (played) {
                    state = "idle";
                    detail = reason == null || reason.isEmpty() ? "the TV stopped it" : "the TV stopped it (" + reason + ")";
                }
                break;
            default:
                break;
        }
    }

    private static String str(Object o) {
        return o instanceof String ? (String) o : null;
    }

    /** Answers the TV's NTP-style timing requests on our timing port (0xd2 asked, 0xd3 answered). */
    private void answerTiming(DatagramSocket t) {
        byte[] buf = new byte[128];
        while (!t.isClosed()) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                t.receive(p);
                long got = clock.now();
                byte[] reply = timingReply(Arrays.copyOf(p.getData(), p.getLength()), got, clock.now());
                if (reply != null) t.send(new DatagramPacket(reply, reply.length, p.getSocketAddress()));
            } catch (IOException e) {
                if (t.isClosed()) return;
            }
        }
    }

    /** The answer to a timing request: its origin time copied, when we got it, when we answer (64-bit NTP times). */
    static byte[] timingReply(byte[] req, long received, long now) {
        if (req.length != 32 || (req[0] & 0xFF) != 0x80 || (req[1] & 0x7F) != 0x52) return null;
        byte[] r = new byte[32];
        r[0] = (byte) 0x80;
        r[1] = (byte) 0xd3;
        r[2] = req[2];
        r[3] = req[3];
        System.arraycopy(req, 24, r, 8, 8);
        for (int i = 0; i < 8; i++) {
            r[16 + i] = (byte) (received >>> (8 * (7 - i)));
            r[24 + i] = (byte) (now >>> (8 * (7 - i)));
        }
        return r;
    }

    /** NTP time (seconds since 1900 in the high 32 bits, a fraction of 2^32 below) from a monotonic clock. */
    static final class NtpClock {
        private final long startNanos = System.nanoTime(), startNtp;

        NtpClock() {
            long ms = System.currentTimeMillis();
            startNtp = ntp(ms / 1000 + 2_208_988_800L, (ms % 1000) * 1_000_000L);
        }

        long now() {
            long d = System.nanoTime() - startNanos;
            return startNtp + ntp(d / 1_000_000_000L, d % 1_000_000_000L);
        }

        static long ntp(long secs, long nanos) {
            return secs << 32 | (nanos << 32) / 1_000_000_000L;
        }
    }

    /** A TEARDOWN's answer is waited for this long: the session ends either way. */
    static final int TEARDOWN_MS = 2000;

    @Override
    public void stop() throws IOException {
        endStills();
        AirPlayConn c = conn;
        if (c == null) return;
        if (streamId != null) {
            try {
                command(c, cmd("type", "stop"));
            } finally {
                try {
                    c.request("TEARDOWN", null, null, BPlist.MIME, BPlist.encodeAny(new LinkedHashMap<String, Object>()),
                            TEARDOWN_MS);
                } finally {
                    endSession();
                }
            }
        } else {
            c.request("POST", "/stop", null, null, null);
        }
    }

    @Override
    public void close() {
        closed = true;
        endStills();
        AirPlayConn c = conn, e = events;
        if (c != null) c.close();
        if (e != null) e.close();
        DatagramSocket t = timing;
        if (t != null) t.close();
    }

    static String upperUuid() {
        return UUID.randomUUID().toString().toUpperCase(Locale.ROOT);
    }

    /** For the tests: the stream id of the play queue (null on /play). */
    String streamId() {
        return streamId;
    }
}
