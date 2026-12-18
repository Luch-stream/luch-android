# Phone calls on a computer

A phone that runs Luch can tell the computers its person chooses about its phone calls, and those computers can
answer, decline, hang up, dial and mute on it and take the voice over Bluetooth (PROTOCOL.md 4r), as a Mac does for
an iPhone. This page says what the Android app does for that, what a person has to do to set it up, which
permissions each build takes and why, what Google Play's policies ask for, and what has and has not been checked.
Nothing here has been submitted to Google Play.

## What it does (keep this true)

- Three settings per paired computer, `off` until the person chooses otherwise (`CallsConsent`): `notify` (the
  computer shows that the phone rings and may decline; `can` is `["decline"]`), `voice` (everything: answer,
  decline, hang up, dial, mute, and the voice over Bluetooth), `off`. The setting belongs to the certificate the
  computer paired with; forgetting the pairing forgets it.
- Only on a device with a modem that is not a TV (`Calls.supported`): elsewhere there is no row, no watching and
  nothing about calls in any welcome. `android.hardware.telephony` is declared not required, so TVs, boxes and
  tablets keep getting the app.
- Every paired computer over TLS reads its setting in `welcome.calls` (`off`: `{"v":1,"mode":"off","can":[]}`, so
  that it can offer the setup). One that says `"want":["calls"]` hears `calls` on every change unless it is `off`;
  while `off` its connection is there for the setup only. Not paired, or the plain port: nothing about calls, not
  even that the phone could, and `not_allowed` for anything (`CallsHub`).
- Either end starts the setup. On the phone: Settings › Phone calls on computers, the computer's row
  (`CallsActivity` over `CallsFlow`): "Take calls on X?", else "Show a notification about calls on X?", then one
  screen that says what X will get, which permissions follow and that it goes only to X over the encrypted link;
  only after "Agree and continue" does Android ask for anything. From the computer (`calls_setup`): asking for
  less is done at once; asking for more puts a card on the phone (`Calls.ask`, the card of the pairing prompt)
  with Allow and Deny for 60 s, one at a time; three denials within an hour end the asking for that hour
  (`CallsHub.DENIES`). A change made on the phone is said to the computer on its calls connection, else by one
  line to its ask port (`Calls.tell`, as `ReportTell`), when it is nearby.
- Bluetooth is paired over Luch, only in `voice` (`CallsBt` over `BtRadio`, `calls_bt`): the computer tells its
  adapter's address, the phone bonds to it (`createBond`), sends the six digits Android shows for the computer to
  compare, says `bonded`, then `connected` when the hands-free link is up, or `failed` with a reason
  (`no_bluetooth`, `no_permission`, `refused`, `timeout`, `no_hfp`). The phone's page shows the same steps and ends
  with a plain sentence: it works, or what is missing and that "Pair Bluetooth again" is on the page.
- A refused permission is said, not hidden: without Phone nothing is turned on and the page says so; without
  Nearby devices the setting is `voice` but the voice stays on the phone, and the result says why; with answering
  or dialling refused, `can` is shorter and an amber line on the page says what is missing on the computers.
- The telephony is watched only while at least one computer is not `off`, and only while the receiver runs
  (`CallsWatch`).
- Who is calling is read and sent only with "Show who is calling" on, after its own screen of what is read and
  where it goes. Without it a call is only a call.
- Numbers, names, Bluetooth addresses and passkeys go only into the messages that carry them. The log, the reports
  and the problem report say of a call its id, state and direction, its number as a count of digits, and whether it
  has a name (`CallRedact`; `CallsHubTest.theLogHoldsNoNumberAndNoName`, `CallsBtTest`). Nothing is kept on the
  phone and nothing goes to the developers.

## What Android's public API gives, and what it does not

| Wanted | How | Limits |
|---|---|---|
| ringing, in a call, idle | `TelephonyCallback.CallStateListener` (Android 12+), `PhoneStateListener` before | one state for the whole phone (per SIM on a phone with several): an outgoing call is `active` from the start (no `dialing`), a held one stays `active`, who hung up is not known |
| the other side's number | the `PHONE_STATE` broadcast's number, only with READ_CALL_LOG; or the dialer's notification (`CallNotes`) | withheld numbers come empty; the notification shows a name instead of the number for a contact |
| the contact's name | `ContactsContract.PhoneLookup` with READ_CONTACTS; or the dialer's notification | |
| the SIM | `SubscriptionManager`, one state watcher per SIM | only said on a phone with several |
| answer | `TelecomManager.acceptRingingCall` | Android 8.0+, ANSWER_PHONE_CALLS |
| decline, hang up | `TelecomManager.endCall` | Android 9+, ANSWER_PHONE_CALLS; ends the foreground call, no other can be named |
| dial | `TelecomManager.placeCall` (Android 6+), `ACTION_CALL` before | CALL_PHONE |
| mute | `AudioManager.setMicrophoneMute` | whether every phone honours it inside a call is not checked |
| DTMF tones | none: only the dialer (`InCallService`) may | never in `can`; a computer that is the phone's Bluetooth hands-free sends them there |
| the voice | none for an app | Bluetooth HFP between the phone and the computer, paired over Luch; the experiment below |
| pairing Bluetooth | `BluetoothDevice.createBond`, the passkey from `ACTION_PAIRING_REQUEST` | confirming it (`setPairingConfirmation`) needs BLUETOOTH_PRIVILEGED: Android's own dialog stays |

