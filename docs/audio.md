# Sound on the Android receiver: how it is played, and how it was measured

The wire format is in [PROTOCOL.md](../PROTOCOL.md), section 4 (audio, redundancy, playout, sound stats). This page is
why the receiver plays sound the way it does, what other game streamers do, and the numbers.

## What was wrong (December 2026)

Read from the code, then measured (below):

- **Nothing followed the clocks.** The sender's crystal and the TV's DAC differ by 20 to 100 ppm. Played "as soon as
  decoded" into a 20 ms track, the difference had nowhere to go: a fast sender filled the track and the non-blocking
  write cut the end off a frame without a fade; a slow one let it run dry. Each was a click.
- **Out of order was lost.** A packet older than the last one was dropped, and its place had already been stood in
  for. Wi-Fi reorders packets; under netem-like jitter of ±10 ms nearly a third of the frames went that way.
- **The buffer sawed.** It grew 10 ms on each underrun and shrank back after 10 s quiet: each resize was a jump in
  the sound, and an underrun came back once it was small again.
- **The Opus decoder lost packets silently.** When `dequeueInputBuffer` gave no buffer, the packet was not decoded but
  its metadata still went into the queue matched against outputs: every later chunk carried the previous packet's
  number and pts.
- **The decoder's delay was always 6.5 ms**, whatever the OpusHead said; libopus in RESTRICTED_LOWDELAY says 2.5 ms.
- **The phone's sealed OpusHead took a frame number** every 500 ms, so the receiver saw a lost frame twice a second
  and faded it out.
- **LOW_LATENCY was asked for and never checked**, and the track was a fixed 20 ms however large the mixer's burst
  (the TV emulator's mixer takes 1088 frames, 23 ms, at a time: a 20 ms track ran dry tens of times a second).

## How it plays now

All sound is played at `pts + D`: with a group by the group's playout (`sync/AudioPlayout`), without one by
`sync/ArrivalPlayout`, the same algorithm as luch-recv's playout (`playout.rs`) and the web receiver's:

- **Without a group** (`sync/ArrivalSchedule`) the sender's clock comes from the arrivals: the floor of
  `arrival − pts` per second, a line fitted over the last 30 s (its slope is the drift; within 2 ppm of the truth in the
  simulator). A floor that no packet comes within 2 ms of for half a second goes up to the least of them (a longer way
  for good), and comes down at once to any packet below it. D covers the larger of the 95th percentile of lateness
  above that floor over the last 2 s and, as WebRTC's NetEq keeps it, the 95th percentile of the latest arrival of
  each half second over 30 s (the fourth latest of 60), at most 30 ms; plus the output's path (`hearNs − now`: the
  track and what the platform reports behind it), the wait for copies and the decoder's lag (at most 50 ms) and 3 ms.
  It rises at once and falls by at most 1 % of the time passed (10 ms a second). Nothing is held: a late packet or a
  stall now and then is in too few half seconds to raise D, and is stretched over instead.
- **Keeping to D without a group** (`sync/ArrivalPlayout`): single frames dropped or repeated (at most 0.1 %, each
  spread over 20 ms by reading the sound a quarter frame faster or slower); later than D by a whole pitch period and
  1 ms, one period (10 to 15 ms) left out, cross-faded, at most every 100 ms (every 30 ms beyond 50 ms late: NetEq's
  "accelerate"); beyond 120 ms late a skip, cross-faded; over 20 ms early a fade out and silence. With nothing to play
  (a stall, or a loss with nothing after it yet) the sound is stretched a whole pitch period at a time (NetEq's
  "expand") and the frame still awaited is played when it comes, not dropped; what the stretch added is caught up by
  leaving periods out. The stretch is whole for 30 ms and silent by 90 ms, when the sound stops and starts again at
  D; within 40 ms (or one packet) of a start it fades out instead (the history then is the decoder's first
  milliseconds and the fade in). The gain moves 1/240 a frame at most: every start, stop, skip and fade takes 5 ms or
  more.
- **The track is kept full and never overfilled**: nothing is dropped for want of room, and its buffer is at least two
  mixer bursts when the system did not give the fast path.
