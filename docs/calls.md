# Phone calls on a computer

A phone that runs Luch can tell the computers its person chooses about its phone calls, and those computers can
answer, decline, hang up, dial and mute on it (PROTOCOL.md 4r), as a Mac does for an iPhone. This page says what the
Android app does for that, which permissions it takes and why, what Google Play's policies ask for, and what has and
has not been checked. Nothing here has been submitted to Google Play.

## What it does (keep this true)

- Off until the person turns it on, per computer: Settings › Phone calls on computers lists the paired computers,
  each with a switch that starts off (`CallsActivity`, `CallsConsent`). The switch belongs to the certificate the
  computer paired with; forgetting the pairing forgets the switch. Before the first switch-on the person reads what
  is shared and agrees; each permission is asked when the switch that needs it is turned.
- Only on a device with a modem that is not a TV (`Calls.supported`): elsewhere there is no row, no watching and
  nothing about calls in any welcome. `android.hardware.telephony` is declared not required, so TVs, boxes and
  tablets keep getting the app.
- A computer switched on, connected over the paired TLS port with `"want":["calls"]`, gets `welcome.calls` and then
  `calls` on every change; it may send `call_cmd`. Anyone else (not switched on, not paired, the plain port) gets
  nothing about calls, not even that the phone could, and `not_allowed` for a command (`CallsHub`).
- The telephony is watched only while calls are on for at least one computer, and only while the receiver runs
  (`CallsWatch`).
- Who is calling is read and sent only with "Show who is calling" on. Without it a call is only a call.
- Numbers and names go only into `calls` and come only in `call_cmd`. The log, the reports and the problem report
  say of a call its id, state and direction, its number as a count of digits, and whether it has a name
  (`CallRedact`; `CallsHubTest.theLogHoldsNoNumberAndNoName`). Nothing is kept on the phone and nothing goes to the
  developers.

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
| the voice | none for an app | Bluetooth HFP between the phone and the computer; the experiment below |

## Permissions

| Permission | For | Asked | Builds | Google Play |
|---|---|---|---|---|
| READ_PHONE_STATE | that the phone rings, a call is up, it ended | turning a computer on | all | sensitive (Phone group), not in the restricted Call Log group; data safety form: no data collected by the developer, shared with the user's own device |
| ANSWER_PHONE_CALLS | Answer, Decline, Hang up from the computer | turning a computer on | all | Phone group, not restricted; the use must be the app's disclosed feature |
| CALL_PHONE | Dial from the computer | turning a computer on | all | Phone group, not restricted |
| MODIFY_AUDIO_SETTINGS | Mute | never (a normal permission) | all | none |
| READ_CALL_LOG | the caller's number | turning on "Show who is calling" | github, fdroid | **restricted**: the "SMS and Call Log permissions" policy allows it to the default dialer or assistant and to declared exceptions (among them connected-device companion apps and cross-device synchronisation of calls) through the Permissions Declaration Form, with review. The play build does not declare it (`src/play/AndroidManifest.xml`) |
| READ_CONTACTS | the contact's name for that number | turning on "Show who is calling" | github, fdroid | sensitive (personal data), needs the disclosure and the data safety entry; not declared in the play build, which has no number to look up |
| Notification access (`CallNotes`) | who is calling, from the dialer's own call notification | the row under "Show who is calling", after its own disclosure | all; the only way in play | a special access, not a restricted permission group: needs a prominent disclosure and consent in the app (it is there) and a privacy policy that says it; a reviewer may still ask why |

