# How it works

Luch ("ray" in Russian) turns an Android TV, a Google TV box or a projector into a screen your computer can cast
to, the way AirPlay and Chromecast work, but open and built for the lowest delay. This repository is the
**receiver** (Android). The sender for Linux is [luch-linux](https://github.com/Luch-stream/luch-linux).

- **Push, like AirPlay and Cast.** The receiver is always on and announces itself on the local network
  (`_luch._tcp`); a sender finds it and starts a session.
- **Latency like Moonlight.** UDP shards with no jitter buffer, a frame goes to the hardware decoder the moment it
  is complete and is drawn the moment it is decoded; lost frames are recovered with an IDR request; the decoder is
  set up with every known low-latency key and the display is asked for its game mode. On a projector with a MediaTek
  (MStar) chip, capture to decode takes about 13 ms with HEVC.
- **Knows its hardware.** After install it measures each hardware decoder (H.264, HEVC, VP9, AV1) and tells senders
  which one decodes fastest, along with sizes, frame rates, 10-bit, HDR and audio formats. Mirroring takes H.264,
  HEVC and AV1; AV1 is chosen wherever both ends have it in hardware and its decoder is not clearly slower (an Android
  phone with a hardware AV1 encoder, a Pixel 10 for one, sends its screen in AV1).
- **Works next to a VPN.** Everything goes over the interface the TV was found on, never the default route.
- **Small.** About 6 MB of memory when idle; no Google services, no analytics, nothing beyond the local network.

The wire format: [PROTOCOL.md](../PROTOCOL.md): discovery, the JSON control channel, the UDP media format, hardware
capabilities and the benchmark. The approach to low-latency decoding follows
[moonlight-android](https://github.com/moonlight-stream/moonlight-android) (GPL-3.0).
