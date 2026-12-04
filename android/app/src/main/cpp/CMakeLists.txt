# SPDX-License-Identifier: GPL-3.0-or-later
# libluchaudio: AAudio for MirrorSession's sound, loaded with dlopen so that the APK still runs from Android 5.0.
cmake_minimum_required(VERSION 3.22.1)
project(luchaudio C)
add_library(luchaudio SHARED luchaudio.c)
target_compile_options(luchaudio PRIVATE -Wall -Werror -O2)
target_link_libraries(luchaudio dl log)
