// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.util.Locale;

/**
 * "Say it" on the report form (ReportActivity), the decisions without Android: which way a voice goes in (the
 * system's speech-to-text, its recognition service, a recording sent with the report, or only typing), what the
 * recognizer gave back, whether a recording heard anyone, and how heard text joins what is written. Plain Java, for
 * the JVM tests.
 */
final class VoiceReport {
    /** A recording is at most this long, mono AAC at {@link #BIT_RATE} and {@link #SAMPLE_RATE}: ~180 KB. */
    static final int MAX_SECONDS = 60;
    static final int BIT_RATE = 24_000;
    static final int SAMPLE_RATE = 16_000;
    /** How often the recorder's level is read (MediaRecorder.getMaxAmplitude, the peak since the last read). */
    static final int LEVEL_MS = 100;
    /** Peaks all under this (of 32767, about -60 dBFS): no microphone at all, zeros or a dead input's dither. */
    static final int SILENT = 30;
    /**
     * A peak this high (about -47 dBFS) is a sound, not an idle microphone's hiss. Low on purpose: a TV's microphone
     * is metres away; a recording under it is kept all the same, with a warning, only one under SILENT is not.
     */
    static final int VOICED = 150;
    /** That many voiced readings (0.3 s) make a voice; one click does not. */
    static final int VOICED_READINGS = 3;

    enum Way { SPEECH_ACTIVITY, SPEECH_SERVICE, RECORD, TYPE_ONLY }

    enum Heard { TEXT, CANCELLED, NOT_CAUGHT, FAILED }

    enum Level { VOICE, TOO_QUIET, NO_SIGNAL }

    private VoiceReport() {
    }

    /**
     * The way offered. The recognizer activity first: on Android TV it is the system's (or Google's) own, the one
     * the remote's microphone feeds. A recording only where there is a microphone and a server to send it to (a
     * build without a report DSN shares a file the person sends themselves: no recording in it).
     */
    static Way choose(boolean speechActivity, boolean speechService, boolean microphone, boolean canSend,
                      boolean speechBroken) {
        if (!speechBroken) {
            if (speechActivity) return Way.SPEECH_ACTIVITY;
            if (speechService) return Way.SPEECH_SERVICE;
        }
        return microphone && canSend ? Way.RECORD : Way.TYPE_ONLY;
    }

    /**
     * RecognizerIntent's answer: RESULT_OK (-1) with text, RESULT_CANCELED (0), RESULT_NO_MATCH (1), then the
     * client, server, network and audio errors (2..5). Cancelled is a miss, not a failure: it is Back pressed (by
     * mistake too, in the first second) as well as a recognizer that is "not available" here; two in a row give up.
     */
    static Heard activityResult(int resultCode, boolean hasText) {
        if (resultCode == -1) return hasText ? Heard.TEXT : Heard.NOT_CAUGHT;
        if (resultCode == 0 || resultCode == 1) return Heard.NOT_CAUGHT;
        return Heard.FAILED;
    }

    /** SpeechRecognizer's onError: ERROR_SPEECH_TIMEOUT (6) and ERROR_NO_MATCH (7) heard nobody; the rest broke. */
    static Heard serviceError(int error) {
        return error == 6 || error == 7 ? Heard.NOT_CAUGHT : Heard.FAILED;
    }

    /** Speech-to-text on this TV so far: broken after a failure, or after two misses in a row. */
    static final class Speech {
        private int misses;
        private boolean failed;

        void note(Heard h) {
            if (h == Heard.FAILED) failed = true;
            else if (h == Heard.NOT_CAUGHT) misses++;
            else if (h == Heard.TEXT) misses = 0;
        }

        boolean broken() {
            return failed || misses >= 2;
        }
    }

    /** The first {@code count} level readings: a voice, a hiss, or nothing at all (the TV gives apps no microphone). */
    static Level judge(int[] peaks, int count) {
        int n = Math.min(count, peaks.length), voiced = 0, max = 0;
        for (int i = 0; i < n; i++) {
            max = Math.max(max, peaks[i]);
            if (peaks[i] >= VOICED) voiced++;
        }
        if (max < SILENT) return Level.NO_SIGNAL;
        return voiced >= VOICED_READINGS ? Level.VOICE : Level.TOO_QUIET;
    }

    /** What was heard after what is written, a space between unless the text already ends in one or a newline. */
    static String append(String text, String heard) {
        String t = text == null ? "" : text, h = heard == null ? "" : heard.trim();
        if (h.isEmpty()) return t;
        if (t.isEmpty() || Character.isWhitespace(t.charAt(t.length() - 1))) return t + h;
        return t + " " + h;
    }

    /** 7 → "0:07". */
    static String clock(int seconds) {
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
