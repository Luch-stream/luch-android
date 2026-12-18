// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

/**
 * Bluetooth paired over Luch, the phone's side (PROTOCOL.md 4r, calls_bt): the computer tells its adapter's address,
 * the phone makes the bond to it, sends on the passkey its pairing shows, and says {@code bonded} and
 * {@code connected} as it sees them, or why not. Plain logic over a {@link Radio} (Android's in {@code BtRadio}, a
 * fake in the JVM tests) with a clock; {@link #tick} ends what takes too long.
 */
final class CallsBt {
    /** The phone's Bluetooth. */
    interface Radio {
        /** Null when Bluetooth can be used, else {@code no_bluetooth} or {@code no_permission}. */
        String problem();

        boolean bonded(String addr);

        /** Starts the bond; false when the system refused at once. Its events come to {@link Events}. */
        boolean bond(String addr, Events events);

        /** Whether the hands-free link to that device is up. */
        boolean hfp(String addr);

        /** Nothing more is waited for. */
        void done();
    }

    /** What the system says while a bond is made. */
    interface Events {
        /** The six digits the pairing shows, as Android hands them over (a number). */
        void passkey(int key);

        void bonded();

        /** The bond was not made: refused on either end, or it failed. */
        void unbonded();
    }

    interface Out {
        void send(JSONObject msg);
    }

    /** How long a pairing may take: as long as the computer's adapter stays pairable. */
    static final long PAIR_MS = 120_000;
    /** How long after the bond the hands-free link may take to come up. */
    static final long HFP_MS = 20_000;

    private enum Phase { IDLE, PAIRING, WAIT_HFP }

    private final Radio radio;
    private final CallTracker.Clock clock;
    /** The phone's own page: hears every state sent to the computer (the state; its passkey or reason). */
    interface Seen {
        void state(String state, String detail);
    }

    volatile Seen seen;
    private Phase phase = Phase.IDLE;
    private String addr;
    private Out out;
    private long deadline;

    CallsBt(Radio radio, CallTracker.Clock clock) {
        this.radio = radio;
        this.clock = clock;
    }

    /** Whether something is waited for: {@link #tick} must be called now and then. */
    synchronized boolean busy() {
        return phase != Phase.IDLE;
    }

    /** The computer's {@code do: pair} with its adapter's address. */
    synchronized void pair(String address, Out to) {
        end();
        out = to;
        addr = address;
        String problem = radio.problem();
        if (problem != null) {
            fail(problem, problem.equals("no_permission")
                    ? "Allow Nearby devices for Luch on the phone, then try again." : "Bluetooth is off on the phone.");
            return;
        }
        if (radio.bonded(addr)) {
            say(to, CallsWire.bt("bonded"));
            waitHfp();
            return;
        }
        Events events = new Events() {
            @Override
            public void passkey(int key) {
                synchronized (CallsBt.this) {
                    if (phase == Phase.PAIRING && out == to) say(to, CallsWire.btConfirm(key));
                }
            }

            @Override
            public void bonded() {
                synchronized (CallsBt.this) {
                    if (phase != Phase.PAIRING || out != to) return;
                    say(to, CallsWire.bt("bonded"));
                    waitHfp();
                }
            }

            @Override
            public void unbonded() {
                synchronized (CallsBt.this) {
                    if (phase == Phase.PAIRING && out == to) fail("refused", null);
                }
            }
        };
        phase = Phase.PAIRING;
        deadline = clock.now() + PAIR_MS;
        say(to, CallsWire.bt("pairing"));
        if (!radio.bond(addr, events)) fail("refused", "The phone's Bluetooth did not start the pairing.");
    }

    private void waitHfp() {
        if (radio.hfp(addr)) {
            say(out, CallsWire.btConnected());
            end();
            return;
        }
        phase = Phase.WAIT_HFP;
        deadline = clock.now() + HFP_MS;
    }

    /** The computer's {@code do: check}: the state now, for the address it paired with last ({@code known}). */
    synchronized void check(String known, Out to) {
        String problem = radio.problem();
        if (problem != null) to.send(CallsWire.btFailed(problem, null));
        else if (known == null || !radio.bonded(known)) to.send(CallsWire.btFailed("not_bonded", null));
        else if (radio.hfp(known)) to.send(CallsWire.btConnected());
        else to.send(CallsWire.btFailed("no_hfp", "Paired, but the phone has no hands-free link to the computer now."));
    }

    /** Time passed: the hands-free link may have come up, or the wait may be over. */
    synchronized void tick() {
        if (phase == Phase.WAIT_HFP && radio.hfp(addr)) {
            say(out, CallsWire.btConnected());
            end();
        } else if (phase == Phase.WAIT_HFP && clock.now() >= deadline) {
            fail("no_hfp", "Paired, but the phone did not open its hands-free link.");
        } else if (phase == Phase.PAIRING && clock.now() >= deadline) {
            fail("timeout", null);
        }
    }

    /** The connection the pairing was reported on is gone. */
    synchronized void left(Out gone) {
        if (out == gone) end();
    }

    private void say(Out to, JSONObject msg) {
        to.send(msg);
        Seen s = seen;
        if (s == null) return;
        String state = msg.optString("state");
        s.state(state, state.equals("confirm") ? msg.optString("passkey")
                : state.equals("failed") ? msg.optString("reason") : null);
    }

    private void fail(String reason, String detail) {
        Out to = out;
        end();
        say(to, CallsWire.btFailed(reason, detail));
    }

    private void end() {
        if (phase != Phase.IDLE) radio.done();
        phase = Phase.IDLE;
        out = null;
    }
}