## Permissions

| Permission | For | Asked | Builds | Google Play |
|---|---|---|---|---|
| READ_PHONE_STATE | that the phone rings, a call is up, it ended | after "Agree and continue" for notify or voice | all | sensitive (Phone group), not in the restricted Call Log group; data safety form: no data collected by the developer, shared with the user's own device |
| ANSWER_PHONE_CALLS | Answer, Decline, Hang up from the computer (Decline is all a `notify` computer has) | the same dialog (one Phone group) | all | Phone group, not restricted; the use must be the app's disclosed feature |
| CALL_PHONE | Dial from the computer | the same dialog, for voice | all | Phone group, not restricted |
| MODIFY_AUDIO_SETTINGS | Mute | never (a normal permission) | all | none |
| BLUETOOTH_CONNECT ("Nearby devices", Android 12+; BLUETOOTH and BLUETOOTH_ADMIN before, granted at install) | pairing the phone's Bluetooth with the computer, seeing the hands-free link, the phone's Bluetooth name | after "Agree and continue" for voice | all (the app had it already for nearby TVs) | not restricted |
| READ_CALL_LOG | the caller's number | turning on "Show who is calling", after its screen | github, fdroid | **restricted**: the "SMS and Call Log permissions" policy allows it to the default dialer or assistant and to declared exceptions (among them connected-device companion apps and cross-device synchronisation of calls) through the Permissions Declaration Form, with review. The play build does not declare it (`src/play/AndroidManifest.xml`) |
| READ_CONTACTS | the contact's name for that number | turning on "Show who is calling", after its screen | github, fdroid | sensitive (personal data), needs the disclosure and the data safety entry; not declared in the play build, which has no number to look up |
| Notification access (`CallNotes`) | who is calling, from the dialer's own call notification | the row under "Show who is calling", after its own disclosure | all; the only way in play | a special access, not a restricted permission group: needs a prominent disclosure and consent in the app (it is there) and a privacy policy that says it; a reviewer may still ask why |
| Shizuku (`moe.shizuku.manager.permission.API_V23`, its provider, the `<queries>` entry) | the experimental voice through Luch | in Shizuku's own dialog | github, fdroid | **not in the play build at all**: no library, no provider, no class (`src/play/java/.../ShizukuShell.java` says it is not there, and the page shows no such group) |

**Two paths.** The play build is the one with the least: Phone, Nearby devices, and who is calling only from the
notification listener. It has no permission Google Play restricts and no shell access, so that its review has
nothing unusual to question. The github and fdroid builds have the full set, the most reliable path: the call log
and contacts for who is calling (the number comes with the ringing, whatever the dialer shows), and Shizuku's client
for the experiment. `tools/check_permissions.sh` checks this on the built APKs and CI runs it on all three (the play
APK is built in CI only to be checked; it is not published from there).

What the play build's way costs: the name or number is whatever line the dialer shows, it comes a moment after the
ringing, and it depends on the dialer posting a notification of category `call` (AOSP's and Google's do; other
makers' dialers are not checked).

Open for the owner: whether the github and fdroid builds should keep READ_CALL_LOG at all, or use only the
notification too; and, should Play ever get the call log, the declaration form (core feature: cross-device calls).

## Setting up: what a person does, at best

Counted on the phone, the first time, with nothing granted before. "At best" means nothing is refused and the
computer is on and nearby. What the computer's person does is the computer's side (by the protocol it compares
the Bluetooth code by itself).

**A notification only.**

1. Settings › Phone calls on computers, the computer's row.
2. "Take calls on X?": No.
3. "Show a notification about calls on X?": Yes.
4. "What X will get": Agree and continue.
5. Android's "Phone" permission: Allow.
6. "Done. X will show a notification when this phone rings.": OK.

Started on the computer instead: one card on the phone, Allow. If the Phone permission is not granted yet the
computer hears `refused` / `no_permission` and the phone's page is opened at step 4 (written, not tried: Android
may refuse to open a page from the background).

