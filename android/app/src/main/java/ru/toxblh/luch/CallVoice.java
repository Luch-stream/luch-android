// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;

/**
 * EXPERIMENTAL: a call's voice over Luch, both ways (PROTOCOL.md 4r, call_voice). Two sound streams of section 4,
 * one frame a datagram under the 24-byte header, each sealed with a key of its own: <i>down</i>, the far end's voice,
 * from a {@link Port} to the computer's UDP port; <i>up</i>, the computer's microphone, from the computer to the
 * {@link Port}, taken only from the control connection's address. Plain Java: the transport is whole and JVM-tested
 * over loopback ({@code CallVoiceTest}).
 *
 * <p>What is NOT here, so the feature stays off in every build ({@link ShellAccess#unavailable}):
 * <ul>
 * <li>a {@link Port} over a real call: Android gives a call's sound only to the shell uid
 * ({@code CALL_AUDIO_INTERCEPTION}, Android 13+: {@code AudioManager.getCallDownlinkExtractionAudioRecord} and
 * {@code getCallUplinkInjectionAudioTrack}, both hidden), so it needs a service run as shell through Shizuku that
 * opens the two and hands their PCM over a pipe, and a modem whose audio HAL supports it;</li>
 * <li>Opus: this session carries {@code audio/pcm} only. libluchaudio has libopus's encoder sources but no JNI for
 * encoding; {@code OpusNative} decodes;</li>
 * <li>resampling the call's 8 or 16 kHz to Opus's 48 kHz and back ({@code sync/Resampler} may serve);</li>
 * <li>redundant copies ({@link AudioRed}) on the way down; copies on the way up are skipped, not played;</li>
 * <li>a jitter buffer on the way up: frames are written as they come, a late one after a newer one is dropped.</li>
 * </ul>
 * Echo cancelling is not this class's business: each end cancels on its own microphone before it sends. An intercom
 * between two Luch devices would use this same pair of streams with a {@link Port} over the microphone and speaker.
 */
final class CallVoice {
    /** A call's sound on the phone: PCM, signed 16-bit little-endian, mono. */
    interface Port {
        /** The next frame of the far end's voice, {@code frameBytes} long; blocks until there is one; null: over. */
        byte[] read() throws IOException;

        /** A frame of the computer's microphone, for the call's other side to hear. */
        void write(byte[] pcm, int off, int len) throws IOException;

        void close();
    }

    static final int KIND_AUDIO = 2;
    static final int HEADER = 24;
    /** The largest frame one datagram carries (PROTOCOL.md 4: a shard), tag included. */
    static final int MAX_FRAME = 1376;

    final byte[] key = MediaCrypt.newKey(), keyUp = MediaCrypt.newKey();
    final int rate, frameMs;
    private final InetAddress peer;
    private final int peerPort;
    private final Port port;
    private final Runnable ended;
    private DatagramSocket socket;
    private volatile boolean running;
    private Thread down, up;
    /** Counted for the tests and the log: frames sent down, frames played up, datagrams dropped. */
    volatile int sent, played, dropped;

    /**
     * {@code peer}: the control connection's address, the only one whose datagrams are taken; {@code peerPort}: its
     * port for the down stream; {@code ended}: run once when the port's sound ends by itself.
     */
    CallVoice(InetAddress peer, int peerPort, Port port, int rate, int frameMs, Runnable ended) {
        this.peer = peer;
        this.peerPort = peerPort;
        this.port = port;
        this.rate = rate;
        this.frameMs = frameMs;
        this.ended = ended;
    }

    /**
     * Whether a PCM stream of this rate and frame length is one of PROTOCOL.md 4r's that fits a datagram: 16000 Hz
     * with 10 or 20 ms frames, 48000 Hz with 10 ms ones (20 ms there is 1920 bytes, more than a shard).
     */
    static boolean fits(int rate, int frameMs) {
        if (rate != 16000 && rate != 48000) return false;
        if (frameMs != 10 && frameMs != 20) return false;
        return frameBytes(rate, frameMs) + MediaCrypt.TAG_BYTES <= MAX_FRAME;
    }

