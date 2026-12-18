// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.Set;

/**
 * What the phone does to its calls for a computer (PROTOCOL.md 4r, call_cmd): {@link TelecomActions} with Android's
 * public API, a fake in the JVM tests. Each returns null when the phone took it, else the error's code
 * ({@code no_permission}, {@code failed}, {@code cannot}).
 */
interface CallActions {
    /** The {@code do}s that work now, with this Android version and the permissions held: {@code welcome.calls.can}. */
    Set<String> can();

    String answer();

    /** Declines the ringing call. */
    String decline();

    /** Ends the call that is up (Android ends the foreground one; there is no public way to name another). */
    String hangup();

    String dial(String number);

    String mute(boolean on);
}
