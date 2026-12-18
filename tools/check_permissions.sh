#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Checks the permissions each build of the Android app asks for (docs/calls.md, "Two paths"):
#  - Google Play's build (the play flavor) asks for none that Play keeps for dialers, SMS apps and a few declared
#    uses (the call log and SMS groups) nor for the other ones it reviews by form: with any of them the upload is
#    refused or the app taken down. There who is calling is read from the dialer's notification instead.
#  - the other builds (github, fdroid) ask for the full set, the most reliable path: the call log and the contacts.
#  - no build requires a telephone: a TV, a box and a tablet without a modem still get the app.
# The flavor is read from the APK's path (.../apk/<flavor>/...). Exits 1 if any APK is wrong, 2 without aapt2.
#
#   tools/check_permissions.sh android/app/build/outputs/apk/*/release/*.apk
#
# aapt2: $AAPT2, else the newest build-tools' in the SDK ($ANDROID_HOME, $ANDROID_SDK_ROOT or ~/Library/Android/sdk).
set -eu

[ $# -gt 0 ] || { echo "usage: $0 app.apk [more.apk ...]" >&2; exit 2; }
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
aapt2="${AAPT2:-}"
[ -n "$aapt2" ] || aapt2=$(ls -d "$sdk"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -n 1)
[ -n "$aapt2" ] && [ -x "$aapt2" ] || { echo "check_permissions: no aapt2 (install build-tools or set AAPT2)" >&2; exit 2; }

# What Google Play restricts: the Call Log and SMS permission groups, and those behind a declaration form.
restricted="READ_CALL_LOG WRITE_CALL_LOG PROCESS_OUTGOING_CALLS READ_SMS SEND_SMS RECEIVE_SMS RECEIVE_MMS
RECEIVE_WAP_PUSH WRITE_SMS READ_CONTACTS WRITE_CONTACTS GET_ACCOUNTS ACCESS_BACKGROUND_LOCATION
MANAGE_EXTERNAL_STORAGE QUERY_ALL_PACKAGES REQUEST_INSTALL_PACKAGES READ_PHONE_NUMBERS BIND_ACCESSIBILITY_SERVICE"
# What every build needs for calls on a computer.
calls="READ_PHONE_STATE ANSWER_PHONE_CALLS CALL_PHONE BLUETOOTH_CONNECT"
# What only the builds outside Play add.
full="READ_CALL_LOG READ_CONTACTS"

bad=0
for apk in "$@"; do
    case "$apk" in
        */play/*) flavor=play ;;
        */github/*) flavor=github ;;
        */fdroid/*) flavor=fdroid ;;
        *) echo "check_permissions: $apk: no flavor in its path" >&2; bad=1; continue ;;
    esac
    dump=$("$aapt2" dump badging "$apk") || { echo "check_permissions: $apk: unreadable" >&2; bad=1; continue; }
    has() { printf '%s\n' "$dump" | grep -q "^uses-permission: name='android.permission.$1'"; }
    ok=1
    for p in $calls; do
        has "$p" || { echo "$flavor: $p is missing ($apk)"; ok=0; }
    done
    if [ "$flavor" = play ]; then
        for p in $restricted; do
            if has "$p"; then echo "play: $p is restricted on Google Play ($apk)"; ok=0; fi
        done
    else
        for p in $full; do
            has "$p" || { echo "$flavor: $p is missing ($apk)"; ok=0; }
        done
    fi
    if printf '%s\n' "$dump" | grep -q "^  uses-feature: name='android.hardware.telephony'"; then
        echo "$flavor: a telephone is required ($apk)"; ok=0
    fi
    if [ $ok = 1 ]; then echo "$flavor: permissions as they should be ($apk)"; else bad=1; fi
done
exit $bad
