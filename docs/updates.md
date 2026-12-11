# Updates

## Which build updates itself

| Build (flavor) | Where it is published | Who updates it |
|---|---|---|
| `github` | `luch-release.apk` on the releases of [ALS](https://altlinux.space/Luch/luch-android/releases) and [GitHub](https://github.com/Luch-stream/luch-android/releases) | Luch itself, from those releases |
| `fdroid` | F-Droid | F-Droid. A self-updater is against F-Droid's rules |
| `play` | an app store | the store. Google Play does not allow an app to update itself |

`BuildConfig.SELF_UPDATE` is true only in `github`. The permissions that installing needs (`REQUEST_INSTALL_PACKAGES`,
`UPDATE_PACKAGES_WITHOUT_USER_ACTION`) and `UpdateReceiver` are declared only in `android/app/src/github`, and R8
removes the updater code from the other builds (check with the APK's dex: no `api.github.com` string).

## What the `github` build does

1. A minute after the service starts, then once a day, and whenever the status screen opens (at most every half
   hour: a TV left on for days would otherwise hear of a release only at its daily check), it asks the ALS release feed
   (`https://altlinux.space/api/v1/repos/Luch/luch-android/releases/latest`) and, if that does not answer, GitHub's
   (`https://api.github.com/repos/Luch-stream/luch-android/releases/latest`); no account, no identifiers beyond what any
   HTTP request carries. The feeds are `BuildConfig.UPDATE_FEEDS` (`-PluchUpdateFeeds=a|b` changes them).
2. It takes a release only if it is final (not a draft or pre-release), its version is higher than the app's, and it
   has an asset named exactly `luch-release.apk` with a SHA-256: GitHub's `digest` of the asset, or, on ALS (Forgejo has none), the file `luch-release.apk.sha256` published next to it.
3. The download must match that digest, and the APK must be signed with the same key as the running app. The system
   installer checks the key again. Android 9 reads no signing certificates from an archive
   (`GET_SIGNING_CERTIFICATES` gives `signingInfo` null): the older `GET_SIGNATURES` decides then (`UpdaterSignerTest`).
4. Installing:
   - **The person presses "Update to X" on the status screen.** The first time, Android asks whether Luch may install
     apps (a settings page; on TVs without one the screen explains where to allow it); back from it with the switch
     on, the update goes on by itself, and Android may ask to confirm it. Back with it still off, the screen says
     so under the button (on a Samsung with Android 14+: likely Auto Blocker, Settings → Security and privacy, which
     must be off for any install outside the stores) and offers the release APK to download by hand. The press is
     kept in the preferences for ten minutes: Android 11 ends the app when the permission is given, and the release
     check of the new process goes on with it. An installer that refuses later says so there too. Every step is in
     the log (LUCH-3D). Once the new version starts, the status
     screen comes back if Luch may display over other apps (Android 10+ allows no screen from the background
     otherwise; then the TV is left on its launcher).
   - **In the background**, only when the system will not ask anything (Android 12+, Luch already being the app that
     installed itself, allowed to install apps) and nothing is playing, mirroring or measuring. If the system wants
     to ask anyway, the background update is dropped rather than popping up over a film; the status screen still
     offers it.
5. After the update Android restarts the app; `BootReceiver` starts the service again (`MY_PACKAGE_REPLACED`), unless
   Luch was quit (*Quit Luch*) and not opened since.

Failures worth knowing about (a digest or key mismatch, the installer refusing) become crash and error reports
(PROTOCOL.md, section 6); a network error is only logged.

## Releasing

- CI (`.forgejo/workflows/build.yml` on ALS, `.github/workflows/build.yml` on GitHub) signs `luch-release.apk` with the release key from the repository secrets `LUCH_KEYSTORE_BASE64`,
  `LUCH_KEYSTORE_PASSWORD`, `LUCH_KEY_ALIAS`, `LUCH_KEY_PASSWORD`. **Every release must be signed with that same
  key**: Android installs an update only over an APK with the same signature. If the key is lost, installed copies
  can never be updated again; keep a copy of it outside GitHub.
- Without the secrets the release step stops: an unsigned APK is not published (the updater would ignore it anyway).
- Raise `versionName` in `android/app/build.gradle` (the code follows it: 0.6 → 600, 1.2.3 → 10203), tag `vX.Y`,
  push the tag. Both CIs build the same numbers, so a TV that took one feed's APK can take the other's next time.
- A release carries `luch-release.apk` only (and its `.sha256` on ALS). Debug builds are not published, not even as CI
  artifacts: whoever needs one builds it (`./gradlew -PluchDev assembleGithubDebug` gives `ru.toxblh.luch.dev`, which
  installs beside the real app). Releases up to 0.5.1 published `luch-debug.apk` under the real app's id, signed with
  the debug key: a device that took it can never update, and its status screen says so once a release is out. Such APKs (and releases from before the release key, 0.2) are left
  for `luch-release.apk` by hand: uninstall, then install it (`adb install`).
  A release build signed with the debug key (`-PluchDebugSign`) does not offer updates at all, since every one
  would fail on the press.
- The release key has not changed since 0.3: every `luch-release.apk` on GitHub and ALS has the certificate
  `CN=Luch, O=Toxblh`, SHA-256 `fd29e3a6…5d81` (`Updater.RELEASE_CERT_SHA256`; check with
  `apksigner verify --print-certs`). A copy whose own certificate is another one (luch-debug.apk, a fork's or one's
  own build) is never offered the update: its status screen says to uninstall and install the release, with the
  link and a button that opens it (LUCH-29, LUCH-42). If the key ever has to change, rotate it (APK Signature
  Scheme v3, `apksigner rotate`, the old key signing the lineage) and add the new certificate there too.
- Up to 0.6.2 Android 9 read no certificates from the download and took every release for another key's, then
  remembered it: such a TV (LUCH-29, HiDPT Hi3751V350) is updated by installing `luch-release.apk` over it by hand,
  without uninstalling (the key is the same). In the releases after 0.6.2 the remembered verdict is ignored on the status screen when this copy has the
  release key (it only stops the daily check from fetching that release again by itself), and a key check that
  fails there says to install the release by hand over this copy. A build with `-PluchUpdateFeeds` (a fork's feed)
  is never told its key is foreign.

## Trying an update on an emulator

Debug builds read a release feed of one's own from `files/update-url`, which may be plain HTTP (`127.0.0.1`, or
`10.0.2.2`: the computer running the emulator); release builds fetch the feed and the APK over HTTPS only. (The app
as a whole allows plain HTTP, for media from a sender on the local network; the updater checks for HTTPS itself.)

```sh
cd android
for v in 2:0.2 3:0.3; do
  ./gradlew assembleGithubDebug -PluchVersionCode=${v%%:*} -PluchVersionName=${v##*:}
  cp app/build/outputs/apk/github/debug/app-github-debug.apk /tmp/feed/luch-${v##*:}.apk
done
# /tmp/feed/latest.json: {"tag_name":"v0.3","draft":false,"prerelease":false,"assets":[{"name":"luch-release.apk",
#   "digest":"sha256:<sha256 of luch-0.3.apk>","browser_download_url":"http://10.0.2.2:8765/luch-0.3.apk"}]}
(cd /tmp/feed && python3 -m http.server 8765 --bind 127.0.0.1) &
adb install /tmp/feed/luch-0.2.apk
adb shell "run-as ru.toxblh.luch sh -c 'mkdir -p files; echo http://10.0.2.2:8765/latest.json > files/update-url'"
adb shell am start -n ru.toxblh.luch/.StatusActivity   # a minute later: "Update to 0.3"
```

`UpdaterTest` (instrumented, `github` build only) covers version comparison, picking the asset, the check against a
local server, and refusing a wrong digest or a foreign signature. The install itself is checked by hand as above,
since installing replaces the app under the running test.
