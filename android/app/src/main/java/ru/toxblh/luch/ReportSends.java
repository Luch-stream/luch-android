// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The reports being sent, by the report's id, and how each ended. The send runs on threads of its own; the form is
 * an activity that may be made again while it is on its way (a turn, a theme change), or left and opened again: one
 * send per report, the progress and the end said to whichever form watches now, and an end nobody heard kept until a
 * form takes it (so it is not sent a second time, and a failure can still be saved or shared). Plain Java.
 */
final class ReportSends {
    /** How a send ended. */
    static final class Outcome {
        /** What came back when the report is in, else null. */
        final ReportUpload.Sent sent;
        /** Why the server did not take it, when it was sent and refused or not reached. */
        final ReportUpload.Failure failure;
        /** The report could not even be made: words for the person. */
        final String error;
        final boolean cancelled;
        /** The report's file, to save or share when it did not go; what the person wrote; whether files went with it. */
        final File zip;
        final String what;
        final boolean withFiles;
        /** Not delivered yet, kept on this device to go by itself (ReportQueue): {@code failure} says why not now. */
        boolean queued;

        private Outcome(ReportUpload.Sent sent, ReportUpload.Failure failure, String error, boolean cancelled, File zip,
                String what, boolean withFiles) {
            this.sent = sent;
            this.failure = failure;
            this.error = error;
            this.cancelled = cancelled;
            this.zip = zip;
            this.what = what;
            this.withFiles = withFiles;
        }

        static Outcome sent(ReportUpload.Sent s) {
            return new Outcome(s, null, null, false, null, "", false);
        }

        static Outcome notSent(ReportUpload.Failure f, File zip, String what, boolean withFiles) {
            return new Outcome(null, f, null, false, zip, what, withFiles);
        }

        static Outcome queued(ReportUpload.Failure f, File zip, String what, boolean withFiles) {
            Outcome o = new Outcome(null, f, null, false, zip, what, withFiles);
            o.queued = true;
            return o;
        }

        static Outcome failed(String error) {
            return new Outcome(null, null, error, false, null, "", false);
        }

        static Outcome cancelled() {
            return new Outcome(null, null, null, true, null, "", false);
        }
    }

    /** A form showing a send: its progress (bytes) and its end, on the sending thread. */
    interface Watcher {
        void progress(long done, long total);

        void done(Outcome o);
    }

    private static final class Flight {
        final List<Watcher> watchers = new ArrayList<>();
        Runnable cancel;
        Outcome outcome;
    }

    private static final Map<String, Flight> FLIGHTS = new HashMap<>();

    private ReportSends() {
    }

    /** True when this report was not being sent (nor its end waiting for a form) and now is. */
    static synchronized boolean begin(String id) {
        if (FLIGHTS.containsKey(id)) return false;
        FLIGHTS.put(id, new Flight());
        return true;
    }

    /** On its way, or ended with nobody to hear it yet. */
    static synchronized boolean flying(String id) {
        return FLIGHTS.containsKey(id);
    }

    /**
     * {@code w} watches this report's send: false when there is none. An end that waited for a form is said to it at
     * once, and taken.
     */
    static boolean watch(String id, Watcher w) {
        Outcome waiting;
        synchronized (ReportSends.class) {
            Flight f = FLIGHTS.get(id);
            if (f == null) return false;
            if (f.outcome == null) {
                f.watchers.add(w);
                return true;
            }
            FLIGHTS.remove(id);
            waiting = f.outcome;
        }
        w.done(waiting);
        return true;
    }

    /** The form is gone: it hears no more. */
    static synchronized void unwatch(String id, Watcher w) {
        Flight f = FLIGHTS.get(id);
        if (f != null) f.watchers.remove(w);
    }

    static synchronized void cancelWith(String id, Runnable cancel) {
        Flight f = FLIGHTS.get(id);
        if (f != null) f.cancel = cancel;
    }

    /** The person cancelled the send on its way. */
    static void cancel(String id) {
        Runnable c;
        synchronized (ReportSends.class) {
            Flight f = FLIGHTS.get(id);
            c = f == null ? null : f.cancel;
        }
        if (c != null) c.run();
    }

    static void progress(String id, long done, long total) {
        for (Watcher w : watchers(id)) w.progress(done, total);
    }

    /** The send is over: the forms watching hear it; with none, it waits for the next form of this report. */
    static void end(String id, Outcome o) {
        List<Watcher> ws;
        synchronized (ReportSends.class) {
            Flight f = FLIGHTS.get(id);
            if (f == null || f.outcome != null) return;
            if (f.watchers.isEmpty()) {
                f.outcome = o;
                return;
            }
            FLIGHTS.remove(id);
            ws = f.watchers;
        }
        for (Watcher w : ws) w.done(o);
    }

    private static synchronized List<Watcher> watchers(String id) {
        Flight f = FLIGHTS.get(id);
        return f == null ? new ArrayList<>() : new ArrayList<>(f.watchers);
    }
}
