// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.EOFException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;

/**
 * One move of this phone's show to another TV as it happens (PROTOCOL.md 4p): {@link Handover}'s order run against
 * what the new TV says. The new TV first; once it plays (or holds the video paused; a mirror: its first picture) the
 * old one is stopped and the person reads "Moved to"; a refusal, a lost connection or 30 s from when the new TV took
 * the request without playing stops the new one and leaves the old one as it was. A request the new TV refused outright
 * (never took) says the words without telling it to stop: the stop would end whatever it shows for someone else. The
 * tracks follow once, on the new TV's first {@code media_state} that lists some. Plain Java: CastService runs a
 * video's move with {@link #media}, Sender a mirror's with the events.
 */
final class ShowMove {
    /** What the move does to the shows and says to the person; each from the thread that told the move. */
    interface Actions {
        /** The old TV gets {@code stop}; its show ends without words of its own. */
        void stopOld();

        /** The new TV gets {@code stop}; its show ends without words of its own. */
        void stopNew();

        void say(String text);
    }

    /** What the new TV said while the move ran: the show to it keeps its state from these. */
    interface Heard {
        void heard(JSONObject m);
    }

    private final Handover handover;
    private final Actions actions;
    /** How long the new TV has, from when it took the request; {@link Handover#TIMEOUT_MS}, less in tests. */
    final long timeoutMs;
    private long readyAt = -1;
    private boolean tracksAsked, failed, cancelled;

    ShowMove(String from, String to, Actions actions) {
        this(from, to, actions, Handover.TIMEOUT_MS);
    }

    ShowMove(String from, String to, Actions actions, long timeoutMs) {
        this.handover = new Handover(from, to);
        this.actions = actions;
        this.timeoutMs = timeoutMs;
        handover.start();
    }

    private static long clock() {
        return System.nanoTime() / 1_000_000;
    }

    private void apply(List<String> did) {
        synchronized (this) {
            if (cancelled) return;
        }
        for (String d : did) {
            if (Handover.STOP_OLD.equals(d)) {
                actions.stopOld();
            } else if (Handover.STOP_NEW.equals(d)) {
                boolean took;
                synchronized (this) {
                    failed = true;
                    took = readyAt >= 0;
                }
                // a TV that never took the request is not ours to stop (4p)
                if (took) actions.stopNew();
            } else if (d.startsWith(Handover.SAY)) {
                actions.say(d.substring(Handover.SAY.length()));
            }
        }
    }

    /** The new TV took the request ({@code media_ready}, the welcome after {@code start}): its 30 s begin. */
    synchronized void ready() {
        if (readyAt < 0) readyAt = clock();
    }

    /** The media sent again converted (4b): its 30 s count from now. */
    synchronized void sentAgain() {
        readyAt = clock();
    }

    /** Whether the new TV took the request ({@link #ready}): only then is it told to stop when the move fails. */
    synchronized boolean requestTaken() {
        return readyAt >= 0;
    }

    /**
     * A mirror's start the new TV accepted: the request is taken (from now on the TV is told to stop if the move
     * fails), then {@code handOver} runs (the old session's end, its capture handed here) and its result returned.
     */
    <T> T accepted(java.util.concurrent.Callable<T> handOver) throws Exception {
        ready();
        return handOver.call();
    }

    /**
     * Whether a session's goodbye tells its TV {@code stop}: always for a show started there, for one moved there only
     * once the TV took the request (a start it refused outright leaves what it shows for someone else).
     */
    static boolean stopOnEnd(ShowMove move) {
        return move == null || move.requestTaken();
    }

    /** Whether the person's Stop tells this session's TV {@code stop}: it shows the show, or took the move's request. */
    static boolean stopOnStop(boolean showing, ShowMove move) {
        return showing || move != null && move.requestTaken();
    }

    /** What is left of the new TV's time, ms; {@link Long#MAX_VALUE} before it took the request. */
    synchronized long remainingMs() {
        return readyAt < 0 ? Long.MAX_VALUE : Math.max(0, timeoutMs - (clock() - readyAt));
    }

    /** The new TV plays (a mirror's first picture is shown). */
    void playing() {
        apply(handover.newState("playing", null));
    }

    /** The new TV refused ({@code detail}: its words, null when it said none) or could not be reached. */
    void failed(String detail) {
        apply(handover.failed(detail));
    }

    /** The new TV did not play within its time. */
    void timeout() {
        apply(handover.timeout());
    }

    /** The old show ended or was stopped meanwhile. */
    void oldGone() {
        apply(handover.oldGone());
    }

    /** Over: taken, given up, or cancelled. */
    synchronized boolean over() {
        return cancelled || handover.over();
    }

