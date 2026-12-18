// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * EXPERIMENTAL. Setting up a call's voice through Luch (PROTOCOL.md 4r, call_voice): Android hands a call's sound
 * only to the shell uid, which an app reaches through Shizuku. The steps the person walks, each said plainly: agree,
 * install Shizuku, start it, allow Luch in it; then Luch tests by itself, as the shell, whether this firmware lets
 * a call's sound be taken, and only a passed test makes {@code welcome.calls.voice} list {@code luch}. Plain logic
 * over a {@link Shell} (Shizuku's in {@code ShizukuShell}, a fake in the JVM tests).
 */
final class ShellSteps {
    enum Step {
        /** Not asked for yet: "possible, needs Shizuku". */
        OFFER,
        /** Android is too old for it: nothing to set up. */
        OLD_ANDROID,
        /** Shizuku is not installed: a link to get it. */
        INSTALL,
        /** Installed, not running: a link to open it; it is started there (wireless debugging, or a computer). */
        START,
        /** Running: Luch asks for its permission. */
        PERMIT,
        /** The permission was refused in Shizuku. */
        DENIED,
        TESTING,
        PASSED,
        /** The test ran and this firmware does not hand out a call's sound: {@link #detail} says what it found. */
        FAILED
    }

    /** What the shell found. */
    static final class Report {
        /** The uid the test ran as: 2000 the shell, 0 root. */
        final int uid;
        /** The shell holds CALL_AUDIO_INTERCEPTION. */
        final boolean permission;
        /** AudioManager.isPstnCallAudioInterceptable(): the audio HAL has the call's two directions. */
        final boolean interceptable;
        /** Something went wrong while asking: its words. */
        final String error;

        Report(int uid, boolean permission, boolean interceptable, String error) {
            this.uid = uid;
            this.permission = permission;
            this.interceptable = interceptable;
            this.error = error;
        }

        boolean passed() {
            return error == null && permission && interceptable;
        }

        /** As the shell service says it: {@code uid=2000;permission=true;interceptable=false;error=...}. */
        static Report parse(String line) {
            int uid = -1;
            boolean permission = false, interceptable = false;
            String error = line == null ? "the shell did not answer" : null;
            for (String part : line == null ? new String[0] : line.split(";", 4)) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                String k = part.substring(0, eq), v = part.substring(eq + 1);
                try {
                    if (k.equals("uid")) uid = Integer.parseInt(v);
                } catch (NumberFormatException e) {
                    uid = -1;
                }
                if (k.equals("permission")) permission = v.equals("true");
                if (k.equals("interceptable")) interceptable = v.equals("true");
                if (k.equals("error") && !v.isEmpty()) error = v;
            }
            if (error == null && uid < 0) error = "the shell's answer was not understood";
            return new Report(uid, permission, interceptable, error);
        }

        String line() {
            return "uid=" + uid + ";permission=" + permission + ";interceptable=" + interceptable
                    + ";error=" + (error == null ? "" : error);
        }
    }

    interface Shell {
        int sdk();

        boolean installed();

        boolean running();

        boolean granted();

        /** Asks Shizuku for its permission; {@link #permission} follows. */
        void request();

        /** Runs the test as the shell; {@link #tested} follows, on any thread. */
        void test();
    }

    /** CALL_AUDIO_INTERCEPTION and the two call audio objects exist from Android 13. */
    static final int MIN_SDK = 33;

    private final Shell shell;
    private boolean agreed;
    private Step step = Step.OFFER;
    private Report report;

    ShellSteps(Shell shell, boolean agreed, boolean passedBefore) {
        this.shell = shell;
        this.agreed = agreed;
        look(passedBefore);
    }

    synchronized Step step() {
        return step;
    }

    /** FAILED and PASSED: what the test found. */
    synchronized Report report() {
        return report;
    }

    /** Whether a call's voice can go through Luch now: tested, and the shell is still there. */
    synchronized boolean works() {
        return step == Step.PASSED;
    }

    /** The person wants it. */
    synchronized void agree() {
        agreed = true;
        look(false);
        act();
    }

    /** The person turned it off: nothing is asked of the shell any more. */
    synchronized void decline() {
        agreed = false;
        report = null;
        step = Step.OFFER;
    }

    /** The page is shown again, or Shizuku came or went: what is true now. */
    synchronized void refresh() {
        if (step == Step.TESTING) return;
        boolean passed = step == Step.PASSED;
        Step before = step;
        look(passed);
        // Not again by itself: "Try again" does.
        if (before == Step.FAILED && step == Step.TESTING) step = before;
        if (before == Step.DENIED && step == Step.PERMIT) step = before;
        act();
    }

    /** FAILED or DENIED: once more. */
    synchronized void again() {
        if (step != Step.FAILED && step != Step.DENIED) return;
        report = null;
        look(false);
        act();
    }

    /** Where things stand; {@code passed}: the test passed before and need not run again while the shell is there. */
    private void look(boolean passed) {
        if (!agreed) step = Step.OFFER;
        else if (shell.sdk() < MIN_SDK) step = Step.OLD_ANDROID;
        else if (!shell.installed()) step = Step.INSTALL;
        else if (!shell.running()) step = Step.START;
        else if (!shell.granted()) step = Step.PERMIT;
        else step = passed ? Step.PASSED : Step.TESTING;
    }

    private boolean asked, testing;

    /** Everything that needs no person is done at once. */
    private void act() {
        if (step == Step.PERMIT && !asked) {
            asked = true;
            shell.request();
        } else if (step == Step.TESTING && !testing) {
            testing = true;
            shell.test();
        }
        if (step != Step.PERMIT) asked = false;
    }

    /** Shizuku's answer to the permission request. */
    synchronized void permission(boolean granted) {
        if (step != Step.PERMIT) return;
        asked = false;
        if (!granted) {
            step = Step.DENIED;
            return;
        }
        look(false);
        act();
    }

    /** The shell's test ended. */
    synchronized void tested(Report r) {
        testing = false;
        if (step != Step.TESTING) return;
        report = r;
        step = r.passed() ? Step.PASSED : Step.FAILED;
    }
}
