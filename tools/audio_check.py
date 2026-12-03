#!/usr/bin/env -S uv run --script
# SPDX-License-Identifier: GPL-3.0-or-later
# /// script
# requires-python = ">=3.10"
# dependencies = ["numpy"]
# ///
"""Proof that the receiver's sound has no clicks: a 997 Hz sine through the whole path, and what came out of it.

    tools/audio_check.py opus OUT.bin [seconds]   the sine as 5 ms Opus packets (libopus, as luchd sends them), for
                                                  AudioQualityTest (adb push OUT.bin /data/local/tmp/luch-sine.opus)
    tools/audio_check.py check TAP.wav [--json]   every discontinuity in a receiver's tap (AudioTap, a debug build)
    tools/audio_check.py selftest                 the detector against made-up faults

The tap is cut into 1 ms blocks; in each a sine of the tone's frequency is fitted (least squares, so a block need not
hold whole periods). A discontinuity is a block where the fitted phase jumps by more than 0.2 rad against its
neighbours (a dropped or repeated single frame, what the playout does on purpose at up to 0.1 %, is 0.13 rad at
997 Hz and counted apart as a slip), where the level dips by more than 1 dB, or where what is left after the fit
(THD+N) rises 20 dB over the file's own floor. Joined blocks are one discontinuity. The first second of sound and
its last half second are left out (the start's fade in, the end).
"""
import json
import struct
import subprocess
import sys
import tempfile

import numpy as np

RATE = 48000
TONE = 997.0
BLOCK = 48  # 1 ms