    /**
     * The person ended the show (Stop) while it moved: the move ends with nothing more done and nothing said; the
     * shows are ended by the Stop itself.
     */
    synchronized void cancel() {
        if (!handover.over()) cancelled = true;
    }

    /** The move is over and the new TV has the show. */
    synchronized boolean taken() {
        return !cancelled && handover.over() && !failed;
    }

    /**
     * A {@code media_state} of the new TV: the {@code media_cmd}s that give it {@code plan}'s tracks, the first time
     * it lists any (the person's own choice there stays after), then the state itself for the move.
     */
    List<JSONObject> state(JSONObject m, Handover.Plan plan) throws JSONException {
        List<JSONObject> cmds = new java.util.ArrayList<>();
        synchronized (this) {
            if (!tracksAsked && listsTracks(m)) {
                tracksAsked = true;
                cmds = Handover.tracks(plan, m);
            }
        }
        // a state the link assumed (a DLNA or AirPlay TV told Play, not heard yet) is not the TV playing
        if (m.optBoolean("assumed")) return cmds;
        String detail = m.optString("detail", null);
        apply(handover.newState(m.optString("state"), detail));
        return cmds;
    }

    private static boolean listsTracks(JSONObject m) {
        JSONObject t = m.optJSONObject("tracks");
        if (t == null) return false;
        JSONArray a = t.optJSONArray("audio"), s = t.optJSONArray("sub");
        return (a != null && a.length() > 0) || (s != null && s.length() > 0);
    }

    /**
     * A video's move over {@code link}, a TV that said its welcome: sends {@code media} (its start, rate and paused
     * those of {@code plan}) and waits for it to play. The new TV's last {@code media_state} once it has the show; null
     * when the move failed (the words said; the new TV told to stop once it had taken the request). Whatever else the TV said goes to {@code heard}.
     * A {@code cannot_decode} is not yet a refusal (4b): {@code retry} sends it once more converted, and only that
     * one's failure ends the move. Tracks the new TV lists only after it plays are asked by the show's own reading of
     * its states ({@link #state}, once).
     */
    JSONObject media(TvLink link, JSONObject media, Handover.Plan plan, Heard heard, Link.Ui ui) {
        return media(link, media, plan, heard, ui, null);
    }

    /** The same media converted after the new TV's {@code cannot_decode} (4b); null when it cannot be. */
    interface Retry {
        /** {@code sent} converted to fit {@code codec}, from {@code pos} s (below 0: its own start). */
        JSONObject converted(JSONObject sent, String codec, double pos);
    }

    JSONObject media(TvLink link, JSONObject media, Handover.Plan plan, Heard heard, Link.Ui ui, Retry retry) {
        JSONObject sent = media;
        boolean retried = false;
        try {
            while (true) {
                try {
                    link.request(sent, "media_ready", ui);
                    break;
                } catch (Link.Failure f) {
                    String codec = f.cannotDecode();
                    JSONObject again = codec != null && retry != null && !retried ? retry.converted(sent, codec, -1) : null;
                    if (again == null) throw f;
                    retried = true;
                    sent = again;
                }
            }
        } catch (Link.Failure f) {
            failed(f.detail);
            return null;
        } catch (Link.Refused r) {
            failed(r.getMessage());
            return null;
        } catch (IOException | JSONException e) {
            failed(null);
            return null;
        }
        ready();
        while (!over()) {
            JSONObject m;
            try {
                long left = remainingMs();
                if (left <= 0) {
                    timeout();
                    break;
                }
                m = link.next(left);
            } catch (SocketTimeoutException quiet) {
                continue;   // the time left is checked again
            } catch (EOFException gone) {
                failed(null);
                break;
            } catch (IOException e) {
                failed(null);
                break;
            }
            String t = m.optString("t");
            if ("media_state".equals(t)) {
                if (!retried && retry != null && "error".equals(m.optString("state"))
                        && "cannot_decode".equals(m.optString("why"))) {
                    double at = m.optDouble("pos", -1);
                    JSONObject again = retry.converted(sent, Convert.failedCodec(m), at > 0 ? at : -1);
                    if (again != null) {
                        retried = true;
                        sent = again;
                        try {
                            link.send(again);
                            sentAgain();
                        } catch (IOException e) {
                            failed(null);
                        }
                        continue;
                    }
                }
                if (heard != null) heard.heard(m);
                try {
                    for (JSONObject c : state(m, plan)) link.send(c);
                } catch (IOException | JSONException e) {
                    failed(null);
                }
                if (taken()) return m;
            } else if ("error".equals(t) && ("media".equals(m.optString("for")) || m.optString("for").isEmpty())) {
                String d = m.optString("detail");
                failed(d.isEmpty() ? null : d);
            } else if ("stop".equals(t)) {
                failed(null);
            } else if (heard != null) {
                heard.heard(m);
            }
        }
        return null;
    }
}
