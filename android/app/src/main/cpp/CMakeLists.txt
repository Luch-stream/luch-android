# SPDX-License-Identifier: GPL-3.0-or-later
# libluchaudio: AAudio for MirrorSession's sound, loaded with dlopen so that the APK still runs from Android 5.0, and
# the Opus decoder (libopus, opus/: Xiph's 1.5.2 release, BSD 3-clause, its COPYING there; the decoder only is used).
cmake_minimum_required(VERSION 3.22.1)
project(luchaudio C)
# libopus goes into the shared library: its objects are position independent. Fixed point, as Android's own
# (external/libopus), whose MediaCodec decoder this stands in for.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
include(opus.cmake)
add_library(luchaudio SHARED luchaudio.c luchopus.c)
target_compile_options(luchaudio PRIVATE -Wall -Werror -O2)
target_link_libraries(luchaudio opus dl log)
# LOAD segments aligned to 16 KB, so that the library loads on a device with 16 KB pages (Android 15+), on every ABI;
# build.gradle also sets ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES (NDK r27). tools/check_16kb.sh checks the APK.
target_link_options(luchaudio PRIVATE -Wl,-z,max-page-size=16384)