**Calls with the voice over Bluetooth.**

1. Settings › Phone calls on computers, the computer's row.
2. "Take calls on X?": Yes.
3. "What X will get": Agree and continue.
4. Android's "Phone" permission: Allow.
5. Android's "Nearby devices" permission: Allow (Android 12+).
6. Android's Bluetooth pairing dialog, with the six digits: Pair.
7. "Done. Calls to this phone now ring on X, and the voice link to it works.": OK.

Started on the computer instead, with both permissions granted before: the card's Allow, then Android's pairing
dialog. Paired once, nothing is asked again; "Pair Bluetooth again" on the page repeats step 6 alone.

**Calls with the voice through Luch (experimental; github and fdroid builds, Android 13+).** After the above
(the setting must be `voice`; Bluetooth need not be paired for it):

1. On the page, VOICE › "Call voice through Luch (experimental)": Set up.
2. Get Shizuku: the row opens its download page; install it (Android asks to allow installing from the browser).
3. Start Shizuku. Without root this is Shizuku's own procedure: Developer options on, Wireless debugging on,
   pair Shizuku with it (a code typed into its notification), Start; or one `adb shell` command from a computer.
   It has to be started again after every restart of the phone.
4. Back in Luch, Shizuku's dialog "Allow Luch to access Shizuku?": Allow all the time. (Luch asks by itself as
   soon as Shizuku runs.)
5. Nothing: Luch tests by itself, as the shell, whether this phone hands out a call's sound, and says the result
   on the page. Only after a passed test does `welcome.calls.voice` list `luch`.

**What stays manual, and why.**

- Android's permission dialogs (Phone, Nearby devices, the call log and contacts): only the person may grant them.
- Android's Bluetooth pairing dialog on the phone: confirming a pairing in code is
  `BluetoothDevice.setPairingConfirmation`, which needs BLUETOOTH_PRIVILEGED, a permission only system apps hold.
  The shell uid holds it (`dumpsys package com.android.shell` on the Android 16 emulator lists
  BLUETOOTH_PRIVILEGED, BLUETOOTH_CONNECT, CALL_AUDIO_INTERCEPTION and MODIFY_PHONE_STATE as granted), so where
  Shizuku is set up `CallShell` could confirm it once the computer said the codes match. That is **not written**:
  it could not be tried (an emulator has no second Bluetooth device to pair with), and code that confirms
  pairings unseen should not ship untested.
- The dialog's "allow access to your contacts and call history" box: the system's, about the phone book profile;
  not needed for the voice and not touched.
- Notification access for "who is calling" in the play build: Android's own settings page, by hand, after the
  app's disclosure.
- Everything about Shizuku in steps 2 to 4: another app's installation and Android's developer options.

## Voice

**Over Bluetooth (the way that works).** The computer is the phone's hands-free (HFP): the phone sends the voice
there as to a headset. Luch pairs the two (`calls_bt`) and checks the link; the voice itself never goes through
Luch.

**Through Luch (experimental, not finished).** Android hands a call's sound only to a holder of
CALL_AUDIO_INTERCEPTION, which the shell uid is and no app can be. What exists:

- `ShellSteps` (plain logic, `ShellStepsTest`): agree, install, start, allow, test; nothing is asked of the shell
  before the person agreed; a failed test or a refusal is not retried by itself.
- `ShizukuShell` (src/shell, Shizuku's client `dev.rikka.shizuku:api` 13.1.5, MIT, no native code): whether Shizuku
  is installed, running and allows Luch; its permission request; the user service. The service is started as soon
  as the voice is said to work and kept (one more process, the shell's, while the receiver runs), because Shizuku
  answers a bind on the main thread and a `call_voice` cannot wait for it.
- `CallShell` (src/shell): the part that runs as the shell uid. Its test: the uid, whether it holds
  CALL_AUDIO_INTERCEPTION, `AudioManager.isPstnCallAudioInterceptable()`. During a call it opens
  `getCallDownlinkExtractionAudioRecord` and `getCallUplinkInjectionAudioTrack` (system API, by name) and passes
  PCM over two pipes (`CallVoice.Port`). Android's sound server refuses a recording whose package does not belong
  to the caller's uid, and Shizuku sets the process up with Luch's package: `CallShell.asShell` replaces the
  process's application by one named `com.android.shell` (reflection into `ActivityThread` and `ContextImpl`;
  it may break on another Android version, and then `call_voice` is answered `voice_unavailable`).
- `CallVoice`: the two sealed sound streams of PROTOCOL.md 4 over UDP (`CallVoiceTest`).

What is missing:

1. **The computer's end does not match yet.** This phone carries only `audio/pcm` (16 kHz in 10 or 20 ms frames,
   48 kHz in 10 ms ones; a 48 kHz 20 ms frame does not fit a datagram) and answers `codec` to an Opus `start`. The
   Linux side offers Opus and refuses a `ready` with `audio/pcm`. So today no call's voice goes through Luch
   between this app and luchd, whatever the phone can do. Either libluchaudio gets a JNI for Opus encoding and
   decoding here, or the computer takes PCM.