def read_wav(path):
    with open(path, "rb") as f:
        data = f.read()
    if data[:4] != b"RIFF" or data[8:12] != b"WAVE":
        raise SystemExit(f"{path}: not a WAV file")
    pos, fmt, pcm = 12, None, None
    while pos + 8 <= len(data):
        cid, size = data[pos:pos + 4], struct.unpack("<I", data[pos + 4:pos + 8])[0]
        body = data[pos + 8:pos + 8 + size]
        if cid == b"fmt ":
            fmt = struct.unpack("<HHIIHH", body[:16])
        elif cid == b"data":
            pcm = body if size else data[pos + 8:]   # a tap cut short has no size yet
        pos += 8 + size + (size & 1)
        if cid == b"data" and size == 0:
            break
    if fmt is None or pcm is None or fmt[0] != 1 or fmt[5] != 16:
        raise SystemExit(f"{path}: not 16-bit PCM")
    channels, rate = fmt[1], fmt[2]
    x = np.frombuffer(pcm[:len(pcm) // (2 * channels) * 2 * channels], dtype="<i2").reshape(-1, channels)
    return rate, x[:, 0].astype(np.float64) / 32768.0


def tone_frequency(x, rate):
    """The tone's frequency in the tap: FFT peak, refined by a parabola over the three bins around it."""
    n = min(len(x), 1 << 20)
    seg = x[len(x) // 2 - n // 2: len(x) // 2 + n // 2] * np.hanning(n)
    spec = np.abs(np.fft.rfft(seg))
    k = int(np.argmax(spec[1:])) + 1
    a, b, c = np.log(spec[k - 1:k + 2] + 1e-30)
    return (k + 0.5 * (a - c) / (a - 2 * b + c)) * rate / n


def blocks(x, rate, f, block):
    """Per block: amplitude, phase (against a sine of frequency f started at sample 0) and residual rms."""
    nb = len(x) // block
    x = x[:nb * block].reshape(nb, block)
    t = np.arange(nb * block).reshape(nb, block) / rate
    c, s = np.cos(2 * np.pi * f * t), np.sin(2 * np.pi * f * t)
    # Least squares of x ≈ a·cos + b·sin, block by block.
    cc, ss, cs = (c * c).sum(1), (s * s).sum(1), (c * s).sum(1)
    xc, xs = (x * c).sum(1), (x * s).sum(1)
    det = cc * ss - cs * cs
    a = (xc * ss - xs * cs) / det
    b = (xs * cc - xc * cs) / det
    resid = x - (a[:, None] * c + b[:, None] * s)
    amp = np.hypot(a, b)
    return amp, np.arctan2(-b, a), np.sqrt((resid ** 2).mean(1))


def analyse(x, rate, tone=None):
    f = tone or tone_frequency(x, rate)
    block = max(8, round(rate / 1000))
    amp, ph, res = blocks(x, rate, f, block)
    level = np.median(amp[amp > 0]) if np.any(amp > 0) else 0
    on = np.nonzero(amp > level * 0.1)[0] if level > 0 else np.array([], dtype=int)
    if len(on) == 0:
        return {"seconds": 0, "error": "no tone"}
    first, last = on[0] + 1000, on[-1] - 500
    if last <= first + 100:
        return {"seconds": 0, "error": "too short"}
    amp, ph, res = amp[first:last], ph[first:last], res[first:last]
    # The phase of the block against the last: a constant step for a frequency a little off, plus any fault.
    d = np.angle(np.exp(1j * np.diff(ph)))
    k = 201
    pad = np.pad(d, k // 2, mode="edge")
    trend = np.array([np.median(pad[i:i + k]) for i in range(0, len(d))]) if len(d) < 20000 else running_median(d, k)
    jump = np.abs(np.angle(np.exp(1j * (d - trend))))
    jump = np.concatenate([[0.0], jump])
    thdn = 20 * np.log10(res / np.maximum(amp / np.sqrt(2), 1e-12) + 1e-12)
    floor = float(np.median(thdn))
    lvl = 20 * np.log10(np.maximum(amp, 1e-12) / level)
    slip_rad = 2 * np.pi * f / rate
    resid_flag = thdn > floor + 20
    # A block whose residual is a single frame dropped or repeated inside it (the playout's own slips, on purpose)
    # is no fault: fitted again with a phase step of one frame at any point, it is back near the floor.
    slipped = np.zeros(len(amp), dtype=bool)
    for b in np.nonzero(resid_flag & (jump <= 0.2) & (lvl >= -1.0))[0]:
        s0 = (first + b) * block
        if slip_fits(x[s0:s0 + block], s0, rate, f, slip_rad) <= max(floor + 20, -60):
            slipped[b] = True
    edge = (jump > 0.5 * slip_rad) & (jump <= 0.2) & ~np.roll(slipped, 1) & ~slipped
    bad = (jump > 0.2) | (lvl < -1.0) | (resid_flag & ~slipped)
    slip = slipped | edge
    events = []
    i = 0
    idx = np.nonzero(bad)[0]
    while i < len(idx):
        j = i
        while j + 1 < len(idx) and idx[j + 1] - idx[j] <= 3:
            j += 1
        s, e = idx[i], idx[j]
        events.append({"at_s": round((first + s) * block / rate, 3), "ms": int(e - s + 1),
                       "jump_rad": round(float(jump[s:e + 1].max()), 3),
                       "dip_db": round(float(lvl[s:e + 1].min()), 1),
                       "thdn_db": round(float(thdn[s:e + 1].max()), 1)})
        i = j + 1
    seconds = (last - first) * block / rate
    return {"seconds": round(seconds, 1), "tone_hz": round(f, 3),
            "drift_ppm": round((f / TONE - 1) * 1e6, 1),
            "discontinuities": len(events), "per_minute": round(len(events) / seconds * 60, 2),
            "slips": int(slip.sum()), "thdn_db": round(floor, 1),
            "level_dbfs": round(20 * np.log10(level), 1), "events": events[:40]}


def slip_fits(seg, s0, rate, f, slip_rad):
    """THD+N (dB) of the best fit of a sine with a phase step of one frame (either way) at any frame of seg, the
    frames at the step aside."""
    n = np.arange(len(seg))
    w = 2 * np.pi * f * (s0 + n) / rate
    best = np.inf
    for delta in (slip_rad, -slip_rad):
        for k in range(1, len(seg)):
            ph = w + delta * (n >= k)
            # The frame at the join is a mean of two (the playout smooths it): left out of the fit.
            keep = (n != k - 1) & (n != k)
            m = np.stack([np.cos(ph), np.sin(ph)], 1)
            coef, *_ = np.linalg.lstsq(m[keep], seg[keep], rcond=None)
            r = (seg - m @ coef)[keep]
            amp = np.hypot(*coef)
            best = min(best, 20 * np.log10(np.sqrt((r ** 2).mean()) / max(amp / np.sqrt(2), 1e-12) + 1e-12))
    return best


def running_median(d, k):
    """A median over k blocks, in chunks: fast enough for ten minutes of 1 ms blocks."""
    from numpy.lib.stride_tricks import sliding_window_view
    pad = np.pad(d, k // 2, mode="edge")
    out = np.empty(len(d))
    step = 50000
    for s in range(0, len(d), step):
        w = sliding_window_view(pad[s:s + step + k - 1], k)
        out[s:s + len(w)] = np.median(w, axis=1)
    return out


def sine(seconds, rate=RATE, f=TONE, gain=0.25):
    return gain * np.sin(2 * np.pi * f * np.arange(int(seconds * rate)) / rate)


def selftest():
    ok = True

    def expect(name, x, want_min, want_max):
        nonlocal ok
        r = analyse(x, RATE, TONE)
        n = r["discontinuities"]
        good = want_min <= n <= want_max
        ok &= good
        print(f"{'ok ' if good else 'BAD'} {name}: {n} discontinuities, {r['slips']} slips, "
              f"THD+N {r['thdn_db']} dB")

    clean = np.round(sine(20) * 32767) / 32768
    expect("clean", clean, 0, 0)
    # The playout's slips: a frame dropped (folded into the one before) or repeated (the mean of its neighbours),
    # once every 1000 frames, 0.1 %.
    x = list(clean)
    out, i = [], 0
    while i < len(x):
        if i % 1000 == 999 and i + 1 < len(x):
            out[-1] = (out[-1] + x[i]) / 2
            i += 1
            continue
        out.append(x[i])
        i += 1
    expect("0.1 % dropped frames", np.array(out), 0, 0)
    out = []
    for i, v in enumerate(x):
        if i % 1000 == 999:
            out.append((out[-1] + v) / 2)
        out.append(v)
    expect("0.1 % repeated frames", np.array(out), 0, 0)
    # A tail cut off without a fade (a full track dropping what does not fit): 30 cuts of 2-5 ms.
    rng = np.random.default_rng(1)
    y, cuts = clean.copy(), sorted(rng.choice(np.arange(2 * RATE, 18 * RATE), 30, replace=False))
    parts, last = [], 0
    for c in cuts:
        parts.append(y[last:c])
        last = c + int(rng.integers(96, 240))
    parts.append(y[last:])
    expect("30 cuts without a fade", np.concatenate(parts), 30, 30)
    # A lost 5 ms frame stood in for (Conceal): fade out 3 ms, silence, fade in 3 ms: a dip, counted.
    y = clean.copy()
    for c in cuts[:10]:
        fade = 144
        y[c:c + fade] *= np.linspace(1, 0, fade)
        y[c + fade:c + 240] = 0
        y[c + 240:c + 240 + fade] *= np.linspace(0, 1, fade)
    expect("10 concealed frames", y, 10, 10)
    # An underrun: 10 ms of zeros out of nowhere.
    y = clean.copy()
    for c in cuts[:5]:
        y[c:c + 480] = 0
    expect("5 underruns", y, 5, 5)
    # Clock drift of 200 ppm on its own is no fault.
    expect("200 ppm off", np.round(sine(20, f=TONE * 1.0002) * 32767) / 32768, 0, 0)
    return ok


def ogg_packets(data):
    """The packets of an Ogg stream, in order."""
    pos, packet, out = 0, b"", []
    while pos + 27 <= len(data):
        if data[pos:pos + 4] != b"OggS":
            raise SystemExit("bad Ogg page")
        nseg = data[pos + 26]
        lacing = data[pos + 27:pos + 27 + nseg]
        body = pos + 27 + nseg
        for l in lacing:
            packet += data[body:body + l]
            body += l
            if l < 255:
                out.append(packet)
                packet = b""
        pos = body
    return out


def make_opus(path, seconds):
    """The sine in 5 ms CBR Opus packets, as luchd encodes (lowdelay, 128 kbit/s): a 19-byte OpusHead, then packets.

    File: u32 count, then each packet as u16 length + bytes; the first is the OpusHead.
    """
    with tempfile.NamedTemporaryFile(suffix=".ogg") as t:
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                        f"sine=frequency={TONE}:sample_rate={RATE}:duration={seconds}", "-af", "volume=-12dB",
                        "-ac", "2", "-c:a", "libopus", "-application", "lowdelay", "-frame_duration", "5",
                        "-b:a", "128k", "-vbr", "off", t.name], check=True)
        packets = ogg_packets(open(t.name, "rb").read())
    head, packets = packets[0][:19], [p for p in packets[2:]]   # OpusHead, OpusTags, then sound
    with open(path, "wb") as f:
        f.write(struct.pack(">I", len(packets) + 1))
        for p in [head] + packets:
            f.write(struct.pack(">H", len(p)) + p)
    print(f"{path}: OpusHead (pre-skip {struct.unpack('<H', head[10:12])[0]}) and {len(packets)} packets, "
          f"{sum(map(len, packets)) / len(packets):.0f} bytes each")


def main():
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    cmd = sys.argv[1]
    if cmd == "selftest":
        sys.exit(0 if selftest() else 1)
    if cmd == "opus":
        make_opus(sys.argv[2], float(sys.argv[3]) if len(sys.argv) > 3 else 660)
        return
    if cmd == "check":
        rate, x = read_wav(sys.argv[2])
        r = analyse(x, rate)
        if "--json" in sys.argv:
            print(json.dumps(r))
            return
        if "error" in r:
            raise SystemExit(r["error"])
        print(f"{r['seconds']} s of {r['tone_hz']} Hz ({r['drift_ppm']:+} ppm against 997), {r['level_dbfs']} dBFS: "
              f"{r['discontinuities']} discontinuities ({r['per_minute']}/min), {r['slips']} single-frame slips, "
              f"THD+N {r['thdn_db']} dB")
        for e in r["events"]:
            print(f"  {e['at_s']:9.3f} s  {e['ms']:3d} ms  jump {e['jump_rad']} rad  dip {e['dip_db']} dB  "
                  f"THD+N {e['thdn_db']} dB")
        return
    raise SystemExit(__doc__)


if __name__ == "__main__":
    main()
