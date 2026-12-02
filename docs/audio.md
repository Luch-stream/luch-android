# How game streamers send sound, and what Luch takes from them

Read from the source of Sunshine `738edb6` (host), moonlight-common-c `b618ef2`, moonlight-android `b48494c` and
moonlight-qt `a85f933` (clients), and ALVR `66ffca3` (PC to VR headset), November 2026. Paths are in each project.

## Side by side

| | Sunshine → Moonlight | ALVR | Luch now |
|---|---|---|---|
| Capture, Windows | WASAPI loopback, shared, event driven, F32 48 kHz; a virtual sink (Steam Streaming Speakers) made the default device so the host can be muted and offer 5.1/7.1 (`platform/windows/audio.cpp:395-403, 1119-1151`) | cpal over WASAPI loopback of the default output; mutes the endpoint while streaming (`alvr/audio/src/lib.rs:281, 318-338`) | WASAPI loopback, shared, event driven, F32 48 kHz (luch-win `win/audio.rs`) |
| Silence | nothing sent; or, if the client asks, one zero frame per wait timeout (`audio.cpp:580-583`) | nothing sent | zeros in 5 ms steps (luch-win, since bac8d1b) |
| Codec | Opus multistream, RESTRICTED_LOWDELAY, CBR; stereo 96 kbit/s (512 high quality); no in-band FEC, no DTX (`src/audio.cpp:52-132`) | none: raw 16-bit PCM, ~1.5 Mbit/s (`lib.rs:288-305`) | Opus RESTRICTED_LOWDELAY, CBR 128 kbit/s; or raw 16-bit PCM in 5 ms frames (`audio/pcm`), what the receiver lists first |
| Frame | 5 ms by default, 10 ms at low bitrate or a slow decoder (`moonlight-common-c SdpGenerator.c:506-541`) | one packet per capture callback (≈10 ms) | 5 ms |
| Loss | Reed-Solomon over blocks of 4 packets + 2 parity (`RtpAudioQueue.h:13-14`); an unrecoverable gap is played as libopus PLC (`AudioStream.c:163-168`) | none: a lost packet is a gap; the buffer is cut to one batch and cross-faded (`lib.rs:401-445`) | the frame before played backwards, faded out over 3 ms, then silence; the next faded in (`sync/Conceal`) |
| Jitter wait | none for packets in order; around a gap at most one FEC block, ~20 ms (`RtpAudioQueue.c:540-547, 604-621`) | the playout buffer itself | none |
| Playback | AudioTrack LOW_LATENCY, 2 frames (10 ms) (`AndroidAudioRenderer.java:104-148`); SDL 15 ms on desktop | AAudio LowLatency, 10 ms callbacks, refuses any other size (`client_core/src/audio.rs:117-158`) | AudioTrack LOW_LATENCY, 20 ms of the buffer used |
| Keeping latency down | decoded frames dropped while ≥ 40 ms waits (Android) or > 30 ms (desktop); a full 30-packet queue is flushed whole (`AndroidAudioRenderer.java:191`, `AudioStream.c:151-155`) | refills to 60 ms after an underrun, trims back to 50 ms past 110 ms, every jump cross-faded (`lib.rs:421-472`) | on an underrun the track buffer grows 10 ms, up to 200 ms, and **never shrinks** |
| Start | first 500 ms dropped (`AudioStream.c:258, 322-328`) | streaming starts before capture | first 500 ms dropped (taken from Moonlight) |
| QoS | DSCP CS6 / qWAVE Voice on the host; SO_PRIORITY 6 on the client socket | DSCP off by default | qWAVE Voice on Windows, DSCP 48 from Mac and luchd; nothing on the receiver's audio socket |
| A/V sync | none: each plays as soon as it can | none | optional (`sync`), and scheduled playout for groups |

## What this says about Luch

1. **The buffer that only grows is the problem seen on the Pixel.** One late packet makes the track 10 ms longer for
   the rest of the session; a phone on Wi-Fi ended at 90-100 ms (`audio_latency_ms` in its stats) where Moonlight
   stays near 10-40 ms. Every other player bounds it: Moonlight drops decoded frames over 40 ms, ALVR trims back to its
   target. Luch should grow on underruns as now, and **shrink a step back** after a quiet while (say 10 s without an
   underrun), never below the 20 ms start; and **drop** what arrives while the track is already over the target, as
   Moonlight does, rather than let the write sit in the buffer.
2. **Loss has no repair at all.** Sunshine's answer is cheap for audio: Reed-Solomon over 4 packets + 2 parity. A 5 ms
   Opus frame at 128 kbit/s is 80 bytes, so 50% overhead is 64 kbit/s, nothing next to the picture. Luch's packet header
   already has the parity-shard field ("0 for now; Reed-Solomon FEC later", PROTOCOL.md 4); audio is the place to start.
   What still gets lost should be concealed, not left as a click: libopus PLC needs libopus on the receiver (MediaCodec
   cannot), so a fade to silence over the missing 5 ms is the first step and PLC the second.
3. **Silence as zeros is right.** Neither Sunshine nor ALVR sends silence, and both clients then treat the gap as an
   underrun. Luch's Windows sender keeps the stream even (the Mac sends 20 ms frames continuously); keep it, and do the
   same in luchd if PipeWire stops delivering on idle.
4. **5 ms CBR Opus with RESTRICTED_LOWDELAY is what Sunshine does too.** Nothing to change; 128 kbit/s is above
   Sunshine's 96 for stereo, which is fine on a LAN.
5. **Small things to take:** SO_PRIORITY 6 (or the traffic class) on the receiver's audio socket, as Moonlight; a fade
   over any jump in the buffer (ALVR cross-fades every one), so a trim or a refill is not a click.
6. **Where Luch is ahead:** sealed audio (AES-GCM per frame, Sunshine uses AES-CBC per packet), one clock for picture
   and sound with an optional sync and scheduled playout across several receivers; neither project syncs at all.

## Order of work

1. Receiver: shrink back after a quiet while, and drop over the target (bounded latency) — small, and fixes what the
   Pixel shows.
2. Wire: Reed-Solomon 4 + 2 for audio, both sides (luchd, the Mac app, luch-win; the receiver).
3. Receiver: conceal a missing frame (fade first, libopus PLC later). The fade is done, for Opus and PCM alike.
4. Receiver: SO_PRIORITY / traffic class on the audio socket.
