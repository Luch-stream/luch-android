// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import android.content.Context;

import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.AudioCapabilities;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;

/**
 * hw.play.audio (PROTOCOL.md 5): how cast media's sound plays here, per format, so a sender converts only what does not
 * (a DTS track on the F-Droid build, which has no FFmpeg, on a TV without DTS). Passthrough first (the player sends it
 * as it is when the HDMI sink takes it), then the system's decoders, then FFmpeg's in the builds that carry it.
 */
final class PlaySound {
    /** The sound formats Media3 names that a file may carry. */
    static final String[] TYPES = {"audio/mp4a-latm", "audio/ac3", "audio/eac3", "audio/eac3-joc", "audio/ac4",
            "audio/vnd.dts", "audio/vnd.dts.hd", "audio/true-hd", "audio/mpeg", "audio/mpeg-L2", "audio/opus",
            "audio/vorbis", "audio/flac", "audio/alac", "audio/raw", "audio/3gpp", "audio/amr-wb"};

    private PlaySound() {
    }

    /** The map from the formats with a system decoder, with FFmpeg's and with passthrough. */
    static JSONObject json(Set<String> decoders, Set<String> ext, Set<String> passthrough) throws JSONException {
        Set<String> all = new TreeSet<>(decoders);
        all.addAll(ext);
        all.addAll(passthrough);
        JSONObject out = new JSONObject();
        for (String t : all) {
            // audio/pcm is a session's own sound (PROTOCOL.md 4), not a format in a file.
            if (!t.startsWith("audio/") || t.equals(MirrorSession.PCM)) continue;
            String by = passthrough.contains(t) ? "passthrough" : decoders.contains(t) ? "decoder" : "ext";
            out.put(t, new JSONObject().put("by", by));
        }
        return out;
    }

    /** The map on this device. */
    static JSONObject read(Context context) throws JSONException {
        return json(Caps.decoderTypes(), ffmpeg(), passthrough(context));
    }

    /** What FFmpeg's decoders take, asked by reflection: only the github and play builds carry them. */
    static Set<String> ffmpeg() {
        Set<String> out = new HashSet<>();
        try {
            Class<?> lib = Class.forName("androidx.media3.decoder.ffmpeg.FfmpegLibrary");
            if (!(Boolean) lib.getMethod("isAvailable").invoke(null)) return out;
            Method supports = lib.getMethod("supportsFormat", String.class);
            for (String t : TYPES) if ((Boolean) supports.invoke(null, t)) out.add(t);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            return Collections.emptySet();
        }
        return out;
    }

    /** The formats the current output takes as they are (HDMI to a TV or an amplifier that decodes them). */
    @OptIn(markerClass = UnstableApi.class)
    static Set<String> passthrough(Context context) {
        Set<String> out = new HashSet<>();
        try {
            AudioCapabilities a = AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null);
            if (a.supportsEncoding(C.ENCODING_AC3)) out.add("audio/ac3");
            if (a.supportsEncoding(C.ENCODING_E_AC3)) out.add("audio/eac3");
            if (a.supportsEncoding(C.ENCODING_E_AC3_JOC)) out.add("audio/eac3-joc");
            if (a.supportsEncoding(C.ENCODING_AC4)) out.add("audio/ac4");
            if (a.supportsEncoding(C.ENCODING_DTS)) out.add("audio/vnd.dts");
            if (a.supportsEncoding(C.ENCODING_DTS_HD)) out.add("audio/vnd.dts.hd");
            if (a.supportsEncoding(C.ENCODING_DOLBY_TRUEHD)) out.add("audio/true-hd");
        } catch (RuntimeException e) {
            return Collections.emptySet();
        }
        return out;
    }
}
