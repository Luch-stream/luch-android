# Notes for contributors and coding agents

Luch is a low-latency screen receiver for Android TV and projectors (Android 5.0+, one APK). The sender is a separate project,
[luch-linux](https://github.com/Toxblh/luch-linux). The wire protocol is in [PROTOCOL.md](PROTOCOL.md): change both
sides together.

## Layout

- `android/app/src/main/java/ru/toxblh/luch/`: the receiver, plain Java. The APK's only libraries are AndroidX
  Media3 1.8 (ExoPlayer with HLS, DASH and Smooth Streaming; the last Media3 that runs on Android 5.0) for cast
  media (`MediaActivity`), and in the github and play builds Jellyfin's `media3-ffmpeg-decoder` (prebuilt FFmpeg
  sound decoders: DTS, TrueHD, AC-3 on TVs without the licence). F-Droid's build has no prebuilt native code, so not
  the latter. Android's MediaPlayer played neither DASH nor HLS in fragmented MP4 or with separate sound tracks.
  Mirroring decodes with MediaCodec itself and uses none of it.
  - `LuchService`: the always-on service; `ControlServer`: the control ports, plain 47800 (older senders, asked
    about every time) and TLS 47802 (pairing, PROTOCOL.md 3a).
  - `QuitReceiver`: "Quit Luch" (the last row of the phone's settings and of a TV's settings card, an action on the
    receiver's notification; a TV asks first, "Cancel" in focus, since one press of OK would switch the receiver off),
    as luch-linux's tray has it: the shows both ways end, the receiver stops, Luch's screens close; the receiver's
    switch is kept, so opening Luch, the tile or the next boot start it again, an app update does not (the `quit`
    mark, `Luch.setQuit`; cleared by any Luch screen opened (`QuitReceiver.TRACK`), by a boot, and by
    `LuchService.onCreate` whoever starts it; `BootReceiverTest`). Screens in another app's task (the share sheet's)
    close too (`QuitReceiver.TRACK`); `QuitReceiverTest` checks the steps' order against a fake. `ReceiverTile` (plain
    Java, JVM test): the receiver's tile is on only while the receiver runs, and a tap on it after a quit starts it.
  - Addresses of both families (PROTOCOL.md 1e, 2): `Address` (plain Java, JVM test against luch-parity's
    `spec/addresses.json`, copied into the test resources): links read and written (`host=[v6]`, no zone), which of a
    peer's resolved addresses is taken (`pick`: IPv4, global/ULA IPv6, link-local with its zone), the QR host
    (`qrHost`: IPv4, else a stable IPv6, never a temporary one; `Compat.lanHost` reads LinkProperties' flags), what
    limits count a peer by (`peerKey`: a global IPv6 by its /64), media only from the control address (`sameSource`).
    `DualStack`: the ports on `::` with IPv4 too. `SenderPath`: per control connection, the way to the links its
    sender serves (4a, 4b); a link-local IPv6 one goes through a relay on loopback (the player and HttpURLConnection
    take no zone), from the control connection's own address. `Address.order`: every address of a receiver worth
    trying, in order (own subnet's IPv4 first, a container bridge's left out; `pick` is its first), kept in
    `Luch.Receiver.addresses` (`Compat.nsdHosts`); `Link.race` connects to them as RFC 8305 says (250 ms apart, a
    refusal starts the next at once; `LinkRaceTest`). `Address.announce`: the spec's rule of what a receiver announces
    (NsdManager picks the interfaces itself here).
  - `Identity` (the TV's certificate, key in the keystore), `Pairing` (the code check), `Gate` (who is paired,
    refusal limits, guest mode; plain logic with a test clock), `PairPrompt` (the card in the corner),
    `MediaCrypt` (sealed frames). On-device: `PairingFlowTest` installs a `Gate` of its own; `TestSender` is a
    paired TLS sender by default.
  - `MirrorSession`: one session (UDP video and audio, decoding); `MirrorActivity`: its screen. `DecoderFailures` (plain Java, JVM test): when a decoder that keeps failing ends the session and is reported; a new surface is no failure (`MirrorStartTest.newSurfacesAreNotDecoderFailures`), and the count starts again after 300 pictures shown. `NoPicture` (plain Java, JVM test against luch-parity's `spec/no_picture.json`): sound and no video datagram for 5 s, said on that screen with the reason from `sender_stats` (PROTOCOL.md 4). Its sound is Opus
    (`OpusNative`, libopus in libluchaudio, or a MediaCodec decoder; fed in sequence by `sync/InOrder`;
    `OpusNativeTest` checks the former bit for bit against `tools/opus_vectors.sh`'s 5 ms packets) or raw PCM (`audio/pcm`), PROTOCOL.md 4, always played
    at pts + D by `sync/AudioPlayout`: D and the sender's clock from the arrivals (`sync/ArrivalSchedule`) without a
    group, the group's with one; `sync/Conceal` stands in for a lost frame with a fade; `AudioRed` reads and writes
    redundant copies of earlier frames, `sync/Copies` says which go in their frame's place; `AudioOut` is the track (resampled by `sync/Resampler` to an output that runs
    at another rate). All but `AudioOut` are plain Java with JVM tests (`ArrivalSimTest` against a drifting sender
    and a lossy path). `Caps.soundFormats` is what `hw.audio` lists (the status screen's "Sound format" puts PCM
    first). Measuring the sound: `AudioTap` (debug builds), `AudioQualityTest`, `tools/audio_check.py`, docs/audio.md.
  - Input to the sender (PROTOCOL.md 4i): `InputLink` (the grant, the sending thread), `InputWire` (the state and
    its datagrams), `KeyMap` (Android key codes as evdev codes, gamepad bits), `Touchpad` (touchpad gestures), `MouseBack` (the Back key
    many TVs' firmware makes of a mouse's right button, sent as that button); the last four are plain Java with JVM tests. `MirrorActivity` feeds them: a remote's keys stay on the receiver, only
    keyboards with letters, mice, devices with sticks and the touch screen go to the sender.
  - The phone obeying a TV's input as a sender (PROTOCOL.md 4i, "On the sender"): `SenderInput` (the hello's
    "input", the answer to `input_request`, the datagrams off the mirror's video socket), `InputWire.parse` and
    `InputTracker` (state to events as luchd's tracker; plain Java, JVM-tested against luch-parity's
    `spec/input.json`, copied into the test resources), `InputWords` (why a TV cannot control the phone; JVM test),
    `InputAsk` ("May <TV> control this phone?"), `ControlService` (the accessibility service that makes the gestures,
    Back/Home and typing; of the windows it reads only the focused text field), `ControlDisclosure` (what it does,
    before the settings: Play's prominent disclosure, docs/play-accessibility.md). Plain Java with JVM tests:
    `ControlPlan` (pixels, swipes, gathered scrolling), `ControlOwner` (which session has control), `KeyText` (keys
    as characters, US layout), `TextEdit` (a key applied to a field's text and selection).
  - The phone's camera and microphone for a computer (PROTOCOL.md 4q), the phone sending: `CameraSession` (who is
    asked, who may, what is answered), `CameraWire` (the messages, the choice of lens, size and codec, how far the
    frames are turned), `CameraConsent` (ask, start at once or never, per computer) and `CameraOut` (the sealed
    packets) are plain Java with JVM tests; `CameraSessionTest` is the fake computer, driven by protocol/examples
    and examples/camera_media.json as luch-linux's fake phone is. `CameraHost`, `CameraAsk` (the question and its
    notification), `CameraService` (the foreground service, types camera and microphone) and `PhoneCamera` (Camera2
    into MediaCodec, AudioRecord) are Android's side, not run by any test here.
  - `Nearby`: Bluetooth LE (the card, PROTOCOL.md 1c, and another TV's wake for a sender, 4l); `BleWake`: the
    wake request's checks, plain Java with a JVM test.
  - "Direct" (PROTOCOL.md 4m): `BleLink` (the L2CAP server whose PSM is in the card, each channel bridged to the TLS
    port and known there as its Bluetooth device), `DirectGroup` (the Wi-Fi Direct group), `Direct` (the answers,
    names and passphrases, the group's lifetime, who is asked; plain Java with a JVM test).
  - The system's media controls (Google TV's "Now playing", Assistant's "pause", "next", "rewind 30 seconds", the
    remote's media keys when the show's screen does not take them): every show screen (`MediaActivity`,
    `PhotoActivity`, `DocActivity`, `MirrorActivity`, `NowPlayingActivity`) has a `TvSession` (Android's own
    `MediaSession`, the video's too: Media3's would drive ExoPlayer past `MediaActivity.command`), one active at a
    time. `ShowNow` (plain Java, JVM test) says what each show looks like (title, the small line, art, state,
    position, actions) and turns each command into the message the remote's would be: `media_cmd` (seek, skip ±10 s),
    episodes' `media_go`, `photo_index`, `doc_page`; a mirror or sound only sends `media_key` to the sender's player
    (4d: pause pauses that player, never the stream; no absolute seek there, so no seek bar; stop is its stop too,
    as the remote's stop key there, Back ends the mirror); stop ends a video, photos or a document as Back does
    (without Back's second press: the remote's stop key there reaches the session). Play/pause is a toggle
    (`onMediaButtonEvent`). `ShowSessionTest` drives them through a MediaController and `cmd media_session dispatch`.
  - `DeviceState`: battery, cable, heat for `hw.device` and `stats`; its `Tell` says when `{"t":"device"}` goes to the
    connected senders (PROTOCOL.md 4e; the schema of that message is `protocol/schema/device.json`).
  - What cast media plays here (PROTOCOL.md 5, `hw.play`): `PlayCaps` (per codec the largest size at each rate,
    from performance points, measured rates or declared limits, hardware first and software as the fallback;
    `Learned` takes back a size and rate that dropped frames, per firmware), `PlayFacts` (what a playback really did:
    decoder, format, init time, frames dropped; when that lowers or raises the criteria), both plain Java with JVM
    tests; `PlayProbe` reads MediaCodecList into them, keeps what was learned and counts formats beyond the decoders
    (a metric, never a report); `CappedVideoRenderer` holds the player's tracks to the criteria. `MediaLink.choices`
    picks a source by them; a format beyond the decoders is `"why":"cannot_decode"` to the sender (4b).
  - `LowLatencyDecoder`: decoder setup; `Bench` and `Caps`: what the TV can do, sent in the welcome, which `Welcome` builds from
    plain values. What it sends must validate against `protocol/schema` (`WelcomeSchemaTest`, protocol/README.md):
    a new field goes into the schema with the code. `Av1`: AV1
    temporal units (PROTOCOL.md 4, video): the sender's key frames with the sequence header, what the decoder is
    given (no temporal delimiter, the last sequence header for a decoder made again); plain Java with a JVM test.
    `Av1MirrorTest` mirrors the AV1 bench clip and this device's own encoder through the receiver (no sleep key:
    fine alone on a phone).
  - `LatencyOverlay`, `LatencyPattern`: the latency lab's pattern over the mirror screen (PROTOCOL.md, section 4j);
    the layout and the QR code must stay the same as luch-linux's `luch-latency/src/pattern.rs` (`LatencyPatternTest`).
  - `Reports`: crash and error reports kept on the TV and handed to a sender that asks (PROTOCOL.md, section 6);
    `Log.e` keeps one too. `AutoReports` sends each to GlitchTip by itself in a build with a report DSN (on until
    turned off on the status screen; a crash on the next start; fingerprint = the report's signature, a repeat once
    an hour, 30 a day). No logs; `Reports.scrub` hides addresses and links: keep names out of anything added.
  - The log (PROTOCOL.md 6a): `Log` stands in for `android.util.Log` (the app's classes do not import Android's, so
    their lines also reach the file; don't add that import), `LogFile` (2 × 1 MB, a writer thread, a bounded queue
    that drops), `LogShare` (`{"t":"logs"}`, gzip in base64 parts). `ProblemReport` is the status screen's "Report a
    problem" (the log, `About`, kept reports; `Redact` hides addresses and names; `ReportProvider` shares the file).
    `ReceiverLogs`: the sender side of 6a, a phone showing its screen asks that receiver for its log over the same
    session (a new plain connection would show Allow on the TV, so other receivers are only listed). Its form is
    `ReportActivity`: "what went wrong?" and a big "Say it" first in the remote's focus (the system's speech-to-text
    activity, else its recognition service; where neither works, a ≤60 s AAC recording, the microphone asked for on the
    press). The recording goes to the developers only, inside the event: never into the zip that Share and Save hand
    out; it is deleted once sent, when the form closes and at the app's start, except inside a report kept to go
    by itself (`ReportQueue`, at most two weeks, deleted once delivered or given up). `VoiceReport.judge` tells a silent one
    apart: an Android TV feeds the remote's microphone only to its assistant. The report's id is made when the form
    opens. `ReportUpload`: Send, the report as one GlitchTip (Sentry) event with its files (any
    type, `ReportUpload.Attachment`) as base64 in `extra`, the report's id as its event id and its "report" tag (its
    number, `LUCH-` and 8 hex digits, finds it either way): GlitchTip drops Sentry `attachment` items and a repeated
    event id, both with a 200, so a try whose answer was lost and a try again are one event. The form shows the number with what is true of it (not
    sent yet, sending, not delivered yet, delivered, could not be delivered; never "attached" before it went). The
    event's id is the report's own at first, a new one after a send that may have arrived and was not delivered
    (cancelled, not kept, or sent again after delivery), so what is added is not dropped as a repeat. A send that fails other
    than by a refusal is kept: `ReportQueue` (plain Java, JVM test; luch-parity `spec/report_delivery.json`) in the
    app's files, the same event id on every try, pauses from 30 s growing to an hour, at once when a network comes up
    (`ReportDelivery`: its clock, the network callback, the app's start, a notification when it is delivered, delivered
    without some files, or given up), a 429's or 503's Retry-After kept, a 413 made smaller step by step (logs' ends,
    then the files inside it to luch-files, then no logs; a step with nothing to take goes on), a 4xx other than 408,
    425 refused, given up after two weeks; once the event is in, files that did not go are tried again on their own
    while luch-files takes them (2 h). At most 10 wait, each with 200 MB left on the disk. `tools/report_files.py LUCH-…` takes the files out again. The DSN (`BuildConfig.REPORT_DSN`): CI's
    `-PluchReportDsn=` (REPORT_DSN, GitHub and ALS), events as environment `production`; none given, github and play
    fall back to Luch's own as `dev` (app/build.gradle, luch-parity `spec/report_send.json`), never in a build for the
    instrumented tests; F-Droid's, or `-PluchReportDsn=` empty: nowhere, the form says so and makes the file. The plain-Java ones have JVM
    tests. Never log keys, tokens or passphrases: the log is handed to senders.
  - The phone as a sender: `Link` (its control connection: TLS with its own key `luch-sender`, paired once with the
    code the TV shows (`PairCode` takes it) and pinned in `luch_pins`; the plain port only for a TV that has no TLS
    and was never paired, its requests sent again until Allow on the TV). `Sender` shows the screen over it and seals
    its media over TLS. "Show on TV" in the share sheet: `ShareActivity` (which TV: `ReceiverChoice`, the only one at
    once, the last used on top; `ReceiverBrowse` when the receiver is off), `SharePlan` (what was shared → photo,
    media, doc, open_app, or the screen with the file opened here for office files), `ShareServer` (the files over
    HTTP with Range, to that receiver only), `CastService` (the show, its notification: photos and pages turned,
    pause, stop; a `MediaStyle` notification with a media session, so the lock screen and the system's media
    controls show it too: `CastNow`, JVM-tested, builds the same `ShowNow` as the TV's session; its `VolumeProvider` is
    the TV's volume once the TV told a level (the last asked only, on a thread of its own), so the phone's volume keys
    turn the TV's; Android 13+ draws the buttons from the session, so "Stop sending" is its custom action, and a
    locked screen that hides private content gets a public version without the file's name: `volume` to a receiver, and
    through `OtherLink` Cast's `SET_VOLUME` and DLNA's `SetVolume`/`SetMute`, AirPlay answers `no_volume`).
    `Sender.chooseCodec` picks the codec (AV1 only with a hardware encoder), `Sender.chooseSound` the
    sound's format (`AudioFeed`: Opus, or raw PCM in 5 ms frames). `Link`, `SharePlan`, `ShareServer`,
    `ReceiverChoice`, `Sender.frame`, `Sender.accessUnit`, `Sender.chooseCodec` and `Sender.chooseSound` have JVM tests.
  - TVs without Luch (as luchd reaches them, luch-linux docs/other-tvs.md): `OtherDiscovery` finds Google Cast and
    AirPlay TVs by mDNS and DLNA renderers by SSDP while a list of TVs is up; `OtherTv` is one way to one TV (made from
    its TXT or its description), `OtherTvs` lists the ways at one address as one TV, best first for the phone (Cast,
    DLNA, then AirPlay), and hides them where the TV runs Luch. A show to one goes through the same `CastService`
    session as to a receiver: `TvLink` is the connection, `Link` for Luch, `OtherLink` for the others, which takes
    Luch's `media`, `photo`, `media_cmd`, `photo_index` and `stop` and answers with `media_state`, `volume` and
    `stop` as a receiver would. Its ways: `CastV2` (CASTV2 over TLS, the Default Media Receiver; no Play Services),
    `Dlna` (SOAP AVTransport, polled; a Play answered 701 while the TV takes the link is asked again for 5 s), `AirPlayPlay` (AirPlay 2's play queue over the sealed connection after a
    pairing, else AirPlay 1's `/play`; no FairPlay: videos and sound only; `BPlist` writes and reads its bodies). An
    AirPlay TV that asks for a code (an LG, a Samsung) is paired as an iPhone pairs: `Hap` (pair-setup M1-M6 with `Srp`,
    transient where allowed, pair-verify, the sealed channel), `Tlv8`, `AirPlayConn` (one RTSP connection, sealed or
    not, and the events one); crypto from BouncyCastle's lightweight API (minSdk 21 has no X25519, Ed25519 or
    ChaCha20-Poly1305). `AirPlayPairings` keeps the phone's one identity and each TV's pairing, so the code is asked
    once; `PairCode` asks it (`AirPlayCodes`: 4 to 8 digits, never sent by itself); Settings forgets one. Photos to DLNA and AirPlay TVs are all JPEGs made here (`PhotoFit`, JVM test; `CastService.jpeg` with `fit`, `PhotoFitDeviceTest`): within 3840x2160 either way round, upright, sRGB, no Ultra HDR gain map, baseline, made before the SetAVTransportURI so the first request has a length, named `JPEG_LRG` alike in the DIDL-Lite and in `contentFeatures.dlna.org`, which a picture always says, with `transferMode.dlna.org: Interactive` (an LG webOS renderer showed black for a Pixel's original and asked for neither). `ShareServer.fetched` counts what the TV took of a link; `OtherLink.Diag` logs each picture's way, state and fetch, and 10 s after its Play keeps an error report (`photo_not_fetched`, `photo_cut_short`, `photo_not_shown`, `photo_error`; the TV's way and model, no names or links); none of fetching for AirPlay, whose `PUT /photo` carries the bytes from `ShareServer.readOwn`). Their volume is asked when the TVs page opens (`TvLevels`: Cast's
    RECEIVER_STATUS, DLNA's GetVolume and GetMute). Its screen goes to them through `ScreenCapture` (MediaProjection, the encoder of `Sender.ladder`, AudioPlaybackCapture; `ScreenFeed` is its plain core) into a `ScreenSink`, one per way, listed in `ScreenSinks` (one `register` line a way; `OtherTv.can` then says "mirror", `SenderService` routes a TV without Luch there; Luch stays first on a Luch receiver). AirPlay's is `AirPlayScreen` (luchd's screen.rs: `AirPlayMirror` the bytes, JVM-tested against luchd's and tvpipe's vectors; the old way `AirPlayLegacy` with `FairPlay`, port of fairplay.rs; photos as stills on TVs without `PUT /photo`: `AirPlayStills`, `AirPlayStill`, `StillEncoder`), tested against `FakeMirrorTv`. Miracast is two ways, both rows of the TVs page: on the network (`_display._tcp`, `OtherTv.mice`, sink `MiceScreen`: a plain invitation, then the PIN the sink shows asked through `Link.Ui.micePin` and `PairCode`; `MiceScreenTest` against `FakeWfdSink`) and over Wi-Fi Direct (the refresh's peers, `OtherTvs.direct`, no address, joined to the TV of the same name; sink `MiracastDirect` on `P2pRadio`, `ScreenSinks.radios`; its failure said by `MiracastWords` with the step codes). `ScreenSinks.pick` takes the screen's ranking (`Ways.screenRank`: Luch, Cast, MICE, Wi-Fi Direct, AirPlay, browser, DLNA); `MiracastRowsTest`. Pictures as stills over any open sink: `ScreenStills` (`AirPlayStills` is built on it). A presentation to a TV without Luch (luchd's album and deck, docs/other-tvs.md): `CastService.slides` draws the PDF's pages here (`PdfPages`, PdfRenderer) as 1920x1080 JPEGs with bars, made when first fetched and the next ones ahead (`Slides`, a port of present.rs's Slides with its test's vector). They go in the `doc` message as `pages` plus a black picture (`blank`); `OtherLink` shows them as photos, turns them by `doc_page` and blanks them, and says both back. The notification has Black screen / Show the page for every document. Files on a Miracast TV (`ScreenPlay`, OtherLink's player): photos and pages as stills, and a video or sound decoded here into the same stream (`ScreenMedia`: MediaExtractor on `ShareServer.sourceOf`, MediaCodec into a SurfaceTexture, GL into the encoder, sound through `PcmFit`, both on one `MediaClock`; Android 6+). For files they rank last (`Ways.rank`). An office file to a TV without Luch is the screen (`OtherTvs.listedForScreen`) with the file open in an app here, or the person is told no app opens it. docs/second-screen.md: what a second screen from Android can be.
    Google Cast's sink is `CastScreen` (Cast Streaming as luchd's tv/cast_stream and the Mac's CastMirror: `CastV2.launch` of the
    mirroring receiver, `CastOffer` OFFER/ANSWER, `CastStream` per stream with `CastCrypt` AES-CTR, `CastRtp`,
    `CastRtcp`; sound from PCM by `CastSound`, Android's encoders in `CastSoundCodec`), JVM-tested with luchd's
    vectors (`CastWireTest`, `CastStreamTest`) and against `FakeCastMirror` (`CastScreenTest`). Debug builds start one from adb (`CastScreenDev`, src/debug).
    All plain Java with JVM tests
    against fake TVs (`FakeTvs`: a TLS Chromecast with the test key `fake-cast.p12`, a renderer, an AirPlay TV, an
    AirPlay 2 TV that wants its code: `HapDevice` is its side of the pairing);
    luch-parity runs its scenarios through them too (`drivers/android`).
  - The phone's gallery: `GalleryPane` (day headings, albums, picking several, the TV chip, `SwipePager` full
    screen with what is on the TV: turns, play, seek, speed, sound, subtitles, slideshow), hosted by the phone's
    Gallery tab and by `GalleryActivity` alone. `GalleryStore` (MediaStore with the photo and video permission in the
    github and fdroid builds; only the system photo picker in the play build, which declares no such permission:
    `src/play`), `Thumbs` (the phone's own thumbnails, never sent). It feeds the share machinery: the first tap goes
    through `ShareActivity` (`CastService.share`, `EXTRA_TO` for the TV the chip names), the next ones over the same
    connection (`CastService.replace`, `turn`, `media`, `track`, `slideshow`), and `CastService.Now` with its
    watchers says what is up. Plain Java with JVM tests: `GalleryList` (order, albums, day rows), `GalleryShow` (the
    photos around the one tapped, at most `PhotoSession.MAX_ITEMS`; a video alone), `GallerySelection`, `MediaTracks`
    (a video's tracks and size from media_state), `PhotoView` (photo_view's zoom and the sums for drawing and decoding
    the part seen; `ZoomImage` draws it on both ends with BitmapRegionDecoder), `ImageTypes` (the welcome's
    image_types; `ImageProbe` decodes a HEIC and an AVIF sample on the receiver), `PhotoTurns` (which photo is up when the phone's and the remote's
    turns cross) and `GalleryFollow` (when the full screen view follows the TV). `GalleryCastTest` runs a show
    against this device's own receiver over loopback (the original byte for byte, the video at its size).
  - Still screens at the panel's resolution: a TV may draw its menus at 1920x1080 on a 3840x2160 panel, and the
    app's window then has only the menus' pixels. `PhotoActivity` and `DocActivity` draw the picture, the pointer and
    the ink (`SharpImage`, `InkView`: `SharpStill.Layer`) into `SharpStill`, a SurfaceView whose buffer has the
    panel's pixels, as a video does; the badge, the loading corner and a blank screen stay in the window over it.
    `Sharpness` (JVM test) decides the size, and `SharpStill.make` whether the SurfaceView is made at all (nowhere
    else does the window change): Android 8+, a mode at least 1.25 times the menus each way, not a low-RAM device and
    at least 2.5 GB of `MemoryInfo.totalMem` (a 3 GB TV; at 4K it holds about 300 MB at its peak), the GPU's textures
    big enough. A Java failure while drawing goes back to the window's size for the process; a first frame whose
    buffer reads back black (PixelCopy), or a process that died before that check, for the firmware (prefs
    `sharp_still`). Whether a TV shows the extra pixels is its composer's call: a SurfaceView it composes on the GPU
    under `max_graphics` 1920x1080 gains nothing (`SharpStillTest` fakes the case with `wm size`; on a TV compare
    `dumpsys SurfaceFlinger`). PDF pages are rendered on the document's worker (`PageRenders`, JVM test: the last asked is
    put up, a redraw for another scale keeps a turn in flight). The mirror's and the video's ink stay
    in the window.
  - Two faces: `DeviceClass` (TV, phone, tablet; JVM test) decides. A TV gets `StatusActivity`'s receiver-first
    screen for the remote (`tvTop`, the panel on the right scrolling alone); a phone or tablet its home of three
    pages under a bar or rail (`phoneShell`: TVs, Gallery, Settings; the receiver is in Settings). Each TV on the TVs
    page says how it is reached and what that can do (`Ways`, JVM-tested; `WayViews`), with "Other ways…";
    under it its volume and battery (`TvLevels`: a probe when the page opens, then what a show hears; PROTOCOL.md 4e,
    JVM-tested against luch-parity's `spec/levels.json`, copied into the test resources);
    `WaysScreenTest` checks it. `Ui` holds the
    palette, dark or light (`Ui.theme`, the "look" setting; a TV and the picture screens are always dark).
    `GalleryUxTest` checks both on an emulator of each kind.
- `android/app/src/androidTest/`: on-device tests; `MirrorStartTest` plays the sender over localhost.
- `SoakTest` (on-device, only when asked): long and repeated sessions for profiling and leak hunting, e.g.
  `adb -s <emulator> shell am instrument -w -e class ru.toxblh.luch.SoakTest#mirrorCycles -e soak mirror -e cycles 50
  -e dump 1 ru.toxblh.luch.dev.test/androidx.test.runner.AndroidJUnitRunner` (also `mirrorLong` with `-e minutes`,
  `mediaCycles`, `photoCycles`, `docCycles`). It logs heap, native heap, PSS, fds and threads under the tag LuchSoak;
  `-e dump 1` leaves heap dumps in the app's files for `run-as`.
- `tools/testsend.py`: a test sender (ffmpeg's test pattern) for checking a receiver by hand.

## Build and test

- Any JDK runs `./gradlew`: Gradle itself, javac and the tests run on JDK 17 (`gradle/gradle-daemon-jvm.properties`,
  the `java.toolchain` in `app/build.gradle`). A JDK 17 on the machine is used (CI and F-Droid have one); without one
  Gradle downloads Temurin 17 once into `~/.gradle/jdks`. `./gradlew updateDaemonJvm --jvm-version 17` renews the links.
- Three builds (product flavors): `github` updates itself from GitHub releases, `fdroid` and `play` never do
  (`BuildConfig.SELF_UPDATE`; the install permissions are only in `src/github`). See [docs/updates.md](docs/updates.md).
- `cd android && ./gradlew assembleFdroidRelease`: unsigned, as F-Droid builds it; `assembleGithubRelease
  -PluchDebugSign` signs with the debug key.
- `tools/check_16kb.sh <apk>...`: every native library of every ABI loads with 16 KB pages (LOAD segments aligned to
  16 KB, zipalign -P 16); both CIs run it on the release APKs. libluchaudio links with `-z max-page-size=16384`; a new
  native dependency must be aligned too (CameraX 1.4+, the jellyfin FFmpeg decoder are).
- `cd android && ./gradlew assembleGithubDevRelease -PluchDev`: the release as it ships (R8, not debuggable) but as
  `ru.toxblh.luch.dev`, signed with the debug key, so `adb install -r` puts it over the `-PluchDev` debug build
  (`app/build/outputs/apk/github/devRelease/`). Measure latency and CPU with it: on a slow TV the debuggable build
  is several times slower. `BuildConfig.DEBUG` is false there (no `AudioTap`, no `audio_quantile`).
- `ANDROID_SERIAL=<emulator> ./gradlew connectedGithubDebugAndroidTest` on an Android TV emulator (API 34
  `android-tv;arm64-v8a` works on Apple Silicon). **Always set `ANDROID_SERIAL`**: Gradle otherwise runs the tests on
  every connected device, including a real TV on `adb connect`.
- On a real TV run single classes only (`-Pandroid.testInstrumentationRunnerArguments.class=ru.toxblh.luch.MediaCastTest`,
  with `-PluchDev` when a release is installed): `MirrorStartTest` presses `KEYCODE_SLEEP`, and on some projectors (XGIMI)
  that is standby with Wi-Fi off, so adb over the network is gone until someone turns it back on.
- Fix a bug test-first when you can: a failing `androidTest` that shows it, then the fix.

## Things that are easy to get wrong

- The emulator's decoders are software ones. Tests there show behaviour, not latency; latency needs a real TV.
- The mirror screen can be stopped and started again by the system (the TV waking up, its lock screen passing):
  `MirrorActivity` gives a stopped screen a second to come back before the session counts as closed, and
  `MirrorSession` makes the decoder again on a new surface.
- A show's start wakes the TV (`Wake`, from `MirrorSession` (not a later start on the same connection),
  `ScreenOpener.begin` and `PairPrompt.ask`'s questions; not a stranger's pairing card): a wake lock with
  `ACQUIRE_CAUSES_WAKEUP`, since a screen's `setTurnScreenOn` leaves a dream over it on some TVs, does nothing before
  8.1 and an `open_app` has no screen of ours. On a box on a TV's HDMI input the wake-up from sleep is what makes the
  system send CEC One Touch Play (AOSP from 12, vendors before; an awake or dreaming box sends none); an app cannot send CEC (`HDMI_CEC` is signature). `HdmiCec` (JVM
  test) tells a box from a TV by `ro.hdmi.device_type`/`ro.hdmi.cec_device_types` and reads CEC's switch where an app
  can (`hdmi_control_enabled`, up to Android 12L); off: `StatusActivity` says once where to turn it on.
  `ShowWakesTest` presses the sleep key: emulators only.
- Android 14 NSD needs a service name unique on the device, hence `<name> · Luch`.
- Bringing up a show's screen from the background needs "display over other apps":
  `appops set <package> SYSTEM_ALERT_WINDOW allow`, with the package of the build installed (`ru.toxblh.luch`, the
  `-PluchDev` one `ru.toxblh.luch.dev`; `ScreenOpener.adbLine` uses `BuildConfig.APPLICATION_ID`). Every show's
  screen goes through `ScreenOpener` (`ScreenPlan` decides, JVM-tested): always `startActivity` (a screen left in the
  background by Home is not on the screen), a check that the screen came to the front, again each second, then at
  6.5 s `screen_not_shown` to the sender, toasts, and the show kept a minute for `StatusActivity.onResume` to open.
  The permission alone exempts the app from the background-start limits (Android 15's "visible overlay window" rule is
  for starting foreground services, not activities); the black plate that goes up with the start is only UX, saying
  who shows what while a slow screen comes, and goes when it is up, when the show is said not shown, or after 4 s. A
  screen's ready, and anything it says before it is in front (`UntilShown`: doc_ready, media_state), waits for it;
  the player times its load only with a surface. open_app has its own slot (`OpenAppActivity`, singleInstance): it
  never cancels a show's plan. A new show screen calls `ScreenOpener.resumed`/`stopped` in onResume/onStop.
- Never put real hostnames, IP addresses or user names in screenshots, docs or tests: use `Living room TV`,
  `Linux Laptop`, `192.168.1.x` (the status screen has a demo mode: `--ez demo true`).

## Older Android

One APK from Android 5.0: calls newer than that go through `Compat` or a `Build.VERSION.SDK_INT` check, and
Android 8.0+ takes the same paths as before. What is worse on older versions is announced in the welcome
(`Caps.limits`). Before adding a call, check its API level (`./gradlew lintGithubRelease`); test on the 5.0, 6.0, 7.0
and 14 emulators: [docs/older-android.md](docs/older-android.md).

## Parked work that needs hardware

Some Luch work is parked until someone with the device does it and verifies it live: game consoles as a source on a
receiver (Xbox, PlayStation, Switch), and features built but never checked on real TVs, GPUs and phones. See
https://luch-stream.github.io/integrate/needs-hardware/. Don't start it unless the person you work for has the
device; never claim it works without the live checks listed there.
