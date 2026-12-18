// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * Setting calls up for one computer, on the phone (PROTOCOL.md 4r, "Three settings, and setting up"): the same
 * steps as on the computer. "Take calls on &lt;computer&gt;?": yes is {@code voice}, then the Bluetooth pairing over
 * Luch and its check; no leads to "Show a notification about calls there?": yes is {@code notify}, no is
 * {@code off}. Before any permission is asked for, one screen says why, which computer gets what, and that it goes
 * only over the encrypted link ({@link Step#WHY}). Plain logic: the page shows {@link #step} and feeds what happens.
 */
final class CallsFlow {
    enum Step {
        /** "Take calls on this computer?" */
        TAKE,
        /** "Show a notification about calls there?" */
        NOTIFY,
        /** What will be shared with that computer and which permissions follow: agree, or back. */
        WHY,
        /** Android asks for the permissions. */
        PERMISSIONS,
        /** {@code voice} is set; the computer is asked to begin the Bluetooth pairing. */
        CONNECTING,
        /** The bond is being made: the system's dialog is up on the phone. */
        PAIRING,
        /** The pairing shows six digits: the same must be on the computer. */
        CONFIRM,
        /** Bonded; waiting for the hands-free link. */
        CHECKING,
        DONE
    }

    /** What the flow needs of the phone. */
    interface Host {
        /** READ_PHONE_STATE: without it no setting but off can be. */
        boolean seesCalls();

        /** Bluetooth may be used (Nearby devices on Android 12+). */
        boolean bluetooth();

        /** Asks for what {@code mode} needs and is not granted; {@link #permissions} follows. */
        void ask(String mode);

        void set(String mode);

        /** Asks the computer to begin the pairing; false while no connection of it is up. */
        boolean begin();
    }

    /** How long the computer may take to connect and begin the pairing after it was told. */
    static final long CONNECT_MS = 30_000;

    private final Host host;
    private final CallTracker.Clock clock;
    private Step step = Step.TAKE;
    private String want = CallsConsent.OFF, mode = CallsConsent.OFF, passkey, failure;
    private boolean begun, voiceOk;
    private long deadline;

    CallsFlow(Host host, CallTracker.Clock clock) {
        this.host = host;
        this.clock = clock;
    }

    Step step() {
        return step;
    }

    /** What is being set up while the flow runs (WHY, PERMISSIONS): notify or voice. */
    String want() {
        return want;
    }

    /** At DONE: the setting the computer has now. */
    String mode() {
        return mode;
    }

    /** At DONE in {@code voice}: the voice over Bluetooth was seen to work from the phone's side. */
    boolean voiceOk() {
        return voiceOk;
    }

    /**
     * At DONE: why the result is less than was asked for, or null. {@code no_permission} with mode off: the phone
     * may not see its calls. In voice: a reason of calls_bt's {@code failed}, or {@code no_computer} when the
     * computer did not begin the pairing in time. The setting stays; Bluetooth can be paired again from the page.
     */
    String failure() {
        return failure;
    }

    /** CONFIRM: the six digits. */
    String passkey() {
        return passkey;
    }

    void yes() {
        if (step == Step.TAKE) why(CallsConsent.VOICE);
        else if (step == Step.NOTIFY) why(CallsConsent.NOTIFY);
    }

    void no() {
        if (step == Step.TAKE) {
            step = Step.NOTIFY;
        } else if (step == Step.NOTIFY) {
            host.set(CallsConsent.OFF);
            done(CallsConsent.OFF, null);
        } else if (step == Step.WHY) {
            // Not agreed to: the smaller question for voice, nothing for notify.
            if (CallsConsent.VOICE.equals(want)) {
                step = Step.NOTIFY;
            } else {
                host.set(CallsConsent.OFF);
                done(CallsConsent.OFF, null);
            }
        }
    }

    private void why(String mode) {
        want = mode;
        step = Step.WHY;
    }

    /** WHY was read and agreed to. */
    void agreed() {
        if (step != Step.WHY) return;
        boolean enough = host.seesCalls() && (CallsConsent.NOTIFY.equals(want) || host.bluetooth());
        if (enough) {
            proceed();
        } else {
            step = Step.PERMISSIONS;
            host.ask(want);
        }
    }

    /** Android's permission dialogs were answered, whichever way. */
    void permissions() {
        if (step != Step.PERMISSIONS) return;
        if (!host.seesCalls()) done(CallsConsent.OFF, "no_permission");
        else proceed();
    }

    private void proceed() {
        host.set(want);
        if (CallsConsent.NOTIFY.equals(want)) {
            done(CallsConsent.NOTIFY, null);
        } else if (!host.bluetooth()) {
            // The card and the buttons work; the voice needs the pairing, which needs Nearby devices.
            done(CallsConsent.VOICE, "no_permission");
        } else {
            step = Step.CONNECTING;
            deadline = clock.now() + CONNECT_MS;
            begun = host.begin();
        }
    }

    /** The page's "Pair Bluetooth again", for a computer already in {@code voice}. */
    void pairAgain() {
        want = CallsConsent.VOICE;
        mode = CallsConsent.VOICE;
        failure = null;
        voiceOk = false;
        if (!host.bluetooth()) {
            step = Step.PERMISSIONS;
            host.ask(CallsConsent.VOICE);
            return;
        }
        step = Step.CONNECTING;
        deadline = clock.now() + CONNECT_MS;
        begun = host.begin();
    }

    /** About once a second while not DONE. */
    void tick() {
        if (step != Step.CONNECTING) return;
        if (!begun) begun = host.begin();
        if (clock.now() >= deadline) done(CallsConsent.VOICE, "no_computer");
    }

    /** What the phone said to the computer about the pairing (calls_bt's state, with its reason or passkey). */
    void bt(String state, String detail) {
        if (step != Step.CONNECTING && step != Step.PAIRING && step != Step.CONFIRM && step != Step.CHECKING) return;
        if ("pairing".equals(state)) {
            step = Step.PAIRING;
        } else if ("confirm".equals(state)) {
            passkey = detail;
            step = Step.CONFIRM;
        } else if ("bonded".equals(state)) {
            step = Step.CHECKING;
        } else if ("connected".equals(state)) {
            voiceOk = true;
            done(CallsConsent.VOICE, null);
        } else if ("failed".equals(state)) {
            done(CallsConsent.VOICE, detail == null ? "refused" : detail);
        }
    }

    private void done(String mode, String failure) {
        this.mode = mode;
        this.failure = failure;
        step = Step.DONE;
    }
}
