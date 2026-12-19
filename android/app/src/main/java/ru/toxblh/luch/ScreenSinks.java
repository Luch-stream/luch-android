// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which TVs without Luch can be shown this phone's screen, and the {@link ScreenSink} each way makes: "show the screen
 * on a TV without Luch". One factory per way ({@link OtherTv#way}); a new way is one {@link #register} line here (a
 * Miracast, Google Cast or DLNA sink later), and its TVs get the "mirror" ability ({@link OtherTv#can}), the "Show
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

    /** Of a TV's ways (best first), the one the screen goes by: the picked one when it takes it, else the first that does. */
    static OtherTv pick(List<OtherTv> ways, String picked) {
        if (picked != null) for (OtherTv t : ways) if (t.way.equals(picked) && takes(t)) return t;
        for (OtherTv t : ways) if (takes(t)) return t;
        return null;
    }
}
