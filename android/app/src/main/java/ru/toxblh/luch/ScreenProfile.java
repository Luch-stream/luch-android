// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

/**
 * What a ScreenSink says beyond its Format (ScreenSink's signature stays as it is): the H.264 profile the TV was
 * promised. A Miracast sink was told Constrained Baseline in M4, so the encoder must make that; ScreenCapture reads it
 * when the sink has it ({@code sink instanceof ScreenProfile}). Plain Java.
 */
interface ScreenProfile {
    /** "constrained_baseline", "high", or null (HEVC, or any profile). */
    String avcProfile();

    /** A key frame at least every this many ms (0: only when asked): a TV that joins late starts on one. */
    int keyFrameEveryMs();
}
