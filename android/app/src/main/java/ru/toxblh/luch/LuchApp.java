// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.app.Application;

/** Only here so the log file and crash reports are kept (and sent) whichever part of the app starts first. */
public class LuchApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Log.start(this);
        registerActivityLifecycleCallbacks(QuitReceiver.TRACK); // Quit Luch closes every screen of Luch
        AudioFeed.restoreVolume(this); // a phone left muted by a session that was cut short
        Reports.install(this);
        ReportActivity.clearVoice(this, null); // a problem report's recording left by a process that was killed
        AutoReports.kick(this); // a crash's report from the last run, and any that did not go then
        ReportDelivery.kick(this); // problem reports kept because they did not reach the server yet
        AirPlayPlay.pairings = AirPlayPairings.of(this); // the AirPlay TVs paired with, kept across runs
        AirPlayGate.say = line -> Log.i("Luch", line); // each AirPlay pairing step, a code only by its length
        StillEncoder.install(); // photos as stills on AirPlay TVs without PUT /photo
        ScreenMedia.install(); // videos and sound decoded here into a Miracast TV's screen stream
        ScreenSinks.radios = tv -> new P2pRadio(this, tv); // Miracast over Wi-Fi Direct (MiracastDirect)
    }
}
