// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import org.json.JSONObject;

import java.net.InetAddress;

/**
 * Debug builds only: a computer played from adb, for a look at the camera's notification, its question and its
 * preview on an emulator without a computer (PROTOCOL.md 4q). Its media goes to ports nobody reads on this device.
 *
 * <pre>
 * adb shell am broadcast -n ru.toxblh.luch.dev/ru.toxblh.luch.CameraDemo --es do start [--es lens front] [--ez ask true]
 * adb shell am broadcast -n ru.toxblh.luch.dev/ru.toxblh.luch.CameraDemo --es do stop
 * </pre>
 * Without {@code ask} the demo computer starts without asking (its rule set so); its camera_state lines go to logcat
 * under "LuchCameraDemo".
 */
public class CameraDemo extends BroadcastReceiver {
    private static final String TAG = "LuchCameraDemo";
    private static final String FP = "00demo00";
    private static final MirrorSession.Control COMPUTER = msg -> Log.i(TAG, msg.toString());

    @Override
    public void onReceive(Context context, Intent intent) {
        CameraSession session = CameraHost.session(context);
        String what = intent.getStringExtra("do");
        try {
            if ("stop".equals(what)) {
                session.stop(COMPUTER);
                return;
            }
            CameraHost.consent(context).setRule(FP, intent.getBooleanExtra("ask", false)
                    ? CameraConsent.Rule.ASK : CameraConsent.Rule.START);
            JSONObject video = new JSONObject().put("width", 1280).put("height", 720).put("fps", 30)
                    .put("codecs", new org.json.JSONArray().put("video/hevc").put("video/avc"));
            String lens = intent.getStringExtra("lens");
            if (lens != null) video.put("lens", lens);
            JSONObject start = new JSONObject().put("t", "camera_start").put("video", video)
                    .put("audio", new JSONObject().put("codecs", new org.json.JSONArray().put("audio/pcm")))
                    .put("video_port", 9).put("audio_port", 9).put("crypt", "aes-128-gcm")
                    .put("key", "AAECAwQFBgcICQoLDA0ODw==");
            InetAddress here = InetAddress.getLoopbackAddress();
            session.start(COMPUTER, FP, "Demo computer", start, here, here);
        } catch (org.json.JSONException e) {
            Log.w(TAG, "demo: " + e);
        }
    }
}
