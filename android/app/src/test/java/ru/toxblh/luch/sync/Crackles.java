// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch.sync;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * What is heard wrong in a played tone, as luch-latency's tone detector and the web receiver's test tell it: a click is
 * a sample the tone's own course does not lead to ({@code x[n+1] − 2cos(w)·x[n] + x[n−1]}) by more than −30 dB of the
 * tone; a gap is the tone 20 dB down for 1 ms blocks, soft when no click is within 5 ms of its edges. A fade or a
 * stretch moves the phase and the level without a click. The first second after the sound starts is left out.
 */
final class Crackles {
    static final double HZ = 997;

    /** Clicks (ms from the sound's start, 10 ms apart at least) and gaps ({at, ms, soft 1 or 0}). */
    final List<Double> clicks = new ArrayList<>();
    final List<double[]> gaps = new ArrayList<>();
    double amp;

    /** Sample {@code n} of the 997 Hz tone at half scale (the sender's). */
    static short tone(long n, int rate) {
        return (short) (0.5 * 32767 * Math.sin(2 * Math.PI * HZ * n / rate));
    }

    /** A packet of {@code frames} stereo frames of the tone, frame {@code seq}'s. */
    static short[] packet(long seq, int frames, int rate) {
        short[] p = new short[2 * frames];
        for (int i = 0; i < frames; i++) p[2 * i] = p[2 * i + 1] = tone(seq * frames + i, rate);
        return p;
    }

    static Crackles of(double[] x, int rate) {
        Crackles r = new Crackles();
        double w = 2 * Math.PI * HZ / rate, c2 = 2 * Math.cos(w);
        int block = rate / 1000, first = -1;
        for (int i = 0; i < x.length; i++) {
            if (Math.abs(x[i]) > 0.05) {
                first = i;
                break;
            }
        }
        if (first < 0) {
            r.gaps.add(new double[]{0, x.length * 1000.0 / rate, 0});
            return r;
        }
        int from = first + rate, to = x.length - 20 * block;
        // The tone's amplitude: the median of 1 ms blocks' least-squares fits.
        List<Double> amps = new ArrayList<>();
        for (int b = from; b + block <= to; b += block) {
            double cc = 0, ss = 0, cs = 0, xc = 0, xs = 0;
            for (int i = b; i < b + block; i++) {
                double c = Math.cos(w * i), s = Math.sin(w * i);
                cc += c * c;
                ss += s * s;
                cs += c * s;
                xc += x[i] * c;
                xs += x[i] * s;
            }
            double det = cc * ss - cs * cs;
            amps.add(Math.hypot((xc * ss - xs * cs) / det, (xs * cc - xc * cs) / det));
        }
        if (amps.isEmpty()) return r;
        Double[] a = amps.toArray(new Double[0]);
        Arrays.sort(a);
        r.amp = a[a.length / 2];
        for (int n = from; n < to - 1; n++) {
            if (Math.abs(x[n + 1] - c2 * x[n] + x[n - 1]) / r.amp > 0.03) {
                double ms = (n - first) * 1000.0 / rate;
                if (r.clicks.isEmpty() || ms - r.clicks.get(r.clicks.size() - 1) >= 10) r.clicks.add(ms);
            }
        }
        int quietFrom = -1;
        for (int b = from; b + block <= to; b += block) {
            double e = 0;
            for (int i = b; i < b + block; i++) e += x[i] * x[i];
            boolean quiet = Math.sqrt(e / block) < r.amp / Math.sqrt(2) * 0.1;
            if (quiet && quietFrom < 0) quietFrom = b;
            if (!quiet && quietFrom >= 0) {
                double at = (quietFrom - first) * 1000.0 / rate, end = (b - first) * 1000.0 / rate;
                boolean soft = true;
                for (double k : r.clicks) soft &= Math.abs(k - at) >= 5 && Math.abs(k - end) >= 5;
                r.gaps.add(new double[]{at, end - at, soft ? 1 : 0});
                quietFrom = -1;
            }
        }
        return r;
    }

    int softGaps() {
        int n = 0;
        for (double[] g : gaps) if (g[2] > 0) n++;
        return n;
    }

    @Override
    public String toString() {
        StringBuilder b = new StringBuilder(String.format(Locale.US, "%d clicks, %d gaps (%d soft)", clicks.size(),
                gaps.size(), softGaps()));
        for (int i = 0; i < Math.min(5, clicks.size()); i++) {
            b.append(String.format(Locale.US, i == 0 ? ": clicks at %.0f" : ", %.0f", clicks.get(i)));
        }
        if (clicks.size() > 5) b.append(" ms ...");
        else if (!clicks.isEmpty()) b.append(" ms");
        return b.toString();
    }
}
