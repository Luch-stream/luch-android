// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

/**
 * The welcome (PROTOCOL.md 3 and 5) from what the receiver knows about itself, as plain values: {@code ControlServer}
 * fills it from the device, {@code WelcomeSchemaTest} from made-up devices, and both get the same message, which
 * protocol/schema/welcome.json checks.
 */
final class Welcome {
    boolean secure;
    int tlsPort;
    String id;
    String name;
    String model;
    List<String> decoders;
    /** The largest picture H.264 is decoded at, "WxH". */
    String max;
    JSONArray modes;
    JSONArray apps;
    List<String> mediaTypes;
    List<String> imageTypes;
    /** "on", "off" or "no" (SleepService.state). */
    String sleep;
    /** The music volume, or null when apps may not set it: then the welcome leaves it out (PROTOCOL.md 4e). */
    JSONObject volume;
    /** What is shown now (PROTOCOL.md 4o): in full to a paired sender, else only none or busy; null leaves it out. */
    JSONObject show;
    int sdk;
    JSONObject limits;
    JSONObject sync;
    /** A phone's camera and microphone for a computer (PROTOCOL.md 4q); null leaves it out. */
    JSONObject camera;
    JSONObject hw;
    JSONArray input;
    int touchPoints;
    /** The kept bench result, or null until there is one. */
    JSONObject bench;
    /** Phone calls on a computer (PROTOCOL.md 4r): only for a paired sender switched on for them, else null. */
    JSONObject calls;

    JSONObject json() throws JSONException {
        JSONObject w = new JSONObject()
                .put("t", "welcome")
                // v1 over TLS; an older sender on the plain port hears v0 and where the TLS port is.
                .put("v", secure ? Luch.VERSION_TLS : Luch.VERSION)
                .put("tls_port", tlsPort)
                .put("id", id)
                .put("name", name)
                .put("model", model)
                .put("decoders", new JSONArray(decoders))
                .put("max", max)
                .put("modes", modes)
                // The TV's own apps it can open with a link (PROTOCOL.md, section 4f).
                .put("apps", apps)
                // What "media" plays here (PROTOCOL.md, section 4b).
                .put("media_types", new JSONArray(mediaTypes))
                // The picture formats "photo" shows here, read from samples by this decoder (PROTOCOL.md 4a, 5).
                .put("image_types", new JSONArray(imageTypes))
                // The picture subtitle formats media's subs shows, a Matroska file each (PROTOCOL.md 4b): a sender sends
                // them beside a converted film instead of burning one in.
                .put("sub_types", new JSONArray(PictureSubs.TYPES))
                // Whether {"t":"sleep"} works here: "on", "off" (not turned on in Accessibility), "no" (Android < 9).
                .put("sleep", sleep);
        // The music volume, when apps may set it (4e).
        if (volume != null) w.put("volume", volume);
        if (show != null) w.put("show", show);
        if (calls != null) w.put("calls", calls);
        return w
                // Android version, and what works worse on it than on 8.0+ (PROTOCOL.md, section 5).
                .put("sdk", sdk)
                .put("limits", limits)
                // Playing in step with other devices (PROTOCOL.md, section 4k).
                .put("sync", sync)
                .putOpt("camera", camera)
                // What the hardware says it can do, and what it measured (left out until the bench has run).
                .put("hw", hw)
                // What could control the sender from here (4i).
                .put("input", input)
                // Input sealed under the media key when the sender's grant asks for it (4i, version 1).
                .put("input_sealed", true)
                .put("touch_points", touchPoints)
                .putOpt("bench", bench);
    }
}
