#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Checks that an APK runs on a device with 16 KB memory pages (Android 15+; Play requires it for targetSdk 35+):
#  - every native library (lib/<abi>/*.so, every ABI) has its LOAD segments aligned to at least 16 KB (llvm-readelf);
#  - the APK is zip-aligned for 16 KB pages: an uncompressed library starts on a 16 KB boundary (zipalign -c -P 16).
# A library aligned to 4 KB does not load on such a device. Checks every APK given, then exits 1 if any is not
# (2: a tool missing or an APK unreadable). --require-libs: an APK with no native library fails too (Luch's always
# has libluchaudio, so none means the check saw nothing).
# The libraries of an APK with minSdk < 23 are compressed and extracted at install: there only the ELF check counts.
#
#   tools/check_16kb.sh [--require-libs] android/app/build/outputs/apk/github/debug/app-github-debug.apk [more.apk ...]
#
# llvm-readelf: $LLVM_READELF, else the one on PATH, else the newest NDK's in the SDK; zipalign: $ZIPALIGN, else the
# newest build-tools' in the SDK ($ANDROID_HOME, $ANDROID_SDK_ROOT or ~/Library/Android/sdk).
set -eu

require_libs=0
if [ "${1:-}" = "--require-libs" ]; then require_libs=1; shift; fi
[ $# -gt 0 ] || { echo "usage: $0 [--require-libs] app.apk [more.apk ...]" >&2; exit 2; }

sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
newest() { ls -d $1 2>/dev/null | sort -V | tail -n 1; }  # $1: an unquoted glob

readelf="${LLVM_READELF:-}"
[ -n "$readelf" ] || readelf=$(command -v llvm-readelf || true)
[ -n "$readelf" ] || readelf=$(newest "$sdk/ndk/*/toolchains/llvm/prebuilt/*/bin/llvm-readelf")
zipalign="${ZIPALIGN:-}"
[ -n "$zipalign" ] || zipalign=$(newest "$sdk/build-tools/*/zipalign")
[ -n "$readelf" ] && [ -x "$readelf" ] || { echo "check_16kb: no llvm-readelf (install an NDK or set LLVM_READELF)" >&2; exit 2; }
[ -n "$zipalign" ] && [ -x "$zipalign" ] || { echo "check_16kb: no zipalign (install build-tools or set ZIPALIGN)" >&2; exit 2; }
# -P (page size) is in zipalign from build-tools 35; an older one would call every APK misaligned.
"$zipalign" 2>&1 | grep -q -- "-P <pagesize" || { echo "check_16kb: $zipalign has no -P (build-tools 35+ needed)" >&2; exit 2; }
command -v unzip >/dev/null || { echo "check_16kb: no unzip" >&2; exit 2; }

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
bad=0

for apk in "$@"; do
    echo "== $apk"
    rm -rf "$tmp/x"
    mkdir -p "$tmp/x"
    # unzip's 11: no lib/ in the APK (no native code); anything else is an APK it could not read.
    rc=0
    unzip -q -o "$apk" 'lib/*' -d "$tmp/x" >/dev/null 2>&1 || rc=$?
    if [ "$rc" -ne 0 ] && [ "$rc" -ne 11 ]; then
        echo "check_16kb: cannot read $apk (unzip exit $rc)" >&2
        exit 2
    fi
    n=0
    for so in $(cd "$tmp/x" && find lib -name '*.so' 2>/dev/null | sort); do
        n=$((n + 1))
        # The Align column of every LOAD segment, e.g. 0x4000; it must be 0x4000 (16 KB) or more.
        aligns=$("$readelf" -lW "$tmp/x/$so" | awk '$1 == "LOAD" { print $NF }')
        if [ -z "$aligns" ]; then
            echo "FAIL $so: no LOAD segments (not an ELF library?)"
            bad=1
            continue
        fi
        small=""
        for a in $aligns; do
            [ $((a)) -ge 16384 ] || small="$small $a"
        done
        if [ -n "$small" ]; then
            echo "FAIL $so: LOAD aligned to$small, below 16 KB (link with -z max-page-size=16384, NDK r28+)"
            bad=1
        else
            echo "ok   $so: LOAD align $(echo $aligns | tr " " "\n" | sort -u | paste -sd " " -)"
        fi
    done
    if [ "$n" -eq 0 ]; then
        if [ "$require_libs" -eq 1 ]; then
            echo "FAIL no native libraries found (--require-libs)"
            bad=1
        else
            echo "     (no native libraries)"
        fi
    fi
    if "$zipalign" -c -P 16 4 "$apk" >/dev/null 2>&1; then
        echo "ok   zipalign -c -P 16 4: any uncompressed library on a 16 KB boundary"
    else
        "$zipalign" -c -P 16 -v 4 "$apk" | grep -v '(OK' || true
        echo "FAIL zipalign -c -P 16 4: the APK is not aligned for 16 KB pages"
        bad=1
    fi
done

[ "$bad" -eq 0 ] || { echo "check_16kb: not compatible with 16 KB pages" >&2; exit 1; }
echo "check_16kb: all native libraries load with 16 KB pages"
