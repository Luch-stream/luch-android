// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;

/**
 * Where a camera's frames and a microphone's sound go (PROTOCOL.md 4q, 3): the packets of section 4, sealed under the
 * key the computer gave, from this end of the control connection to the computer's ports. The sequence numbers run
 * on across another lens or size: one stream per camera_start. Plain Java, so the JVM test's computer reads what the
 * phone really sends.
 */
final class CameraOut {
    private final DatagramSocket video, audio;
    private final InetAddress peer;
    private final int videoPort, audioPort;
    /** One cipher a thread: the picture's and the sound's packets are made on threads of their own. */
    private final MediaCrypt videoCrypt, audioCrypt;
    private final byte[] videoPacket = new byte[Sender.HEADER + Sender.SHARD];
    private final byte[] audioPacket = new byte[Sender.HEADER + 1500 + MediaCrypt.TAG_BYTES];
    private int videoSeq, audioSeq, configSeq;
    private volatile boolean closed;

    /** {@code local}: this end's address on the control connection; a port of 0 leaves that kind out. */
    CameraOut(InetAddress local, InetAddress peer, int videoPort, int audioPort, byte[] key) throws IOException {
        this.peer = peer;
        this.videoPort = videoPort;
        this.audioPort = audioPort;
        try {
            videoCrypt = new MediaCrypt(key);
            audioCrypt = new MediaCrypt(key);
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException(e);
        }
        video = videoPort == 0 ? null : Sender.media(Sender.TOS_VIDEO, local);
        DatagramSocket a = null;
        try {
            a = audioPort == 0 ? null : Sender.media(Sender.TOS_AUDIO, local);
        } catch (IOException e) {
            if (video != null) video.close();
            throw e;
        }
        audio = a;
    }

    /** One access unit; {@code key}: an IDR with its parameter sets. */
    synchronized void video(byte[] accessUnit, boolean key, long ptsUs, int host) throws IOException {
        if (closed || video == null) return;
        Sender.frame(videoPacket, videoCrypt, videoSeq++, key, ptsUs, host, accessUnit,
                n -> video.send(new DatagramPacket(videoPacket, n, peer, videoPort)));
    }

    /** One sound frame, or the OpusHead ({@code config}). */
    void sound(byte[] frame, boolean config, long ptsUs) throws IOException {
        if (closed || audio == null || frame.length > 1500) return;
        synchronized (audioPacket) {
            int n = CameraWire.sound(audioPacket, audioCrypt, config ? configSeq++ : audioSeq++, config, ptsUs, frame);
            audio.send(new DatagramPacket(audioPacket, n, peer, audioPort));
        }
    }

    void close() {
        closed = true;
        if (video != null) video.close();
        if (audio != null) audio.close();
    }
}
