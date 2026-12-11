// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * One pull to refresh on the phone's TVs page (luch-parity spec/refresh.json, `run`): every look starts at once, the
 * refresh ends when each that started is done, or after {@link #TIMEOUT_MS}; then the looks still going are stopped and
 * the page is told which finished whole (their stale TVs leave, {@link Recheck}) and what to say (a missing permission,
 * Wi-Fi off). Plain Java: the looks and the clock are given.
 */
final class Refresh {
    static final long TIMEOUT_MS = 10_000;
    /** The source of the Wi-Fi Direct search for Miracast sinks (WfdScout). */
    static final String WFD = "wfd";

    /** How a look started: OK runs and tells {@link Done}; the rest never ran. */
    enum Start { OK, NO_PERMISSION, WIFI_OFF, LOCATION_OFF, UNSUPPORTED }

    interface Done {
        /** {@code whole}: it looked everywhere it should (not cut short), so who did not answer is gone. */
        void done(boolean whole);
    }

    interface Scan {
        String source();

        /** Starts looking; never calls {@code done} unless it returns OK. */
        Start start(Done done);

        /** Stops looking (the refresh ended or the page left); a later done is ignored. */
        void cancel();
    }

    interface Timer {
        /** Runs {@code r} after {@code ms}; the returned runnable takes it back. */
        Runnable after(long ms, Runnable r);
    }

    static final class Result {
        final List<String> finished;
        final List<Start> hints;
        final boolean wfdSearched;

        Result(List<String> finished, List<Start> hints, boolean wfdSearched) {
            this.finished = Collections.unmodifiableList(finished);
            this.hints = Collections.unmodifiableList(hints);
            this.wfdSearched = wfdSearched;
        }
    }

    interface End {
        void ended(Result r);
    }

    /** The phone's looks: Luch's receivers by mDNS, the sweep, TVs without Luch, then Wi-Fi Direct, always. */
    static List<Scan> phone(Scan... looks) {
        return Arrays.asList(looks);
    }

    private final List<Scan> scans;
    private final Timer timer;
    private final End end;
    private final List<Scan> running = new ArrayList<>();
    private final List<String> finished = new ArrayList<>();
    private final List<Start> hints = new ArrayList<>();
    private boolean wfdSearched, over;
    private Runnable timeout;

    Refresh(List<Scan> scans, Timer timer, End end) {
        this.scans = scans;
        this.timer = timer;
        this.end = end;
    }

    void start() {
        synchronized (this) {
            for (Scan s : scans) running.add(s);
        }
        for (Scan s : scans) {
            Start how;
            try {
                how = s.start(whole -> done(s, whole));
            } catch (RuntimeException e) {
                how = Start.UNSUPPORTED;
            }
            synchronized (this) {
                if (how == Start.OK) {
                    if (WFD.equals(s.source())) wfdSearched = true;
                    continue;
                }
                running.remove(s);
                // nothing the person could do about a device without Wi-Fi Direct: not said
                if (how != Start.UNSUPPORTED && !hints.contains(how)) hints.add(how);
            }
        }
        synchronized (this) {
            if (over) return;
            if (running.isEmpty()) {
                finish();
                return;
            }
            timeout = timer.after(TIMEOUT_MS, this::expire);
        }
    }

    /** The page left: the looks stop, nothing is told and nothing leaves the list. */
    void cancel() {
        List<Scan> stop;
        synchronized (this) {
            if (over) return;
            over = true;
            if (timeout != null) timeout.run();
            stop = new ArrayList<>(running);
            running.clear();
        }
        for (Scan s : stop) s.cancel();
    }

    synchronized boolean over() {
        return over;
    }

    private void done(Scan s, boolean whole) {
        synchronized (this) {
            if (over || !running.remove(s)) return;
            if (whole) finished.add(s.source());
            if (!running.isEmpty()) return;
            if (timeout != null) timeout.run();
            finish();
        }
    }

    private void expire() {
        List<Scan> stop;
        synchronized (this) {
            if (over) return;
            stop = new ArrayList<>(running);
            running.clear();
            finish();
        }
        for (Scan s : stop) s.cancel();
    }

    /** Under the lock: ends once, the finished in the order of the looks. */
    private void finish() {
        over = true;
        List<String> ordered = new ArrayList<>();
        for (Scan s : scans) if (finished.contains(s.source()) && !ordered.contains(s.source())) ordered.add(s.source());
        end.ended(new Result(ordered, hints, wfdSearched));
    }
}
