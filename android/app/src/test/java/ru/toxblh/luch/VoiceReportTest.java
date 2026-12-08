// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** "Say it" on the report form: which way the voice goes in, what came back, and whether a recording heard anyone. */
public class VoiceReportTest {
    private static final VoiceReport.Way ACTIVITY = VoiceReport.Way.SPEECH_ACTIVITY,
            SERVICE = VoiceReport.Way.SPEECH_SERVICE, RECORD = VoiceReport.Way.RECORD, TYPE = VoiceReport.Way.TYPE_ONLY;

    @Test
    public void theSystemsSpeechToTextFirstThenARecordingThenTyping() {
        // choose(speech activity, speech service, microphone, can send, speech broken)
        assertEquals(ACTIVITY, VoiceReport.choose(true, true, true, true, false));
        assertEquals("the activity even without a microphone of its own: the TV's recognizer has the remote's",
                ACTIVITY, VoiceReport.choose(true, false, false, false, false));
        assertEquals(SERVICE, VoiceReport.choose(false, true, true, true, false));
        assertEquals(RECORD, VoiceReport.choose(false, false, true, true, false));
        assertEquals("no microphone", TYPE, VoiceReport.choose(false, false, false, true, false));
        assertEquals("a recording nobody can send (no report server in this build) is not made",
                TYPE, VoiceReport.choose(false, false, true, false, false));
        assertEquals("speech-to-text failed: a recording instead", RECORD,
                VoiceReport.choose(true, true, true, true, true));
        assertEquals(TYPE, VoiceReport.choose(true, true, true, false, true));
    }

    @Test
    public void whatTheRecognizerActivityGaveBack() {
        assertEquals(VoiceReport.Heard.TEXT, VoiceReport.activityResult(-1, true));
        assertEquals("OK with no text", VoiceReport.Heard.NOT_CAUGHT, VoiceReport.activityResult(-1, false));
        // RESULT_CANCELED is Back pressed, early or late, and also a stub that is "not available" here: a miss
        // either way, so one Back does not end speech-to-text, and a stub is given up on after the second.
        assertEquals(VoiceReport.Heard.NOT_CAUGHT, VoiceReport.activityResult(0, false));
        assertEquals("RESULT_NO_MATCH", VoiceReport.Heard.NOT_CAUGHT, VoiceReport.activityResult(1, false));
        for (int code = 2; code <= 5; code++) {
            assertEquals("client, server, network, audio errors", VoiceReport.Heard.FAILED,
                    VoiceReport.activityResult(code, false));
        }
    }

    @Test
    public void whatTheRecognitionServiceSaid() {
        assertEquals("ERROR_SPEECH_TIMEOUT", VoiceReport.Heard.NOT_CAUGHT, VoiceReport.serviceError(6));
        assertEquals("ERROR_NO_MATCH", VoiceReport.Heard.NOT_CAUGHT, VoiceReport.serviceError(7));
        assertEquals("ERROR_AUDIO", VoiceReport.Heard.FAILED, VoiceReport.serviceError(3));
        assertEquals("ERROR_NETWORK", VoiceReport.Heard.FAILED, VoiceReport.serviceError(2));
        assertEquals("ERROR_INSUFFICIENT_PERMISSIONS", VoiceReport.Heard.FAILED, VoiceReport.serviceError(9));
        assertEquals("ERROR_LANGUAGE_NOT_SUPPORTED", VoiceReport.Heard.FAILED, VoiceReport.serviceError(12));
    }

    @Test
    public void speechCountsAsBrokenOnAFailureOrTwoMissesInARow() {
        VoiceReport.Speech s = new VoiceReport.Speech();
        assertFalse(s.broken());
        s.note(VoiceReport.Heard.CANCELLED);
        assertFalse("Back is the person's choice", s.broken());
        s.note(VoiceReport.Heard.NOT_CAUGHT);
        assertFalse("one miss: try again", s.broken());
        s.note(VoiceReport.Heard.TEXT);
        s.note(VoiceReport.Heard.NOT_CAUGHT);
        assertFalse("a text in between starts the count again", s.broken());
        s.note(VoiceReport.Heard.NOT_CAUGHT);
        assertTrue(s.broken());

        VoiceReport.Speech f = new VoiceReport.Speech();
        f.note(VoiceReport.Heard.FAILED);
        assertTrue(f.broken());
        f.note(VoiceReport.Heard.TEXT);
        assertTrue("once broken, the recording stays offered", f.broken());
    }

    @Test
    public void aRecordingOfNothingIsToldApartFromAVoice() {
        // MediaRecorder.getMaxAmplitude every 100 ms, 0..32767.
        assertEquals("nothing at all", VoiceReport.Level.NO_SIGNAL, VoiceReport.judge(new int[0], 0));
        assertEquals("all zeros: the TV gives apps no microphone", VoiceReport.Level.NO_SIGNAL,
                VoiceReport.judge(new int[]{0, 0, 0, 0, 0, 0, 0, 0}, 8));
        assertEquals("a dead input's dither is no microphone either", VoiceReport.Level.NO_SIGNAL,
                VoiceReport.judge(new int[]{0, 3, 12, 7, 20, 4, 9}, 7));
        assertEquals("a hiss: kept, with a warning", VoiceReport.Level.TOO_QUIET,
                VoiceReport.judge(new int[]{0, 40, 55, 80, 61, 30, 90, 70, 44, 52}, 10));
        assertEquals("one click is not a voice", VoiceReport.Level.TOO_QUIET,
                VoiceReport.judge(new int[]{0, 50, 9000, 60, 40, 50, 60, 70}, 8));
        assertEquals("a far microphone's voice", VoiceReport.Level.VOICE,
                VoiceReport.judge(new int[]{0, 60, 180, 240, 210, 90, 70, 200, 160, 80}, 10));
        assertEquals(VoiceReport.Level.VOICE,
                VoiceReport.judge(new int[]{0, 120, 2400, 5100, 3800, 900, 150, 4100, 2000, 300}, 10));
        assertEquals("only the first count readings are looked at", VoiceReport.Level.NO_SIGNAL,
                VoiceReport.judge(new int[]{0, 0, 0, 9000, 9000, 9000, 9000}, 3));
    }

    @Test
    public void whatWasHeardIsAddedToWhatIsWritten() {
        assertEquals("the picture froze", VoiceReport.append("", " the picture froze "));
        assertEquals("the picture froze then the sound went",
                VoiceReport.append("the picture froze", "then the sound went"));
        assertEquals("It froze. Again", VoiceReport.append("It froze.", "Again"));
        assertEquals("a line\nmore", VoiceReport.append("a line\n", "more"));
        assertEquals("a line ", VoiceReport.append("a line ", "  "));
        assertEquals("kept", VoiceReport.append("kept", null));
        assertEquals("new", VoiceReport.append(null, "new"));
    }

    @Test
    public void aRecordingIsShortAndSmallEnoughForTheEvent() {
        long most = (long) VoiceReport.MAX_SECONDS * VoiceReport.BIT_RATE / 8;
        assertTrue("60 s at the bit rate, with the container's share",
                most * 5 / 4 <= ReportUpload.FILES_MAX);
        assertTrue("its base64 leaves room for the rest of the event",
                ReportUpload.FILES_MAX * 4 / 3 < ReportUpload.EVENT_MAX / 2);
        assertEquals("0:07", VoiceReport.clock(7));
        assertEquals("1:00", VoiceReport.clock(60));
    }
}