    static int frameBytes(int rate, int frameMs) {
        return rate / 1000 * frameMs * 2;
    }

    /** Opens the socket and starts both streams; the phone's UDP port for the up stream. */
    synchronized int start() throws IOException {
        socket = new DatagramSocket();
        running = true;
        down = new Thread(this::down, "luch-call-down");
        up = new Thread(this::up, "luch-call-up");
        down.start();
        up.start();
        return socket.getLocalPort();
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        socket.close();
        port.close();
        down.interrupt();
    }

    boolean running() {
        return running;
    }

    private void down() {
        try {
            MediaCrypt crypt = new MediaCrypt(key);
            int seq = 0;
            long samples = 0;
            while (running) {
                byte[] frame = port.read();
                if (frame == null) break;
                byte[] packet = packet(crypt, seq++, samples * 1_000_000L / rate, frame);
                samples += frame.length / 2;
                socket.send(new DatagramPacket(packet, packet.length, peer, peerPort));
                sent++;
            }
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            // the socket closed by stop(), or the port failed: either way the streams end
        }
        if (running) {
            stop();
            ended.run();
        }
    }

    private void up() {
        byte[] buf = new byte[HEADER + MAX_FRAME + 64];
        long last = -1;
        try {
            MediaCrypt crypt = new MediaCrypt(keyUp);
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            while (running) {
                p.setLength(buf.length);
                socket.receive(p);
                // Only the control connection's address (PROTOCOL.md 4): a stranger's packet costs no work.
                if (!peer.equals(p.getAddress())) {
                    dropped++;
                    continue;
                }
                long seq = ByteBuffer.wrap(buf, 8, 4).getInt() & 0xFFFFFFFFL;
                int n = open(crypt, buf, p.getLength());
                if (n < 0 || seq <= last) {   // forged, damaged, a repeat or older than what was played
                    dropped++;
                    continue;
                }
                last = seq;
                port.write(buf, HEADER, n);
                played++;
            }
        } catch (SocketException closed) {
            // stop()
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            if (running) {
                stop();
                ended.run();
            }
        }
    }

    /** One sound frame as its datagram: the header of PROTOCOL.md 4 (kind 2, one shard, D = 0), then it sealed. */
    static byte[] packet(MediaCrypt c, int seq, long ptsUs, byte[] frame) throws GeneralSecurityException {
        int len = frame.length + MediaCrypt.TAG_BYTES;
        byte[] packet = new byte[HEADER + len];
        ByteBuffer.wrap(packet).put((byte) KIND_AUDIO).put((byte) 0).putShort((short) 0).putShort((short) 1)
                .putShort((short) 0).putInt(seq).putInt((int) (ptsUs & 0xFFFFFFFFL)).putInt(len).putShort((short) 0)
                .putShort((short) 0);
        byte[] sealed = c.seal(KIND_AUDIO, seq & 0xFFFFFFFFL, MediaCrypt.aad(packet, 0), frame);
        System.arraycopy(sealed, 0, packet, HEADER, sealed.length);
        return packet;
    }

    /**
     * Opens the sound datagram in {@code buf} ({@code length} bytes) in place: the frame's length, its bytes from
     * {@link #HEADER} on, or -1 for anything that is not a whole sealed sound frame under this key. Redundant copies
     * after the frame (flags bit5) are left unread.
     */
    static int open(MediaCrypt c, byte[] buf, int length) {
        if (length < HEADER + MediaCrypt.TAG_BYTES || (buf[0] & 0xff) != KIND_AUDIO) return -1;
        ByteBuffer h = ByteBuffer.wrap(buf, 0, HEADER);
        if (h.getShort(2) != 0 || h.getShort(4) != 1) return -1;
        long seq = h.getInt(8) & 0xFFFFFFFFL;
        int len = h.getInt(16);
        if (len < MediaCrypt.TAG_BYTES || len > length - HEADER || len > MAX_FRAME) return -1;
        return c.open(KIND_AUDIO, seq, MediaCrypt.aad(buf, 0), buf, HEADER, len);
    }
}
