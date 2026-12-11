// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * One ask for a pairing code (PairCode's window answers it): its own answer and words. Once over (answered, given up,
 * its time up, or the TV took its code away), a code typed into it goes nowhere: never to the TV as a wrong try, never
 * as a password (LUCH-6K). Plain Java.
 */
final class CodeAsk {
    private final LinkedBlockingQueue<String> answer = new LinkedBlockingQueue<>();
    final String tv;
    /** An AirPlay TV's code (4 to 8 digits, AirPlayCodes) or password rather than a Luch receiver's six digits. */
    final boolean airPlay, password;
    final Integer hint;
    final String why;
    private volatile boolean over;

    CodeAsk(String tv, boolean airPlay, boolean password, Integer hint, String why) {
        this.tv = tv;
        this.airPlay = airPlay;
        this.password = password;
        this.hint = hint;
        this.why = why;
    }

    /** What would go to the TV for {@code typed}: the cleaned code, the password as typed, or null (not yet). */
    String taken(String typed) {
        if (password) return typed.isEmpty() ? null : typed;
        return airPlay ? AirPlayCodes.clean(typed) : Pairing.cleanCode(typed);
    }

    /**
     * The person typed {@code typed} (null: Cancel): whether it goes on to the TV. Nothing goes once the ask is over,
     * nor what cannot be the code; a Cancel ends the ask.
     */
    boolean answer(String typed) {
        if (over) return false;
        String c = typed == null ? null : taken(typed);
        answer.offer(c == null ? "" : c);
        return c != null;
    }

    /** What was typed (cleaned) within {@code seconds}, null when the person gave up or let it be. Ends the ask. */
    String await(long seconds) throws InterruptedException {
        try {
            String code = answer.poll(seconds, TimeUnit.SECONDS);
            return code == null || code.isEmpty() ? null : code;
        } finally {
            over = true;
        }
    }

    boolean over() {
        return over;
    }
}
