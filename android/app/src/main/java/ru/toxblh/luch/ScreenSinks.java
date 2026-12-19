// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which TVs without Luch can be shown this phone's screen, and the {@link ScreenSink} each way makes: "show the screen
 * on a TV without Luch". One factory per way ({@link OtherTv#way}); a new way is one {@link #register} line here, and its TVs get the "mirror" ability ({@link OtherTv#can}), the "Show
 * screen" button and a place in {@link Ways} (a Luch receiver stays first: Ways ranks Luch above all). Plain Java.
 */
final class ScreenSinks {
    /** Makes the sink of one way. */
    interface Factory {
        /** Whether this TV, as announced, can be shown the screen this way. */
        boolean takes(OtherTv tv);

        /** The sink for {@code tv}; {@code ui} asks the person (an AirPlay TV's code). */
        ScreenSink make(OtherTv tv, Link.Ui ui);
    }

    private static final Map<String, Factory> BY_WAY = new LinkedHashMap<>();

    static {
        // AirPlay: an AirPlay 2 TV that pairs the HomeKit way, or one of the old way with FairPlay (XGIMI)
        register(OtherTv.AIRPLAY, new Factory() {
            @Override
            public boolean takes(OtherTv tv) {
                return OtherTv.bit(tv.features, OtherTv.F_SCREEN)
                        && (tv.homekit() || OtherTv.bit(tv.features, OtherTv.F_FAIRPLAY));
            }

            @Override
            public ScreenSink make(OtherTv tv, Link.Ui ui) {
                return new AirPlayScreen(tv, ui);
            }
        });
    }

    static {
        // Google Cast: Cast Streaming to the mirroring receiver every Chromecast and Google TV has
        register(OtherTv.CAST, new Factory() {
            @Override
            public boolean takes(OtherTv tv) {
                return true;
            }

            @Override
            public ScreenSink make(OtherTv tv, Link.Ui ui) {
                return new CastScreen(tv, CastSoundCodec.FACTORY);
            }
        });
    }

    static {
        // DLNA: a live MPEG-TS the renderer plays seconds late; the last resort, ranked after every other way
        register(OtherTv.DLNA, new Factory() {
            @Override
            public boolean takes(OtherTv tv) {
                return tv.avTransport != null && !tv.avTransport.isEmpty();
            }

            @Override
            public ScreenSink make(OtherTv tv, Link.Ui ui) {
                try {
                    return new DlnaScreen(java.net.InetAddress.getByName(tv.address), DlnaScreen.control(tv),
                            android.os.Build.MODEL, AacEncoder::make);
                } catch (java.net.UnknownHostException e) {
                    return null;
                }
            }
        });
    }

    static {
        // Miracast on the network (MS-MICE): a plain invitation, and the PIN the sink shows when it asks for one
        register(OtherTv.MICE, new Factory() {
            @Override
            public boolean takes(OtherTv tv) {
                return tv.address != null && !tv.address.isEmpty();
            }

            @Override
            public ScreenSink make(OtherTv tv, Link.Ui ui) {
                return new MiceScreen(tv, android.os.Build.MODEL, ui, new WfdSession.Wish());
            }
        });
    }

    static {
        // Miracast over Wi-Fi Direct: every way to a group with the TV tried (MiracastDirect), on a phone's radio
        register(OtherTv.MIRACAST, new Factory() {
            @Override
            public boolean takes(OtherTv tv) {
                return radios != null && tv.p2pAddress != null;
            }

            @Override
            public ScreenSink make(OtherTv tv, Link.Ui ui) {
                Radios r = radios;
                return r == null ? null : new MiracastDirect(r.radio(tv.p2pAddress), tv.name, new WfdSession.Wish());
            }
        });
    }

    /** Makes a Wi-Fi Direct radio for one TV (P2pRadio on a phone); set by the app, null in plain Java. */
    interface Radios {
        MiracastDirect.Radio radio(String tvP2pAddress);
    }

    static volatile Radios radios;

    private ScreenSinks() {
    }

    static synchronized void register(String way, Factory f) {
        BY_WAY.put(way, f);
    }

    static synchronized boolean takes(OtherTv tv) {
        Factory f = BY_WAY.get(tv.way);
        return f != null && f.takes(tv);
    }

    /** The sink for {@code tv}, null when its way shows no screen. */
    static synchronized ScreenSink make(OtherTv tv, Link.Ui ui) {
        Factory f = BY_WAY.get(tv.way);
        return f != null && f.takes(tv) ? f.make(tv, ui) : null;
    }

    /**
     * Of a TV's ways, the one the screen goes by: the picked one when it takes it, else the best that does by the
     * screen's ranking (Ways.screenRank: Cast, Miracast on the network, then over Wi-Fi Direct, AirPlay, DLNA).
     */
    static OtherTv pick(List<OtherTv> ways, String picked) {
        if (picked != null) for (OtherTv t : ways) if (t.way.equals(picked) && takes(t)) return t;
        OtherTv best = null;
        for (OtherTv t : ways) {
            if (takes(t) && (best == null || Ways.screenRank(t.way) < Ways.screenRank(best.way))) best = t;
        }
        return best;
    }

    /**
     * Whether the way picked by hand for a TV ({@code picked}: a way's key, "luch" or null for none) is not the one
     * {@code chosen} (null: Luch's own) because it is not found now: the person is told, the automatic way goes.
     */
    static boolean pickedGone(String picked, OtherTv chosen) {
        if (picked == null || "luch".equals(picked)) return false;
        return chosen == null || !picked.equals(chosen.way);
    }

    /** A sink's close going on aside: {@link #await} says whether it is done. */
    static final class Closing {
        private final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);

        /** Waits at most {@code ms} for the close; true once it is done. */
        boolean await(long ms) {
            try {
                return done.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return done.getCount() == 0;
            }
        }
    }

    /**
     * Closes {@code sink} on a thread of its own, so that the one stopping the show goes on at once: a sink's close may
     * wait for the TV (a DLNA renderer's Stop, a socket's goodbye), and the capture must stop whatever the TV does.
     */
    static Closing closeAside(ScreenSink sink) {
        Closing c = new Closing();
        Thread t = new Thread(() -> {
            try {
                sink.close();
            } catch (RuntimeException ignored) {
                // a sink's close frees what it can; the show is over either way
            } finally {
                c.done.countDown();
            }
        }, "luch-screen-sink-close");
        t.setDaemon(true);
        t.start();
        return c;
    }
}
