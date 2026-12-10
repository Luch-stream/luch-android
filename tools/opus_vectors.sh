#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Builds tools/opus_vectors.c with the APK's libopus (as opus.cmake builds it: fixed point, plain C) and writes
# OpusNativeTest's packets and expected CRCs into android/app/src/androidTest/assets/opus/.
# (The float analysis files only for the encoder, which the APK leaves out.)
set -e
here=$(cd "$(dirname "$0")" && pwd)
opus=$here/../android/app/src/main/cpp/opus
out=$here/../android/app/src/androidTest/assets/opus
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
srcs=""
for pair in celt_sources.mk:CELT_SOURCES silk_sources.mk:SILK_SOURCES silk_sources.mk:SILK_SOURCES_FIXED \
            opus_sources.mk:OPUS_SOURCES opus_sources.mk:OPUS_SOURCES_FLOAT; do
  mk=${pair%%:*}; var=${pair#*:}
  srcs="$srcs $(awk -v V="$var" '$0 ~ "^"V" =" {on=1; next} on && /^$/ {on=0} on {gsub(/\\/,""); if ($1 != "") print "'"$opus"'/"$1}' "$opus/$mk")"
done
${CC:-cc} -O2 -w -DOPUS_BUILD -DFIXED_POINT -DUSE_ALLOCA -DHAVE_LRINT -DHAVE_LRINTF -DENABLE_HARDENING \
  -I"$opus/include" -I"$opus" -I"$opus/celt" -I"$opus/silk" -I"$opus/silk/fixed" \
  -o "$tmp/opus_vectors" "$here/opus_vectors.c" $srcs -lm
mkdir -p "$out"
"$tmp/opus_vectors" "$out"
cat "$out/expected.json"