- **Clock drift** (sender against TV, DAC against TV) is followed by dropping or repeating single frames, at most
  0.1 %, with a feed-forward of the drift already known (the arrival line's slope, the track's timestamps).
- **Out of order is put back in order**: raw PCM by the playout's queue, Opus by `sync/InOrder` in front of the
  decoder, which waits for a missing packet until its own deadline and no longer.
- **Loss**: redundant copies of earlier frames in each packet (`AudioRed`, flags bit5, only to receivers that list
  `hw.audio_red`): n−2 and n−4 with 5 ms frames, n−1 with the phone's 20 ms. What is still missing when its time comes is,
  with a group, the frame before it played backwards and faded out (`sync/Conceal`), the next faded in; without one,
  the sound before it continued a pitch period at a time and blended into the next. Raw PCM frames (960 bytes)
  are too large for a copy to fit a datagram: PCM has no repair.
- **Output**: the track opens at the output's own rate (44.1 kHz on some TVs, resampled by `sync/Resampler`, a 32-tap
  Kaiser sinc), so the fast mixer can take it; whether it did (`fast`), the burst and the route are logged.

## Measuring it

- `AudioTap` (debug builds, the `-PluchDev` one included) copies everything written into the track into
  `files/audio-tap.wav` while `files/audio_tap_on` exists:
  `adb shell run-as ru.toxblh.luch.dev touch files/audio_tap_on`.
- `AudioQualityTest` (androidTest, skipped unless `audioSeconds` is given) sends a 997 Hz sine at −12 dBFS from a
  sender whose clock runs `driftPpm` fast, over a path that loses `lossPct`, holds packets `delayMs` ± `jitterMs`
  (uniform, so they reorder: netem's `delay 5ms 10ms`), raw PCM or libopus 5 ms packets (`tools/audio_check.py opus`,
  then `adb push` to `/data/local/tmp/luch-sine.opus`), with `red` 1 for copies. It turns the media volume to zero for
  the run and logs the session's `audio` stats.
- `tools/audio_check.py check tap.wav` counts discontinuities: per 1 ms block a fitted sine; a phase jump over 0.2 rad, a
  dip over 1 dB, or THD+N 20 dB over the file's floor is one, joined blocks are one event. The playout's single-frame
  slips (0.13 rad at 997 Hz, the mean of two frames at the join) are recognised and counted apart. `selftest` checks it
  against cuts, concealed frames, underruns and 0.1 % slips.

```
ANDROID_SERIAL=<emulator> ./gradlew connectedGithubDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=ru.toxblh.luch.AudioQualityTest \
  -Pandroid.testInstrumentationRunnerArguments.audioSeconds=600 \
  -Pandroid.testInstrumentationRunnerArguments.audioFormat=opus \
  -Pandroid.testInstrumentationRunnerArguments.red=1
adb exec-out run-as ru.toxblh.luch cat files/audio-tap.wav > tap.wav
tools/audio_check.py check tap.wav
```

## Results

On the Android TV 14 emulator (x86_64, 48 kHz output, 1088 frames a burst, no fast path), `AudioQualityTest` with
the sender's clock 200 ppm fast. "Lossy" is 1 % loss and 5 ± 10 ms (packets reorder); "drift" is no loss and 2 ms
flat. Before is `main` at the start of this work; after is this branch. Clicks are `audio_check.py` discontinuities
(single-frame slips counted apart: they are the drift being followed).

| run | clicks/min | stood in for (lost on the path) | underruns | resyncs | arrival to ear, ms |
|---|---|---|---|---|---|
| PCM, drift, before | 5.2 | 0 (0) | 60 | | 88 |
| PCM, drift, after | **0** | 0 (0) | 0 | 1 (start) | 147 |
| PCM, lossy, before | 2036 | 17253 (579) | 71 | | 95 |
| PCM, lossy, after | 116 | 585 (579) | 1 | 21 | 195 |
| Opus, lossy, before | 2099 | 17250 (579) | 48 | | 116 |
| Opus, lossy, after | 140 (118 in the first 215 s) | 3035 (579) | 8 | 38 | 418 |
| Opus + copies, lossy, 10 min, after | **1.0** | 14 (1188; 1192 played from copies) | 1 | 18 | 176 |

