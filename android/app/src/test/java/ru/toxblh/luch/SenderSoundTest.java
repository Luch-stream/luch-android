// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;

/** Which format the phone sends its sound in: the first the receiver lists that the phone can send, or the person's. */
public class SenderSoundTest {
    private static JSONObject plays(String... formats) throws Exception {
        return new JSONObject().put("hw", new JSONObject().put("audio", new JSONArray(Arrays.asList(formats))));
    }

    @Test
    public void autoTakesTheReceiversFirst() throws Exception {
        assertEquals("audio/opus", Sender.chooseSound(plays("audio/opus", "audio/pcm", "audio/aac"), "auto", true));
        assertEquals("audio/pcm", Sender.chooseSound(plays("audio/pcm", "audio/opus"), "auto", true));
        // Other formats there is a decoder for are for cast media, not a session's sound.
        assertEquals("audio/opus", Sender.chooseSound(plays("audio/aac", "audio/opus", "audio/pcm"), "auto", true));
    }

    @Test
    public void aReceiverWithoutOpusGetsPcm() throws Exception {
        assertEquals("audio/pcm", Sender.chooseSound(plays("audio/pcm"), "auto", true));
        assertEquals("audio/pcm", Sender.chooseSound(plays("audio/pcm"), "opus", true));
    }

    @Test
    public void aPhoneWithoutAnOpusEncoderSendsPcm() throws Exception {
        assertEquals("audio/pcm", Sender.chooseSound(plays("audio/opus", "audio/pcm"), "auto", false));
        assertNull(Sender.chooseSound(plays("audio/opus"), "auto", false));
    }

    @Test
    public void thePersonsChoiceWinsWhenTheReceiverPlaysIt() throws Exception {
        assertEquals("audio/pcm", Sender.chooseSound(plays("audio/opus", "audio/pcm"), "pcm", true));
        assertEquals("audio/opus", Sender.chooseSound(plays("audio/pcm", "audio/opus"), "opus", true));
        // An older receiver lists no PCM: Opus it is.
        assertEquals("audio/opus", Sender.chooseSound(plays("audio/aac", "audio/opus"), "pcm", true));
    }

    @Test
    public void anOlderReceiverWithoutTheListPlaysOpus() throws Exception {
        assertEquals("audio/opus", Sender.chooseSound(new JSONObject(), "auto", true));
        assertEquals("audio/opus", Sender.chooseSound(new JSONObject().put("hw", new JSONObject()), "pcm", true));
        assertNull(Sender.chooseSound(plays("audio/aac"), "auto", true));
    }

    @Test
    public void pcmGoesIn5MsFramesOf960Bytes() {
        assertEquals(5, AudioFeed.chunkMs(true));
        assertEquals(960, AudioFeed.chunkBytes(true));
        assertEquals(20, AudioFeed.chunkMs(false));
    }
}