2. A real phone. The emulator's sound system says it can and frames flow; whether a real modem's audio HAL does
   is exactly what the test on the page finds out, per phone.
3. What the frames hold was not listened to, and nothing was sent up (the computer's microphone into the call).
4. Resampling the call's 8 or 16 kHz to 48 kHz, redundant copies on the way down, a jitter buffer on the way up.
5. Shizuku below 13 hands the service no context: the test then says so.

## What was checked, and where

- JVM (`testFdroidDebugUnitTest`, 1055 tests in all): `CallsWireTest`, `CallTrackerTest`, `CallsConsentTest`,
  `CallRedactTest`, `CallerLineTest`, `CallsHubTest`, `CallsSetupTest`, `CallsBtTest` (a fake computer against the
  hub, driven by protocol/examples), `CallsFlowTest`, `ShellStepsTest`, `CallVoiceTest`.
- The builds, 2026-12-18: the three release APKs assemble; `lintGithubRelease` and `lintPlayRelease` have no
  errors; `tools/check_permissions.sh` and `tools/check_16kb.sh` pass on the three; the play APK's manifest has no
  Shizuku entry and its code no `CallShell`.
- An Android 16 phone emulator (API 36, Google APIs, Google's dialer), the github debug build, `CallsLinkTest`
  through the real control port:
  - `eachSettingGivesWhatItSays`: off (the welcome says `off`, no call is told, a command is `not_allowed`),
    notify (`set` heard on the connection, `can` is `["decline"]`, answer and dial are `cannot`, `calls_bt` is
    `not_allowed`), voice (the welcome, `calls`, a `calls_bt` pair answered `pairing`), the plain port nothing.
  - `theComputerAsksAndThePhoneAnswers`: `calls_setup` for more puts the card up; Deny gives `refused`/`denied`,
    Allow gives `set` and the calls; asking for `off` is done with no card.
  - With a call from the emulator's console (`emu gsm call 5550100`): heard as ringing with its number, answered,
    muted and hung up (`-e call 1`); declined, then a number dialled and hung up (`-e call 2`). Earlier, with the
    call log's permission revoked and only `CallNotes` allowed (`-e notes 1`), the number came from the dialer's
    notification.
  - The experimental voice (`-e call 3`), with Shizuku 13.6.0 sideloaded, started as the shell uid and allowed by
    hand: the page went from "not running" to Shizuku's dialog by itself, the shell's test said
    `uid=2000;permission=true;interceptable=true`, the welcome listed `luch`, and in an answered call `call_voice`
    was answered `ready` and 149 frames of 20 ms went out in 3 s. Two faults were found and fixed on the way: the
    wait for Shizuku's bind under the calls' lock, and the sound server refusing Luch's package name under the
    shell's uid.
  - The settings page, by hand through `uiautomator`: the row, "Take calls?" No, "Show a notification?" Yes, the
    screen of why, "Done", the row saying Notification; the same for voice with Nearby devices not granted
    (Android's dialog came after the screen of why), ending after 30 s in "the computer did not answer", as it
    should with no computer there. A fault found there is fixed: the waiting dialog was put up again every second.
  - The app's log file after all of it: 244 lines about calls, none with a number or a Bluetooth address.
- Not checked:
  - any real phone or SIM, several SIMs, any dialer but the emulator's (Google's), contact names, whether the
    far end goes silent on mute in a real call (only the flag was seen), Android below 16 (lint checks the API
    levels; nothing ran there);
  - a real Bluetooth pairing: the emulator had no computer to bond with, so nothing after `pairing` (the passkey,
    `bonded`, the hands-free link, `no_hfp`) ran outside the JVM tests' fake radio;
  - the line to a computer's ask port (no computer with one was near the emulator), and the page opening by
    itself after the card's Allow when a permission is missing;
  - what the voice frames hold, the way up, a release (R8) build's `CallShell` (the keep rule is there; only the
    debug build ran), Shizuku started over wireless debugging (it was started by adb), any phone's real audio HAL;
  - luchd against this phone: both are tested against the same protocol/examples only, and for the voice
    through Luch they do not match yet (see Voice).