- Before, about a third of all frames were stood in for on a path that lost 1 %: reordered packets were dropped.
  After, PCM stands in for what was lost and nothing else; its remaining clicks are those frames (PCM has no copies).
- With copies, of 1188 lost packets 14 were still missing at their time: 1 click a minute, all ten in the first
  40 s while D settled, or at a resync.
- The delay is higher. Most of it is the emulator's output: two 23 ms bursts of track and ~90 ms the platform reports
  behind it (≈ 130 ms of the 147 on a clean path); on the TV it is what its own timestamps say. The rest is D
  covering the jitter (±10 ms) and, for Opus, the decoder.
- The host was overloaded (load 30 to 70 on 15 cores, other agents' builds): in the Opus lossy run the emulator's
  software Opus decoder fell 110 ms behind at minute four, D followed it to 428 ms, and most of that run's clicks
  are from then. Since then what D adds for copies and the decoder is capped at 50 ms (not yet measured again).
- In the simulator (`ArrivalSimTest`, 10 minutes, ±20 ms jitter, 1 % loss, sender +200 ppm, DAC −100 ppm): no
  resync, no underrun, nothing late, exactly the lost frames stood in for, the drift seen within 2 ppm.

**Again on a quiet host** (load under 8 at each start, nothing else heavy), after the 50 ms cap and after a
missing Opus packet is waited for only as long as D's lateness allows (before, waiting to its play time held
every packet behind it and then flooded the decoder). "Beyond the output" is arrival to ear less the emulator's
own output path (`output_ms`, ≈ 135 ms here): what compares with the other receivers.

| run | clicks/min | stood in for (lost) | resyncs | arrival to ear p50 | beyond the output |
|---|---|---|---|---|---|
| PCM, drift | 0.8 | 0 (0) | 5 | 145.6 | **10.6** |
| Opus, lossy | 114 | 580 (579) | 2 | 156.8 | **22.1** |
| Opus + copies, lossy | 0.8 | 3 (579; 579 from copies) | 7 | 179.6 | **45.2** |

The lateness quantile, Opus + copies, lossy (5 min each):

| quantile | clicks/min | resyncs | target_ms | beyond the output |
|---|---|---|---|---|
| p99.5 | 3.4 (0.8 after the wait fix) | 23 (7) | 189.2 (184.9) | 50.0 (45.2) |
| p99 | 0 | 4 | 182.8 | 42.8 |
| p95 | 0.4 | 6 | 183.2 | 43.0 |

The quantile moves D by 2 to 7 ms here, within the runs' noise: over ±10 ms uniform jitter p95 and p99.5 differ by
under a millisecond, and the term that sets D is mostly the worst lateness of the last half second (21 to 30 ms
against a quantile of 15 to 16). Beyond the output, with copies, D is that (≈ 25), the wait for a copy and the
decoder (≈ 24, the n−4 copy comes 20 ms after its frame), and 5 ms of margin and headroom; without copies it is
22 ms. The clicks left are D's rises (each a resync with a fade) and, without copies, the lost frames.

**What D covers beyond the quantile**, 10 minutes each (PCM 5), quiet host, p95, with D's rises taken as whole pitch
periods (`sync/Stretch`). "Worst of 0.5 s" was the rule above; "late held" is the other receivers' (a packet later
than the quantile raises D to its lateness for 60 s, then 1 ms a second); "nothing" is the quantile alone.

| run | nothing: clicks/min, beyond the output | late held 60 s |
|---|---|---|
| Opus + copies, lossy | **0** (0 resyncs, 2 stretches), **40.3 ms** | 0.3, 43.7 ms |
| Opus, lossy | 116 (= the 1188 lost frames), **20.0 ms** | 116, 22.1 ms |
| PCM, drift | 0.6 (3 packets later than D), **7.3 ms** | 0.4, 15.2 ms |

