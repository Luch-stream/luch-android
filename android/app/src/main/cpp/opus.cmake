# SPDX-License-Identifier: GPL-3.0-or-later
# libopus from opus/ (Xiph's 1.5.2 release as published, less its build files and dnn/): fixed point, plain C (no
# SIMD: a 5 ms frame takes tens of microseconds anyway), its source lists read from its own .mk files.
function(opus_list MK VAR OUT)
  file(READ ${CMAKE_CURRENT_LIST_DIR}/opus/${MK} text)
  string(REGEX MATCH "${VAR} =[^=]*" block "${text}")
  string(REGEX MATCHALL "[A-Za-z0-9_/]+\\.c" files "${block}")
  list(TRANSFORM files PREPEND ${CMAKE_CURRENT_LIST_DIR}/opus/)
  set(${OUT} ${files} PARENT_SCOPE)
endfunction()
opus_list(celt_sources.mk CELT_SOURCES celt)
opus_list(silk_sources.mk SILK_SOURCES silk)
opus_list(silk_sources.mk SILK_SOURCES_FIXED silk_fixed)
opus_list(opus_sources.mk OPUS_SOURCES op)
add_library(opus STATIC ${celt} ${silk} ${silk_fixed} ${op})
# Not even its API is exported from libluchaudio.
target_compile_definitions(opus PUBLIC "OPUS_EXPORT=")
target_include_directories(opus PUBLIC opus/include
  PRIVATE opus opus/celt opus/silk opus/silk/fixed)
# Hardening as upstream builds it by default.
target_compile_definitions(opus PRIVATE OPUS_BUILD FIXED_POINT USE_ALLOCA HAVE_LRINT HAVE_LRINTF
  ENABLE_HARDENING)
# Its symbols stay inside libluchaudio, which exports only its JNI functions.
target_compile_options(opus PRIVATE -O2 -w -fvisibility=hidden)
