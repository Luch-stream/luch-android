// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The encoders of one show, down its ladder ({@link Sender#ladder}): at the start, the first way an encoder takes;
 * in the middle of the show, when the encoder that worked breaks (its codec dies, the media server restarts), the
 * next rung below it. A rung that broke is not taken again in this session, so the show cannot go round in circles;
 * when none is left it ends, naming each failure. Plain Java, for the tests: the lines for the log are kept for the
 * caller ({@link #drain}), in the words PROTOCOL.md 4 quotes.
 *
 * @param <E> the opened encoder (a MediaCodec with its input surface in the app, a fake in the tests)
 */
final class EncoderLadder<E> {
    /** Opens and starts {@code name} on a plan; throws when it refuses. */
    interface Opener<E> {
        E open(Sender.Plan p, String name) throws Exception;
    }

    /** The encoder a plan would take on this phone, or null for none. */
    interface Namer {
        String of(Sender.Plan p);
    }

    /** An encoder at work: its plan, its name, the encoder. */
    static final class Rung<E> {
        final Sender.Plan plan;
        final String name;
        final E encoder;

        Rung(Sender.Plan plan, String name, E encoder) {
            this.plan = plan;
            this.name = name;
            this.encoder = encoder;
        }
    }

    /** What a show does after its encoder broke: goes on with {@code next} (a new start or only a keyframe), or ends. */
    static final class Step<E> {
        /** Null: nothing is left, the show ends with {@link #words}. */
        final Rung<E> next;
        /** The codec or size changed: the receiver is told with a new start. Else a keyframe is enough. */
        final boolean newStart;
        final String words;
        final String broken;

        Step(Rung<E> next, boolean newStart, String words, String broken) {
            this.next = next;
            this.newStart = newStart;
            this.words = words;
            this.broken = broken;
        }
    }

    private final Namer names;
    private final Opener<E> opener;
    /** Encoders that broke mid-show, by "name mime": never taken again this session. */
    private final Set<String> broken = new HashSet<>();
    /** Every failure of this session, for the words that end it. */
    private final List<String> failures = new ArrayList<>();
    private final List<String> lines = new ArrayList<>();
    private Rung<E> current;

    EncoderLadder(Namer names, Opener<E> opener) {
        this.names = names;
        this.opener = opener;
    }

    Rung<E> current() {
        return current;
    }

    /** The lines for the log since the last call. */
    List<String> drain() {
        List<String> out = new ArrayList<>(lines);
        lines.clear();
        return out;
    }

    /**
     * The first of {@code plans} an encoder takes, without the encoders that broke: at the start of a show, and for a
     * new size (the phone turned). Each refusal goes to the log; when none takes any, the error lists them all.
     */
    Rung<E> start(List<Sender.Plan> plans) throws IOException {
        StringBuilder refused = new StringBuilder();
        Rung<E> r = open(plans, refused);
        if (r == null) throw new IOException("no encoder took any format:" + refused);
        return r;
    }

    /**
     * The encoder at work broke ({@code why}): the next rung of {@code plans} (the show's ladder at its size now)
     * below the broken one's, opened, or the end of the show.
     */
    Step<E> broke(String why, List<Sender.Plan> plans) {
        Rung<E> was = current;
        String key = was.name + " " + was.plan.mime;
        broken.add(key);
        failures.add(was.plan.mime + " " + was.name + ": " + why);
        int last = -1;
        for (int i = 0; i < plans.size(); i++) {
            Sender.Plan p = plans.get(i);
            if (p.mime.equals(was.plan.mime) && was.name.equals(names.of(p))) last = i;
        }
        List<Sender.Plan> below = new ArrayList<>(plans.subList(last + 1, plans.size()));
        String head = "encoder " + was.plan.mime + " " + was.name + " broke mid-show: " + why + "; ";
        int at = lines.size();
        current = null;
        Rung<E> next = open(below, new StringBuilder());
        String brokenWhy = was.name + " broke mid-show";
        if (next == null) {
            lines.add(at, head + "no other encoder");
            return new Step<>(null, false, "no encoder would go on with the picture: " + String.join("; ", failures),
                    brokenWhy);
        }
        lines.add(at, head + "next " + next.plan.mime + " " + next.name);
        boolean newStart = !next.plan.mime.equals(was.plan.mime) || next.plan.w != was.plan.w || next.plan.h != was.plan.h;
        if (!newStart) lines.add(next.plan.mime + " goes on with " + next.name + ": no new start, a keyframe first");
        return new Step<>(next, newStart, null, brokenWhy);
    }

    /** Why a step's new start is sent, for {@link #againLine}. */
    String brokeWhy(Step<E> s) {
        return s.broken;
    }

    /** The sender's line for every later start of a session: {@code why} is "... broke mid-show" or "new size". */
    static String againLine(Sender.Plan p, String why) {
        return "start again with " + p.mime + " " + p.w + "x" + p.h + ": " + why;
    }

    /**
     * The test switch of a debug build ({@code adb shell setprop debug.luch.encoder fail-after:300}): the encoder
     * breaks after that many frames, each rung of the show in turn. -1 when not asked.
     */
    static int failAfter(String prop) {
        if (prop == null || !prop.startsWith("fail-after:")) return -1;
        try {
            return Integer.parseInt(prop.substring("fail-after:".length()).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private Rung<E> open(List<Sender.Plan> plans, StringBuilder refused) {
        Set<String> tried = new HashSet<>();
        // A refusal is said once the next way is known: "...; next <codec> <encoder>".
        String pending = null;
        for (Sender.Plan p : plans) {
            String name = names.of(p);
            // a phone with no hardware H.264 has already tried its software one
            if (name == null || broken.contains(name + " " + p.mime)
                    || !tried.add(name + " " + p.mime + " " + p.w + "x" + p.h + " " + p.extras + " " + p.color)) {
                continue;
            }
            if (pending != null) lines.add(pending + "next " + p.mime + " " + name);
            pending = null;
            try {
                E e = opener.open(p, name);
                current = new Rung<>(p, name, e);
                return current;
            } catch (Exception failed) {
                refused.append("\n  ").append(p).append(" on ").append(name).append(": ").append(failed);
                failures.add(p.mime + " " + name + " refused at start: " + failed);
                pending = "encoder " + p.mime + " " + name + " refused at start: " + failed + "; ";
            }
        }
        if (pending != null) lines.add(pending + "no other encoder");
        return null;
    }
}