The least-permission variant is therefore the play build's: state, answer, end and dial with the Phone group, who is
calling only from the notification listener. It works without any restricted permission. What it costs: the name
or number is whatever line the dialer shows, it comes a moment after the ringing, and it depends on the dialer
posting a notification of category `call` (AOSP's and Google's do; other makers' dialers are not checked).

Open for the owner: whether the github and fdroid builds should keep READ_CALL_LOG at all, or use only the
notification too; and, should Play ever get the call log, the declaration form (core feature: cross-device calls).

## Voice

Luch carries no voice by default. A computer that is also the phone's Bluetooth hands-free (HFP) answers and dials
through it, and the phone sends the voice there as to a headset; without it the computer says "control only".

**Voice through Luch (experimental, not finished).** The transport is here and tested: `CallVoice`, two sealed sound
streams of PROTOCOL.md 4 over UDP (`CallVoiceTest`, PCM over loopback). The switch in the settings is greyed and
`welcome.calls.voice` never lists `luch`, because the phone's end of it is missing:

1. Shizuku's client library (`dev.rikka.shizuku:api`): a dependency this app does not have; the owner's call.
2. A service run as the shell uid through it that opens `AudioManager.getCallDownlinkExtractionAudioRecord` and
   `getCallUplinkInjectionAudioTrack` (hidden API, `CALL_AUDIO_INTERCEPTION`, Android 13+) and hands their PCM over
   as a `CallVoice.Port`.
3. A check on real phones that the audio HAL supports the two.
4. Opus: `CallVoice` carries `audio/pcm` only (16 kHz in 10 or 20 ms frames, 48 kHz in 10 ms ones; a 48 kHz 20 ms
   frame does not fit a datagram). libluchaudio has no JNI for encoding.
5. Resampling the call's 8 or 16 kHz to 48 kHz, redundant copies on the way down, a jitter buffer on the way up.

## What was checked, and where

- JVM (`testFdroidDebugUnitTest`): `CallsWireTest`, `CallTrackerTest`, `CallsConsentTest`, `CallRedactTest`,
  `CallerLineTest`, `CallsHubTest` (a fake computer against the hub, driven by protocol/examples), `CallVoiceTest`.
- An Android 16 phone emulator (API 36, Google APIs, Google's dialer), three runs of `CallsLinkTest`:
  through the real control port, off and on (`onlyAComputerSwitchedOnHearsOfCalls`); a call from the emulator's
  console (`emu gsm call 5550100`) heard as ringing with its number (READ_CALL_LOG), answered, muted and hung up
  from the test sender (`aRealCallIsHeardAnsweredAndEnded`); the same with the call log's permission revoked and
  only `CallNotes` allowed (`-e notes 1`): the number came from the dialer's notification; a call declined, then
  a number dialled and hung up (`aRealCallIsDeclinedAndAnotherDialled`; `mCallState` was 2 during the outgoing
  call and 0 after). The app's log file of those runs holds 72 lines about calls and no number. Two bugs found
  there are fixed with tests: the last caller's number given to the next call, and a call already up when the
  watching begins.
- Not checked: any real phone or SIM, several SIMs, any dialer but the emulator's (Google's), contact names
  (the emulator had no contacts), whether the far end goes silent on mute in a real call (only the flag was seen),
  Android below 16 (lint checks the API levels; nothing ran there), the settings page by hand or by a UI test, a
  computer's Bluetooth hands-free, Shizuku, luchd against this phone (both are tested against the same
  protocol/examples only).

## Three settings, Bluetooth over Luch, the shell (work in progress, 2026-12-18)

Written while the work stopped for a full disk: the plain-Java parts below pass their JVM tests; the Android parts
compile but none of them has run on a device or an emulator yet, and lint and the three release builds have not
been run over them. The sections above still describe the first stage (a switch per computer).

- **Settings** (`CallsConsent`, `CallsHub.setup`, tests `CallsSetupTest`): off / notify / voice per pinned
  certificate; `welcome.calls` to every paired TLS sender (`off`: `{"v":1,"mode":"off","can":[]}`; `notify`:
  `can` is `["decline"]`); more is asked on the phone (60 s card, one at a time, three denials in an hour end the
  asking), less is done at once; a change on the phone is said on the calls connection, else on the ask port.
- **Bluetooth** (`CallsBt` over `BtRadio`, tests `CallsBtTest`): `createBond` to the address the computer told,
  the passkey of `ACTION_PAIRING_REQUEST` sent on as six digits, `bonded`, then the headset profile's proxy for
  `connected`, or a reason.
- **The phone's setup** (`CallsFlow`, tests `CallsFlowTest`; the page `CallsActivity`): the two questions, the
  screen of why before any permission, the pairing's steps, a plain result.
- **The shell** (`ShellSteps`, tests `ShellStepsTest`; `ShizukuShell`, `CallShell`): agree, install, start, allow,
  then a test as the shell; `voice` lists `luch` only after it passed.

What a person still has to tap, and why (from the API, not yet from a device):

- Android's pairing dialog on the phone. `BluetoothDevice.setPairingConfirmation` needs BLUETOOTH_PRIVILEGED,
  which no installed app can hold. The shell uid holds it (seen on the Android 16 emulator:
  `dumpsys package com.android.shell` lists BLUETOOTH_PRIVILEGED, BLUETOOTH_CONNECT, CALL_AUDIO_INTERCEPTION and
  MODIFY_PHONE_STATE as granted), so a shell service could confirm it; that is not written and not tried.
- The dialog's "allow access to contacts and call history" box: the system's, about PBAP; not needed for the
  voice and not touched.
- "Nearby devices" (BLUETOOTH_CONNECT) on Android 12+, once; "Phone" once; with "Show who is calling" the call
  log and contacts (github, fdroid) or the notification access page (every build, the only way in play).
- For the shell: installing Shizuku, starting it (wireless debugging or a computer, again after every restart of
  the phone unless rooted) and its own permission dialog.

Permissions by build, checked by `tools/check_permissions.sh` in CI (not run yet on these changes): play has
READ_PHONE_STATE, ANSWER_PHONE_CALLS, CALL_PHONE, MODIFY_AUDIO_SETTINGS, BLUETOOTH_CONNECT and none of the ones
Play restricts; github and fdroid add READ_CALL_LOG and READ_CONTACTS.
