// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The picture formats a receiver decodes, said in its welcome as {@code image_types} (PROTOCOL.md 4a, 5), so a sender
 * sends a HEIC or an AVIF photo as the original where the TV reads it, and a JPEG made from it where it does not.
 * Plain Java, for JVM tests; the receiver's probe of its own decoder is {@code ImageProbe}.
 */
final class ImageTypes {
    /** What Android's BitmapFactory reads on every version the app runs on (5+). */
    static final String[] ALWAYS = {"image/jpeg", "image/png", "image/webp", "image/gif", "image/bmp"};
    static final String HEIF = "image/heif", AVIF = "image/avif";

    private ImageTypes() {
    }

    /** The list a receiver says: the formats it always reads, and HEIF and AVIF when its decoder read a sample. */
    static List<String> of(boolean heif, boolean avif) {
        List<String> out = new ArrayList<>();
        for (String t : ALWAYS) out.add(t);
        if (heif) out.add(HEIF);
        if (avif) out.add(AVIF);
        return out;
    }

    /** One name per format: image/heic and its sequences are HEIF, image/jpg and image/pjpeg are JPEG. */
    static String normal(String mime) {
        String m = mime == null ? "" : mime.toLowerCase(Locale.ROOT).trim();
        int semi = m.indexOf(';');
        if (semi >= 0) m = m.substring(0, semi).trim();
        switch (m) {
            case "image/heic":
            case "image/heic-sequence":
            case "image/heif-sequence":
                return HEIF;
            case "image/jpg":
            case "image/pjpeg":
                return "image/jpeg";
            case "image/x-ms-bmp":
                return "image/bmp";
            default:
                return m;
        }
    }

    /**
     * Whether a photo of {@code mime} goes to this receiver as it is. A receiver that says no {@code image_types}
     * (older than the field) gets it as it is, as it always did; one that does gets only what it lists.
     */
    static boolean asIs(JSONArray imageTypes, String mime) {
        if (imageTypes == null) return true;
        String m = normal(mime);
        if (m.isEmpty() || !m.startsWith("image/")) return true;   // not a picture this list is about
        for (int i = 0; i < imageTypes.length(); i++) if (m.equals(normal(imageTypes.optString(i)))) return true;
        return false;
    }

    /** The name of the JPEG made for a receiver from {@code name}: "IMG_1.HEIC" is "IMG_1.jpg". */
    static String jpegName(String name) {
        String n = name == null || name.isEmpty() ? "photo" : name;
        int dot = n.lastIndexOf('.');
        return (dot > 0 ? n.substring(0, dot) : n) + ".jpg";
    }
}