On this steady path the quantile alone is as clean and 2 to 8 ms shorter. When the jitter grows, though (2 to
25 ms, the JVM simulator), the quantile alone lags behind it for seconds: 10 rises, 6 resyncs, 135 frames late,
against 1 rise, 0 resyncs and 4 late with the hold. Clicks first: the hold was the default then, as on the other
receivers (since replaced without a group: below). The PCM drift run's earlier clicks (0.8 a
minute, 5 resyncs; 0 in the run before) were D's small rises for the worst of the last half second, each a fade, and
one step down after the start: neither the 50 ms cap nor the Opus wait (both Opus only). With rises as stretches and
a step only past 100 ms, it has no resync left. Heavy loss without jitter (5 % and 10 %, the JVM
simulator) never stalls: a lost frame takes its own length, so the regulator is never at its cap.

Not yet measured on a real TV.

**Without a group, since December 2026: no holds, stretches and catch-ups.** A Mac sending over Wi-Fi stalled for
40 to 80 ms every 0.3 to 1.2 s and for 150 to 250 ms every 10 to 20 s, then sent all it kept at once. Holding each
stall's length for a minute (the step before this) played the stalls through at 250 to 300 ms of delay; without it,
each ran the sound dry. Now D is NetEq's target capped at 30 ms (above), and what a stall leaves is stretched over
and caught up, as luch-recv and the web receiver do (verified there on real hardware). In the JVM simulator
(`SoundCheckSimTest.aWifiThatStallsPlaysWithoutAClickAtALowWait`: 60 s of a 997 Hz tone, that Wi-Fi with 4 ms on
the way, PCM in 5 ms packets and Opus in 5, 10 and 20 ms through `InOrder`, seeds 5 and 6, the track 20 ms with a
5 ms burst and 10 ms behind its timestamps): no click (a sample off the tone's course by −30 dB), every gap soft (the
long stalls only: 3 to 4 of 75 to 80 stalls), the track never dry, no resync; arrival to the ear p50 72 to 75 ms, p99
93 to 101 ms, of which about 35 ms is the simulated output; D 66 to 67 ms (30 of it the network's). A single 300 ms
stall is stretched over and fades out once, and D a few seconds after is what it is without it. Heavy loss without
jitter (5 % and 10 %) never runs dry; a lost frame with nothing after it yet is first waited for (stretched), then
concealed, and the regulator is at its cap for a while after each (1 to 17 % of the loop's passes), as on luch-recv.

**On a real TV: the XGIMI MoGo 4 Laser (December 2026).** Android 14 (MStar m7332, a 32-bit process on a slow
CPU), built-in speaker, a fast track (18 ms bursts), luchd's 440 Hz tone over Wi-Fi in 5 ms packets. The first runs
of the `-PluchDev` build heard the sound 300 ms and more late. What was wrong, in the receiver:

- `audioLoop` was one method of 17 074 instructions, over ART's compiler limit ("Method exceeds compiler instruction
  limit"): it ran interpreted. It is now `MirrorSession.SoundLoop`, a method a step.
- The socket was read by the thread that decoded and played, so a packet that came while it worked was stamped
  late: the jitter D covers read 130 to 300 ms, and a backlog it could not clear raised the arrivals' floor until the
  sender's clock read the fit's −999 ppm limit. A receiving thread (`luch-audio-rx`) now stamps each packet as it
  comes: the jitter reads 2 to 10 ms, the sender's clock 1 to 8 ppm.
- Every MediaCodec call waits for the codec's looper: over half the audio thread's time. The Opus decoder now has a
  thread of its own (`luch-audio-decoder`). All three run at URGENT_AUDIO.
- Each underrun grew the track's buffer 10 ms, up to 200 ms, and it came back a step only after 10 s quiet: 20 to
  144 ms in half a minute. Now at most 20 ms above the start, back a step after 3 s (`sync/TrackBuffer`); an underrun
  beyond that is the playout's to stretch over, once, where a larger buffer costs its length for the rest of the
  session.
- In a debug build the concealment's pitch search took about 10 ms of this CPU and ran for every 10 to 15 ms period
  stretched; it is now searched once a run of concealment. A debug build is still several times slower here than a
  release one (ART's debuggable mode): the numbers below give both.

| 120 s, Opus / PCM | D at the end (max), ms | output path, ms | jitter, ms | underruns | buffer max, ms | stretched | resyncs |
|---|---|---|---|---|---|---|---|
| debug, before | 285 (307) / 158 (218) | 202 / 154 | 116 / 20 | 24 / 11 | 110 / 70 | 1800 / 31 | 21 / 1 |
| debug, after | 178 (218) / 149 (187) | 154 / 135 | 9 / 11 | 138 / 59 | 40 / 40 | 587 / 108 | 6 / 0 |
| not debuggable, before | 159 (255) / 149 (150) | 134 / 135 | 16 / 11 | 10 / 0 | 60 / 20 | 96 / 8 | 2 / 0 |
| not debuggable, after | 152 (198) / 147 (169) | 135 / 133 | 9 / 8 | 3 / 0 | 30 / 20 | 12 / 37 | 0 / 0 |

The floor is the output's path: the track's timestamps put the speaker 113 to 115 ms behind the mixer (the HAL says
99 ms, `dumpsys media.audio_flinger`), and 20 ms of track on top. D of 60 to 80 ms, as on a desktop receiver, is
not to be had on this route; D sits 12 to 17 ms above the path (jitter, decoder, 3 ms margin). Not yet checked
against the speaker with a microphone.

**Below the mixer: AAudio.** The track already reports the low-latency mode (20 ms used of a 144 ms buffer), so the
113 ms behind the mixer are the HAL's own, which no AudioTrack option takes off. Only MMAP, where the audio service
writes into the HAL's buffer itself, skips them. Every build carries `libluchaudio` (`src/main/cpp`, AAudio
through `dlopen`, as the APK runs from 5.0) and `AAudioSink`, and by default sends the sound to a shared low-latency
AAudio stream where the system says that stream is MMAP; otherwise (no MMAP, not told, Android before 8, no library)
the AudioTrack, as before. `adb shell setprop debug.luch.audio_out` picks for a test: `audiotrack`, `aaudio-shared`
(kept without MMAP too) or `aaudio` (exclusive; a stream the system shares instead is closed). The log's
"audio track:" line says what was granted (sharing, MMAP, burst). The playout and its D are the same on both: the
output path comes from the stream's own timestamps (`AAudioStream_getTimestamp`).
Unlike an AudioTrack, an AAudio stream does not follow a route change (headphones, Bluetooth or HDMI-ARC plugged
in or out): it goes DISCONNECTED and its writes fail. The sound loop sees the failed write or the state (asked every
50 ms) and opens the output again as at the start, with a fresh clock, buffer and playout (D learnt again); the wait
between reopens doubles from 250 ms, and after three AAudio failures in a session the AudioTrack is used for the rest
of it (`OutputRecovery`; the stats' `output_reopens`).

Measured on the MoGo 4 (2026-12-04, the devRelease build, a 440 Hz tone from luchd on Wi-Fi, 2 minutes each):

| Output | D, Opus | D, PCM | Output path | Underruns |
|---|---|---|---|---|
| AudioTrack | 154 ms | 147 ms | ~136 ms | 2 / 0 |
| AAudio shared, MMAP (burst 384 frames) | 67 ms | 64 ms | ~53 ms | 0 / 1 |

Exclusive is refused there: the HAL's MMAP buffer is not shareable ("exclusive FD cannot be used by client" in
`AAudioServiceEndpointMMAP`), so AAudio's service mixes into it for the app. The output path is the system's
timestamp, not yet checked against the speaker with a microphone. Release and F-Droid builds carry it too (F-Droid
builds it from source: its recipe needs `ndk: 27.1.12297006`).

## How others do it (November 2026)

Read from the source of Sunshine `738edb6` (host), moonlight-common-c `b618ef2`, moonlight-android `b48494c` and
moonlight-qt `a85f933` (clients), and ALVR `66ffca3` (PC to VR headset). Paths are in each project.

| | Sunshine → Moonlight | ALVR | Luch |
|---|---|---|---|
| Capture, Windows | WASAPI loopback, shared, event driven, F32 48 kHz; a virtual sink (Steam Streaming Speakers) made the default device so the host can be muted and offer 5.1/7.1 (`platform/windows/audio.cpp:395-403, 1119-1151`) | cpal over WASAPI loopback of the default output; mutes the endpoint while streaming (`alvr/audio/src/lib.rs:281, 318-338`) | WASAPI loopback, shared, event driven, F32 48 kHz (luch-win `win/audio.rs`) |
| Silence | nothing sent; or, if the client asks, one zero frame per wait timeout (`audio.cpp:580-583`) | nothing sent | zeros in 5 ms steps |
| Codec | Opus multistream, RESTRICTED_LOWDELAY, CBR; stereo 96 kbit/s; no in-band FEC, no DTX (`src/audio.cpp:52-132`) | none: raw 16-bit PCM, ~1.5 Mbit/s (`lib.rs:288-305`) | Opus RESTRICTED_LOWDELAY, CBR 128 kbit/s, or raw 16-bit PCM in 5 ms frames |
| Frame | 5 ms by default, 10 ms at low bitrate or a slow decoder (`SdpGenerator.c:506-541`) | one packet per capture callback (≈10 ms) | 5 ms (the phone: Opus 20 ms) |
| Loss | Reed-Solomon over blocks of 4 packets + 2 parity (`RtpAudioQueue.h:13-14`); an unrecoverable gap is libopus PLC (`AudioStream.c:163-168`) | none: a gap; the buffer is cut to one batch and cross-faded (`lib.rs:401-445`) | copies of n−2 and n−4 in each packet; what is still lost faded out and in |
| Jitter | none for packets in order; around a gap at most one FEC block, ~20 ms (`RtpAudioQueue.c:540-547, 604-621`) | the playout buffer itself | D from the 95th percentile of lateness, up to 100 ms |
| Playback | AudioTrack LOW_LATENCY, 2 frames (10 ms) (`AndroidAudioRenderer.java:104-148`); SDL 15 ms on desktop | AAudio LowLatency, 10 ms callbacks (`client_core/src/audio.rs:117-158`) | AudioTrack LOW_LATENCY at the output's rate, at least two bursts, kept full by the playout |
| Clock drift | decoded frames dropped while ≥ 40 ms waits (Android) or > 30 ms (desktop); a full queue is flushed (`AndroidAudioRenderer.java:191`, `AudioStream.c:151-155`) | refills to 60 ms after an underrun, trims back to 50 ms past 110 ms, every jump cross-faded (`lib.rs:421-472`) | single frames dropped or repeated, ≤ 0.1 %, from the arrivals' slope and the track's timestamps |
| A/V sync | none | none | optional (`sync`), and scheduled playout for groups |

## Decoding in the process

Opus is decoded by libopus 1.5.2 in libluchaudio (`src/main/cpp/opus/`, Xiph's release less its build files and
dnn/; fixed point and plain C, as Android's own libopus is built) on the audio thread, one call a packet
(`OpusNative`). MediaCodec's decoder took, for every 5 ms packet, a queue and a dequeue on each side, its own looper
and a binder call: in a sealed 1080p30 mirror on the TV emulator, most of the receiver's CPU. The sound is the same
(`OpusNativeTest`: the same packets through both; within 64 LSB, as an older Android's libopus may round otherwise;
on the TV emulator sample for sample), and each chunk carries the packet's meta MediaCodec's output did. MediaCodec
stays for an APK without the library and for a stream libopus is not asked to decode (a head other than mono or
stereo, channels other than the session's, a rate other than 48 kHz, at which Android's decoder decodes anyway).

## Still to do

- libopus PLC instead of the fade (MediaCodec cannot). libopus is in the APK now (below); its PLC is not used yet.
- A microphone check of the AAudio output path.
- The senders: luchd's capture (pipewiresrc on the sink's monitor, 48 kHz, pre-skip 120), the Mac's, Windows' and
  the browser's receivers: the same playout, copies and fades.
