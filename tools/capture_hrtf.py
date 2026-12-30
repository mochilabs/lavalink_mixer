#!/usr/bin/env python3
"""Measures a 7.1 headphone virtualizer on your own computer and turns it into an HRTF file for the
mixer (14 channels, HeSuVi order). Standard library only.

  1. capture_hrtf.py make sweep.wav
  2. Turn the virtualizer on, play sweep.wav as 7.1, and record the headphone output digitally
     (WASAPI loopback, 48 kHz stereo, no other sound). Turn volume leveling and dialogue enhancement off.
     Start recording before playback. Export 16- or 24-bit PCM WAV.
  3. capture_hrtf.py extract recording.wav my-hrtf.wav   ->  copy the result into Lavalink's hrtf/ folder

Only fixed, linear behaviour is captured. The result describes someone's product: keep it for yourself.
"""
import cmath
import math
import struct
import sys
import wave

RATE = 48000
SWEEP = 72000  # 1.5 s
SLOT = 120000  # one speaker every 2.5 s
LEAD = 48000
MARGIN = 7200
LENGTH = 24000
# WAV 7.1 channel order; the LFE stays silent.
ORDER = ["FL", "FR", "FC", None, "BL", "BR", "SL", "SR"]
CHANNELS = {"FL": (0, 1), "SL": (2, 3), "BL": (4, 5), "FC": (6, 13), "FR": (8, 7), "SR": (10, 9), "BR": (12, 11)}


def sweep():
    low, high = 20.0, 22000.0
    k = math.log(high / low)
    seconds = SWEEP / RATE
    out = []
    for i in range(SWEEP):
        t = i / RATE
        fade = min(1.0, i / 960, (SWEEP - i) / 240)
        out.append(0.25 * fade * math.sin(2 * math.pi * low * seconds / k * (math.exp(t / seconds * k) - 1)))
    return out


def fft(x):
    """Iterative radix-2; the length must be a power of two."""
    n = len(x)
    bits = n.bit_length() - 1
    a = [x[int(format(i, f"0{bits}b")[::-1], 2)] for i in range(n)]
    size = 2
    while size <= n:
        half = size // 2
        tw = [cmath.exp(-2j * math.pi * i / size) for i in range(half)]
        for start in range(0, n, size):
            lo = a[start:start + half]
            hi = [v * w for v, w in zip(a[start + half:start + size], tw)]
            a[start:start + half] = [p + q for p, q in zip(lo, hi)]
            a[start + half:start + size] = [p - q for p, q in zip(lo, hi)]
        size *= 2
    return a


def make(path):
    s = [round(v * 8388607).to_bytes(3, "little", signed=True) for v in sweep()]
    frames = LEAD + SLOT * 7
    data = bytearray(frames * 24)
    slot = 0
    for channel, name in enumerate(ORDER):
        if name is None:
            continue
        base = LEAD + slot * SLOT
        for i, v in enumerate(s):
            at = (base + i) * 24 + channel * 3
            data[at:at + 3] = v
        slot += 1
    guid = b"\x01\x00\x00\x00\x00\x00\x10\x00\x80\x00\x00\xaa\x00\x38\x9b\x71"
    fmt = struct.pack("<HHIIHHHHI", 0xFFFE, 8, RATE, RATE * 24, 24, 24, 22, 24, 0x63F) + guid
    with open(path, "wb") as f:
        f.write(b"RIFF" + struct.pack("<I", 20 + len(fmt) + len(data)) + b"WAVEfmt " + struct.pack("<I", len(fmt)) + fmt)
        f.write(b"data" + struct.pack("<I", len(data)) + data)
    print(f"{path}: 7.1, {frames / RATE:.1f} s, order {[n for n in ORDER if n]}")


def extract(recording, path):
    with wave.open(recording) as w:
        width = w.getsampwidth()
        if w.getnchannels() != 2 or w.getframerate() != RATE or width not in (2, 3):
            sys.exit("the recording must be a 48 kHz stereo WAV in 16- or 24-bit PCM")
        raw = w.readframes(w.getnframes())
    full = float(1 << (8 * width - 1))
    x = [int.from_bytes(raw[i:i + width], "little", signed=True) / full for i in range(0, len(raw), width)]
    ears = x[0::2], x[1::2]
    peak = max(max(map(abs, e)) for e in ears)
    if peak < 0.001:
        sys.exit("the recording is silent")
    if peak > 0.999:
        print("warning: the recording clips; lower the volume and record again")
    first = next(i for i in range(len(ears[0])) if max(abs(ears[0][i]), abs(ears[1][i])) > 0.03 * peak)
    n = 1 << 17
    ref = fft([complex(v) for v in sweep()] + [0j] * (n - SWEEP))
    floor = 1e-5 * max(abs(v) ** 2 for v in ref)
    out = [None] * 14
    slot = 0
    for name in ORDER:
        if name is None:
            continue
        base = first - MARGIN + slot * SLOT
        slot += 1
        if base + SLOT - MARGIN > len(ears[0]):
            sys.exit(f"the recording ends before the {name} sweep")
        # Both ears at once: left in the real part, right in the imaginary part.
        block = [complex(ears[0][i], ears[1][i]) if 0 <= i < len(ears[0]) else 0j for i in range(base, base + SLOT - MARGIN)]
        spec = fft(block + [0j] * (n - len(block)))
        ratio = [s * r.conjugate() / (abs(r) ** 2 + floor) for s, r in zip(spec, ref)]
        ir = [v.conjugate() / n for v in fft([v.conjugate() for v in ratio])][:LENGTH + MARGIN]
        left, right = [v.real for v in ir], [v.imag for v in ir]
        out[CHANNELS[name][0]], out[CHANNELS[name][1]] = left, right
        balance = 10 * math.log10((sum(v * v for v in left) + 1e-20) / (sum(v * v for v in right) + 1e-20))
        print(f"{name}: left ear minus right ear {balance:+.1f} dB")
    if sum(v * v for v in out[2]) < 1e-3 * sum(v * v for v in out[0]):
        print("warning: the side speakers are almost silent; the player probably sent stereo, not 7.1")
    scale = 0.9 * 8388607 / max(abs(v) for c in out for v in c)
    with wave.open(path, "wb") as w:
        w.setnchannels(14)
        w.setsampwidth(3)
        w.setframerate(RATE)
        w.writeframes(b"".join(round(c[i] * scale).to_bytes(3, "little", signed=True) for i in range(len(out[0])) for c in out))
    print("wrote", path)


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "make":
        make(sys.argv[2])
    elif len(sys.argv) == 4 and sys.argv[1] == "extract":
        extract(sys.argv[2], sys.argv[3])
    else:
        sys.exit(__doc__)
