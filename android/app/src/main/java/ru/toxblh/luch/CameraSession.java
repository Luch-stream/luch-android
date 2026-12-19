// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONObject;

import java.net.InetAddress;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * This phone's camera and microphone given to a paired computer (PROTOCOL.md 4q): what each of its messages does, who
 * is asked, what is answered. One computer at a time. The camera, the microphone, the question and the settings are
 * behind {@link Host} and {@link CameraConsent}, so this is plain Java: the JVM test plays the computer against it
 * with protocol/examples, and reads the media a fake camera sends through {@link CameraOut}.
 */
final class CameraSession {
    /** The phone's side: its lenses and encoders, the question to its person, the camera itself. */
    interface Host {
        List<CameraWire.Lens> lenses();

        /** The video MIME types with a hardware encoder. */
        Set<String> encodable();

        boolean microphone();

        /** An Opus encoder (Android 10+). */
        boolean opus();

        /** Luch may use the camera ({@code video}) and the microphone ({@code audio}) already. */
        boolean permitted(boolean video, boolean audio);

        /**
         * Asks the person; one of {@code answer}'s methods is called once, none after {@link #withdraw}.
         * {@code tapOnly}: the computer may start at once, but the system wants the person's tap first.
         */
        void ask(String computer, boolean video, boolean audio, boolean tapOnly, Answer answer);

        void withdraw();

        /** Opens what {@code plan} says and sends it; {@code events} hears how it went, from any thread. */
        void open(Plan plan, Events events);

        /** Another lens, size, rate, torch or zoom for the camera that is open: {@code events.on} again. */
        void change(Plan plan);

        void keyframe();

        void close();
    }

    interface Answer {
        void allow(boolean always);

        void deny();

        void dismissed();

        void timeout();

        /** Allowed, but the person did not give Luch the camera or the microphone. */
        void noPermission();
    }

    interface Events {
        /** Sending: the picture as it is sent (null: none) and the sound's format (null: none). */
        void on(CameraWire.Video video, String audioCodec);

        /** Nothing is sent: {@code reason} as camera_state's; "background" when the system refused the start. */
        void failed(String reason, String detail);
    }

    /** What is opened for one camera_start. */
    static final class Plan implements Cloneable {
        String computer;
        /** Null: the microphone alone. */
        CameraWire.Lens lens;
        int width, height, fps;
        String videoMime;
        boolean torch;
        float zoom = 1f;
        /** Null: the camera alone. */
        String audioCodec;
        InetAddress local, peer;
        int videoPort, audioPort;
        byte[] key;

