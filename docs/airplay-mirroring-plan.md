# Showing the phone's screen on an AirPlay TV: a plan

Built (2026-12): `ScreenCapture`, `AirPlayScreen`, `AirPlayMirror`, `AirPlayLegacy`, `FairPlay`, `AirPlayStills`; checked against fake TVs in the JVM tests only, not yet on a real TV. What follows is the plan as it was. The phone already pairs with AirPlay 2 TVs (`Hap`, `Srp`, `Tlv8`, `AirPlayConn`, `AirPlayPairings`)
and plays videos and links on them (`AirPlayPlay`). Its screen still reaches only Luch's own receivers (`Sender`,
`MirrorSession`). This note covers what screen mirroring to an AirPlay TV would take, so it can be planned. luchd
(luch-linux `luchd/src/airplay/screen.rs`) and the Mac (`LuchTV/AirPlay/AirPlayMirror.swift`, `AirPlayScreen.swift`)
already do it, and the phone would follow them.

## What luchd's screen.rs does

It follows the "HAP profile" of tvpipe's sender spec:

1. **The link.** `/info`, then the pairing, then every RTSP message sealed (`session.rs` `link`). The phone already
   has this step.
2. **The session.** `SETUP` with `isScreenMirroringSession` and NTP timing on a port of ours, so the TV asks our clock.
   Then the events connection, `GET /info` again for the TV's screen size (`displays`), and `RECORD`.
3. **The streams.** `SETUP` of the sound (type 96: ALAC, our ChaCha20 key in `shk`) and of the picture (type 110),
   which answers with a TCP port.
4. **The picture** goes over that TCP connection. Each frame has a 128-byte header. A codec packet (avcC or hvc1)
   goes before each new SPS/PPS. Every access unit is sealed with ChaCha20-Poly1305 under a key from the pairing's
   secret (`DataStream-Salt<id>`), with the header as the AAD. A heartbeat goes every second and `POST /feedback`
   every 2 s.
5. **The sound** goes as RTP to the TV's data port, sealed as AirPlay 2 audio is, with a sync every second.
6. **Timing.** Every picture and sound is stamped with its capture time on our NTP clock, plus the lead of a latency
   profile (`Latency::pick`: low 40/50 ms, normal 75/85, wireless 100/170; an LG TV with sound gets 300 for both).

With the HomeKit pairing, the picture's key comes from the pairing. An Apple TV 4K, LG and Samsung TVs take it that
way, so **no FairPlay is needed for AirPlay 2 TVs**.

FairPlay is needed only for TVs of the **old way**: an Apple TV 3, or a projector's or Android TV's AirPlay receiver
(XGIMI), which has no HomeKit pairing and announces FairPlay SAP. These TVs get the same session with what FairPlay
gives (`session.rs` `legacy_link`, `fairplay.rs`):

- `POST /fp-setup` m1–m4;
- `ekey`, `eiv` and `et` 32 at the session's root;
- the RTSP left plain;
- the sound under AES-128-CBC;
- the frames under one AES-128-CTR keystream.

The XGIMI's RTSP listens on 7001, and the TV insists on FairPlay.

The same session also carries **photos as stills** on TVs without `PUT /photo` (`still.rs`, the Mac's
`AirPlayStills.swift`). A photo becomes one H.264 IDR picture, encoded once as two IDRs with different `idr_pic_id`s
that take turns (two IDRs in a row must not share an id). luchd sends it again on each keyframe request and every
10 s; the Mac also sends it three times in a row for XGIMI's decoder. The phone's photos to AirPlay 2 TVs are being
added by `PUT /photo` only (feature bit 1). Stills would come almost for free once the picture stream exists.

## Scope

- **In:** the phone's screen (MediaProjection and the encoder `Sender` already drives, from `EncoderLadder`) to a
  paired AirPlay 2 TV, picture first. Then the sound (AudioPlaybackCapture, from Android 10, as `AudioFeed` does for Luch receivers).
  Then stills for photos on TVs without `/photo`. Then the old way with FairPlay.
- **Out:** receiving AirPlay on the phone, DRM content, and AirPlay 1 slideshows.
- **Kept as it is:** the Luch protocol path. AirPlay is a fallback that is ranked below a Luch receiver, as on the
  computers.

## Pieces and estimate

The figures assume one person or agent working on JVM tests against a fake TV, as luchd and the Mac were done.

| Piece | Model | Size (Java) | Time |
|---|---|---|---|
| Session `SETUP`/`RECORD`, events, NTP timing server, `/feedback` | screen.rs 1–2, AirPlayMirror.swift | ~600 lines | 2 days |
| Picture stream: 128-byte header, avcC/hvc1 packet, ChaCha20 seal with the `DataStream-Salt` key, heartbeat; fed from the existing encoder | screen.rs 4, AirPlayScreen.swift | ~500 lines | 2 days |
| A fake AirPlay 2 mirroring TV in the JVM tests, and parity rows (the frame header, the stream key, the first sealed frame, byte for byte against luchd) | luchd `airplay/fake.rs`, the Mac's FakeAppleTV | ~400 lines | 1–2 days |
| Sound: verbatim ALAC (else PCM, `ct` 1, as luchd), RTP, sync packets, latency profile | screen.rs 5–6, AirPlaySound.swift, AirPlayRTP.swift | ~600 lines | 2–3 days |
| Photos as stills: one IDR per photo, sent in bursts and on keyframe requests | still.rs, AirPlayStills.swift | ~400 lines | 1 day |
| Old way with FairPlay: SAP m1–m4, `ekey`/`eiv`, the raw pair-verify where feature 27 is set (`hap.rs` `raw`; the stream key then hashed with its X25519 secret), AES-CBC sound, AES-CTR picture (a port of FairPlay.swift and its tables, with doubletake's vectors as tests) | fairplay.rs (~2500 lines with tables), FairPlay.swift + FairPlayTables.swift (~1250) | ~1500 lines | 3–5 days |
| UI: an AirPlay TV in the screen picker, its code prompt (already there for videos), stop and errors | `ShareActivity` / `StatusActivity` (MediaProjection consent), `Ways`, `ScreenAsk` | small | 1 day |

That comes to about **two weeks** for everything, or **about one week** for the picture alone to paired AirPlay 2
TVs (the first three rows and the UI).

## Risks and checks

- **Device checks.** None of this is proven until it runs on a real Apple TV, LG or Samsung TV and an XGIMI. The JVM
  tests against a fake TV only show that the bytes match luchd's. Old phones need the Android 5.0, 6.0, 7.0 and 14 emulators for the
  plain-Java parts (AGENTS.md).
- **Encoder output.** Some phone encoders put SEI or B-frames where an AirPlay TV's decoder refuses them. The Mac
  needed `H264.lowDelaySPS` and no SEI ahead of the slice for XGIMI.
- **Clocks and latency.** The phone's capture timestamps have to map onto the NTP clock the TV reads, or the picture
  stutters. luchd's leads are the starting point.
- **Battery and heat.** Sealing every frame in software is cheap, because ChaCha20 is fast without AES hardware. The
  encoder is the main cost, as with Luch receivers.
