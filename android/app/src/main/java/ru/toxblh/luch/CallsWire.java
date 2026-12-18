// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The messages of PROTOCOL.md 4r as this phone writes and reads them: {@code welcome.calls} and {@code calls} out
 * (what protocol/schema says, {@code CallsWireTest}), {@code call_cmd} and {@code call_voice} in, read leniently: a
 * field of the wrong type is absent.
 */
final class CallsWire {
    static final String WANT = "calls";
    /** Every {@code do} of call_cmd. */
    static final List<String> DOS = java.util.Arrays.asList("answer", "decline", "hangup", "dial", "tones", "mute");
    private static final Pattern NUMBER = Pattern.compile("[0-9+*#,;]{1,64}");
    private static final Pattern TONES = Pattern.compile("[0-9*#A-D]{1,32}");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private CallsWire() {
    }

    /** {@code welcome.calls}: what this phone carries out now, how the voice can travel, its Bluetooth name. */
    static JSONObject welcome(Collection<String> can, boolean voiceLuch, String btName) throws JSONException {
        JSONArray c = new JSONArray();
        for (String d : DOS) if (can.contains(d)) c.put(d);
        JSONObject o = new JSONObject().put("v", 1).put("can", c)
                .put("voice", voiceLuch ? new JSONArray().put("luch") : new JSONArray());
        if (btName != null && !btName.isEmpty()) o.put("bt_name", cut(btName, 248));
        return o;
    }

    /** {@code calls}: all of them, every time. */
    static JSONObject calls(List<CallTracker.Call> calls, boolean muted) throws JSONException {
        JSONArray list = new JSONArray();
        for (CallTracker.Call c : calls) {
            if (list.length() == 8) break;
            JSONObject o = new JSONObject().put("id", c.id).put("state", c.state);
            if (c.end != null) o.put("end", c.end);
            if (c.dir != null) o.put("dir", c.dir);
            if (c.number != null) o.put("number", cut(c.number, 64));
            if (c.name != null) o.put("name", cut(c.name, 200));
            if (c.line != null) o.put("line", cut(c.line, 100));
            list.put(o);
        }
        return new JSONObject().put("t", "calls").put("calls", list).put("muted", muted);
    }

    /** At most {@code max} characters, never half of a pair. */
    private static String cut(String s, int max) {
        if (s.length() <= max) return s;
        int end = Character.isHighSurrogate(s.charAt(max - 1)) ? max - 1 : max;
        return s.substring(0, end);
    }

    static JSONObject error(String code, String what, String detail) {
        try {
            JSONObject e = new JSONObject().put("t", "error").put("code", code).put("for", what);
            if (detail != null) e.put("detail", detail);
            return e;
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** A {@code call_cmd} as read; {@link #bad} says what is wrong with it, null when it can be carried out. */
    static final class Cmd {
        String what, id, number, tones;
        Boolean on;
        /** What is missing or malformed, in words for the computer; null for a whole command. */
        String bad;
    }

    static Cmd cmd(JSONObject msg) {
        Cmd c = new Cmd();
        c.what = text(msg, "do");
        c.id = text(msg, "id");
        if (c.id != null && !ID.matcher(c.id).matches()) c.id = null;
        c.number = text(msg, "number");
        c.tones = text(msg, "tones");
        Object on = msg.opt("on");
        if (on instanceof Boolean) c.on = (Boolean) on;
        if (c.what == null || !DOS.contains(c.what)) {
            c.bad = "unknown do";
        } else if ((c.what.equals("answer") || c.what.equals("decline") || c.what.equals("tones")) && c.id == null) {
            c.bad = "no call id";
        } else if (c.what.equals("dial") && (c.number == null || !NUMBER.matcher(c.number).matches())) {
            c.bad = "not a number to dial";
        } else if (c.what.equals("tones") && (c.tones == null || !TONES.matcher(c.tones).matches())) {
            c.bad = "not tones";
        } else if (c.what.equals("mute") && c.on == null) {
            c.bad = "mute needs on";
        }
        return c;
    }

    /** A {@code call_voice} from the computer: {@code do} start (with its port and the sound it sends) or stop. */
    static final class Voice {
        String what, id, codec;
        int port, rate, frameMs;
        String bad;
    }

    static Voice voice(JSONObject msg) {
        Voice v = new Voice();
        v.what = text(msg, "do");
        v.id = text(msg, "id");
        Object port = msg.opt("port");
        v.port = port instanceof Integer ? (Integer) port : 0;
        JSONObject audio = msg.optJSONObject("audio");
        if (audio != null) {
            v.codec = text(audio, "codec");
            v.rate = audio.opt("rate") instanceof Integer ? audio.optInt("rate") : 0;
            v.frameMs = audio.opt("frame_ms") instanceof Integer ? audio.optInt("frame_ms") : 0;
        }
        if (!"start".equals(v.what) && !"stop".equals(v.what)) v.bad = "unknown do";
        else if ("start".equals(v.what) && (v.id == null || v.port < 1 || v.port > 65535 || v.codec == null)) {
            v.bad = "start needs id, port and audio";
        }
        return v;
    }

    /** {@code call_voice} ready: the phone's port for the up stream, the two keys, the sound it sends down. */
    static JSONObject voiceReady(String id, int port, byte[] key, byte[] keyUp, String codec, int rate, int frameMs)
            throws JSONException {
        return new JSONObject().put("t", "call_voice").put("state", "ready").put("id", id).put("port", port)
                .put("crypt", "aes-128-gcm").put("key", base64(key)).put("key_up", base64(keyUp))
                .put("audio", new JSONObject().put("codec", codec).put("rate", rate).put("channels", 1)
                        .put("frame_ms", frameMs));
    }

    static JSONObject voiceStopped(String reason) {
        try {
            return new JSONObject().put("t", "call_voice").put("state", "stopped").put("reason", reason);
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String text(JSONObject o, String key) {
        Object v = o.opt(key);
        return v instanceof String && !((String) v).isEmpty() ? (String) v : null;
    }

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    /** Standard base64 with padding (android.util.Base64 is not in a JVM test, java.util.Base64 not before Android 8). */
    static String base64(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < b.length; i += 3) {
            int n = (b[i] & 0xff) << 16 | (i + 1 < b.length ? (b[i + 1] & 0xff) << 8 : 0)
                    | (i + 2 < b.length ? b[i + 2] & 0xff : 0);
            sb.append(B64[n >> 18 & 63]).append(B64[n >> 12 & 63])
                    .append(i + 1 < b.length ? B64[n >> 6 & 63] : '=').append(i + 2 < b.length ? B64[n & 63] : '=');
        }
        return sb.toString();
    }
}