        Plan copy() {
            try {
                return (Plan) clone();
            } catch (CloneNotSupportedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private enum Step { ASKING, OPENING, ON }

    private static final class Run {
        MirrorSession.Control control;
        String fp, name;
        Plan plan;
        Step step;
        boolean video, audio, remembered, tapAsked;
        CameraWire.Video sent;
    }

    private final Host host;
    private final CameraConsent consent;
    private Run active;
    /** Connections whose camera_start had a yes: a later one on them is not asked about again. */
    private final Set<MirrorSession.Control> allowed = Collections.newSetFromMap(new WeakHashMap<>());

    CameraSession(Host host, CameraConsent consent) {
        this.host = host;
        this.consent = consent;
    }

    /** Whether a computer has the camera or the microphone now, and its name. */
    synchronized String usedBy() {
        return active != null && active.step == Step.ON ? active.name : null;
    }

    /** What runs now for the phone's own screen: the plan as sent (a copy), or null when nothing is on. */
    synchronized Plan current() {
        return active != null && active.step == Step.ON ? active.plan.copy() : null;
    }

    /**
     * A change made on the phone (its preview's buttons): as a camera_set from the computer, which hears the
     * camera_state that follows.
     */
    synchronized void setHere(JSONObject change) {
        if (active != null && active.step == Step.ON) set(active.control, change);
    }

    /** camera_start from the computer on {@code control}, paired under {@code fp}, between these two addresses. */
    synchronized void start(MirrorSession.Control control, String fp, String name, JSONObject msg, InetAddress local,
            InetAddress peer) {
        if (!consent.offered()) {
            control.send(CameraWire.off("never", "the camera for computers is turned off on the phone"));
            return;
        }
        CameraWire.Ask ask;
        try {
            ask = CameraWire.parse(msg);
        } catch (CameraWire.Refused r) {
            control.send(CameraWire.off(r.reason, r.getMessage()));
            return;
        }
        if (active != null && active.control != control) {
            control.send(CameraWire.off("busy", active.step == Step.ASKING ? "another computer is being asked about"
                    : active.name + " is using the camera"));
            return;
        }
        CameraConsent.Rule rule = consent.rule(fp);
        if (rule == CameraConsent.Rule.NEVER) {
            control.send(CameraWire.off("never", null));
            return;
        }
        Run run = new Run();
        run.control = control;
        run.fp = fp;
        run.name = name;
        run.video = ask.video;
        run.audio = ask.audio;
        try {
            run.plan = plan(ask, fp, name, local, peer);
            run.video = ask.video;
        } catch (CameraWire.Refused r) {
            // what runs for this computer goes on: a start that cannot be taken changes nothing
            control.send(CameraWire.off(r.reason, r.getMessage()));
            return;
        }
        if (active != null) {
            // the same computer asks anew (the microphone too, or no longer the picture): the first one ends
            host.withdraw();
            host.close();
        }
        active = run;
        boolean yes = allowed.contains(control);
        if ((yes || rule == CameraConsent.Rule.START) && host.permitted(ask.video, ask.audio)) {
            run.remembered = !yes;
            open(run);
        } else {
            run.step = Step.ASKING;
            control.send(CameraWire.asking());
            // one who already said yes (or said to start at once) is asked only for the system's permission
            host.ask(name, ask.video, ask.audio, yes || rule == CameraConsent.Rule.START, answer(run));
        }
    }

    private Plan plan(CameraWire.Ask ask, String fp, String name, InetAddress local, InetAddress peer)
            throws CameraWire.Refused {
        Plan p = new Plan();
        p.computer = name;
        p.local = local;
        p.peer = peer;
        p.key = ask.key;
        if (ask.video && consent.micOnly()) {
            // the phone's person gives the microphone alone: a computer that wants it too gets it, the picture none
            if (!ask.audio) throw new CameraWire.Refused("no_camera", "the phone gives only its microphone");
            ask.video = false;
        }
        if (ask.video) {
            p.lens = CameraWire.pickLens(ask.lens, host.lenses(), lastLens(fp));
            if (p.lens == null || p.lens.sizes.isEmpty()) {
                throw new CameraWire.Refused("no_camera", ask.lens == null ? null : "no camera \"" + ask.lens + "\"");
            }
            p.videoMime = CameraWire.pickVideo(ask.videoCodecs, host.encodable());
            if (p.videoMime == null) {
                throw new CameraWire.Refused("failed", "no hardware encoder for " + ask.videoCodecs);
            }
            size(p, ask.width, ask.height, ask.fps);
            p.videoPort = ask.videoPort;
        }
        if (ask.audio) {
            if (!host.microphone()) throw new CameraWire.Refused("no_microphone", null);
            p.audioCodec = CameraWire.pickSound(ask.audioCodecs, host.opus());
            if (p.audioCodec == null) throw new CameraWire.Refused("failed", "no sound format of " + ask.audioCodecs);
            p.audioPort = ask.audioPort;
        }
        return p;
    }

    /** The lens this computer used last; else the first one facing as the person chose; else the phone's own pick. */
    private String lastLens(String fp) {
        String last = consent.lens(fp);
        if (last != null) return last;
        String facing = consent.facing();
        if (facing.isEmpty()) return null;
        for (CameraWire.Lens l : host.lenses()) if (facing.equals(l.facing)) return l.id;
        return null;
    }

    /** The size and rate asked for, held to the person's caps, of what the lens makes. */
    private void size(Plan p, int w, int h, int fps) {
        int[] c = consent.cap(w, h, fps);
        w = c[0];
        h = c[1];
        fps = c[2];
        int[] s = CameraWire.fitSize(w, h, p.lens.sizes);
        p.width = s[0];
        p.height = s[1];
        p.fps = CameraWire.fitFps(fps, p.lens.fps);
    }

    private void open(Run run) {
        run.step = Step.OPENING;
        host.open(run.plan, events(run));
    }

    private Answer answer(Run run) {
        return new Answer() {
            @Override
            public void allow(boolean always) {
                synchronized (CameraSession.this) {
                    if (active != run || run.step != Step.ASKING) return;
                    if (always) consent.setRule(run.fp, CameraConsent.Rule.START);
                    allowed.add(run.control);
                    open(run);
                }
            }

            @Override
            public void deny() {
                end(run, "denied", null);
            }

            @Override
            public void dismissed() {
                end(run, "dismissed", null);
            }

            @Override
            public void timeout() {
                end(run, run.tapAsked ? "background" : "timeout", run.tapAsked
                        ? "Android did not let Luch open the camera from the background: open Luch on the phone" : null);
            }

            @Override
            public void noPermission() {
                end(run, "no_permission", "Luch may not use the camera or the microphone on the phone");
            }
        };
    }

    private Events events(Run run) {
        return new Events() {
            @Override
            public void on(CameraWire.Video video, String audioCodec) {
                synchronized (CameraSession.this) {
                    if (active != run) return;
                    run.step = Step.ON;
                    run.sent = video;
                    if (video != null) consent.setLens(run.fp, video.lens);
                    run.control.send(CameraWire.on(video, audioCodec, run.remembered));
                    run.remembered = false;
                }
            }

            @Override
            public void failed(String reason, String detail) {
                synchronized (CameraSession.this) {
                    if (active != run) return;
                    if ("background".equals(reason) && !run.tapAsked && run.step == Step.OPENING) {
                        // the system wants its person: a tap on the notification starts it (PROTOCOL.md 4q, Android)
                        run.tapAsked = true;
                        run.step = Step.ASKING;
                        host.close();
                        run.control.send(CameraWire.asking());
                        host.ask(run.name, run.video, run.audio, true, answer(run));
                        return;
                    }
                }
                end(run, reason, detail);
            }
        };
    }

    private synchronized void end(Run run, String reason, String detail) {
        if (active != run) return;
        active = null;
        host.withdraw();
        host.close();
        run.control.send(CameraWire.off(reason, detail));
    }

    /** camera_set: any of lens, torch, zoom, size and rate; the camera_state that answers says what is in use. */
    synchronized void set(MirrorSession.Control control, JSONObject msg) {
        Run run = active;
        if (run == null || run.control != control) {
            control.send(CameraWire.off("stopped", null));
            return;
        }
        if (run.step != Step.ON || run.plan.lens == null) return;   // its camera_state is still to come
        Plan p = run.plan.copy();
        String lens = msg.optString("lens", "");
        if (!lens.isEmpty()) {
            CameraWire.Lens l = CameraWire.pickLens(lens, host.lenses(), p.lens.id);
            if (l != null && !l.sizes.isEmpty() && !l.id.equals(p.lens.id)) {
                p.lens = l;
                p.torch = false;
                p.zoom = 1f;
                size(p, p.width, p.height, p.fps);
            }
        }
        int w = msg.optInt("width"), h = msg.optInt("height"), fps = msg.optInt("fps");
        if (w >= 16 && h >= 16) size(p, Math.max(w, h), Math.min(w, h), fps >= 1 ? fps : p.fps);
        else if (fps >= 1) size(p, p.width, p.height, fps);
        if (msg.has("torch")) p.torch = msg.optBoolean("torch") && p.lens.torch;
        double zoom = msg.optDouble("zoom", Double.NaN);
        if (!Double.isNaN(zoom)) p.zoom = (float) Math.max(1.0, Math.min(p.lens.zoom, zoom));
        run.plan = p;
        host.change(p);
    }

    synchronized void keyframe(MirrorSession.Control control) {
        if (active != null && active.control == control && active.step == Step.ON) host.keyframe();
    }

    /** camera_stop. */
    synchronized void stop(MirrorSession.Control control) {
        if (active != null && active.control == control) {
            active = null;
            host.withdraw();
            host.close();
        }
        control.send(CameraWire.off("stopped", null));
    }

    /** The computer's connection ended: its camera with it, and its yes. */
    synchronized void closeFrom(MirrorSession.Control control) {
        allowed.remove(control);
        if (active != null && active.control == control) {
            active = null;
            host.withdraw();
            host.close();
        }
    }

    /** Stop on the phone: the computer is told, and its next camera_start is asked about again unless it starts at once. */
    synchronized void stopHere() {
        Run run = active;
        if (run == null) return;
        allowed.remove(run.control);
        end(run, "stopped_here", null);
    }
}
