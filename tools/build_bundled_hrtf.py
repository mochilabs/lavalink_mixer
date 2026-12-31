#!/usr/bin/env python3
"""Rebuilds src/main/resources/mixer-hrtf/sides.wav from SADIE II (standard library only).

usage: build_bundled_hrtf.py <SADIE II D1.zip> <output directory>

  https://zenodo.org/records/10886409/files/D1.zip

The output is how a sound at 110 degrees to either side reaches both ears of the KU100 dummy head: 48 kHz, four
channels, L>L, L>R, R>L, R>R. Both ears share one filter that evens out the tone of the direction and rolls off
the top a little, so only the differences between the ears remain.
"""
import cmath
import io
import math
import sys
import wave
import zipfile

RATE = 48000
START = 8
LENGTH = 512


def fft(x):
    n = len(x)
    if n == 1:
        return list(x)
    even, odd = fft(x[0::2]), fft(x[1::2])
    turned = [cmath.exp(-2j * math.pi * k / n) * v for k, v in enumerate(odd)]
    return [a + b for a, b in zip(even, turned)] + [a - b for a, b in zip(even, turned)]


def minimum_phase(x, size=2048):
    """Same spectrum, energy as early as possible: blends with the original without cancelling parts of it."""
    log = [math.log(abs(v) + 1e-6) for v in fft(x + [0.0] * (size - len(x)))]
    cepstrum = [v.real / size for v in fft(log)]
    fold = [v * (1 if i in (0, size // 2) else 2 if i < size // 2 else 0) for i, v in enumerate(cepstrum)]
    # A second forward transform of the conjugate is the inverse one, up to the scale.
    return [v.real / size for v in fft([cmath.exp(v).conjugate() for v in fft(fold)])][:len(x)]


def lag(a, b, limit=48):
    """Samples by which [b] trails [a]."""
    return max(range(-limit, limit + 1), key=lambda d: sum(v * b[i + d] for i, v in enumerate(a) if 0 <= i + d < len(b)))


class Hrirs:
    def __init__(self, archive):
        self.archive = archive
        self.files = {}
        self.cache = {}
        for name in archive.namelist():
            if "_HRIR_WAV/48K_24bit/azi_" in name and name.endswith(".wav"):
                az, el = name.rsplit("/", 1)[1][4:-4].split("_ele_")
                self.files[name] = self.vector(float(az.replace(",", ".")), float(el.replace(",", ".")))

    @staticmethod
    def vector(az, el):
        a, e = math.radians(az), math.radians(el)
        return (math.cos(e) * math.sin(a), math.cos(e) * math.cos(a), math.sin(e))  # left, front, up

    def nearest(self, direction):
        """The closest measurement as (left ear, right ear), starting at the first arrival."""
        name = max(self.files, key=lambda n: sum(p * q for p, q in zip(self.files[n], direction)))
        if name not in self.cache:
            with wave.open(io.BytesIO(self.archive.read(name))) as w:
                assert (w.getnchannels(), w.getsampwidth(), w.getframerate()) == (2, 3, RATE), name
                raw = w.readframes(w.getnframes())
            x = [int.from_bytes(raw[i:i + 3], "little", signed=True) / 8388608 for i in range(0, len(raw), 3)]
            ears = (x[0::2], x[1::2])
            trail = lag(*ears)  # the time difference between the ears, put back after both became minimum phase
            waits = (START + max(0, -trail), START + max(0, trail))
            self.cache[name] = tuple([0.0] * wait + minimum_phase(ear) for ear, wait in zip(ears, waits))
        return self.cache[name]


def even_tone(ears, size=1024):
    spectra = [fft(list(ear[:size]) + [0.0] * (size - len(ear[:size]))) for ear in ears]
    half = size // 2
    power = [sum(abs(s[k]) ** 2 for s in spectra) for k in range(half + 1)]
    smooth = []
    for k in range(half + 1):
        near = power[int(k / 1.2):min(half + 1, int(k * 1.2) + 2)]
        smooth.append(sum(near) / len(near))
    cap = 8 / math.sqrt(sum(smooth) / len(smooth))
    gain = []
    for k, p in enumerate(smooth):
        shelf = 10 ** (-3 / (1 + (4000 / (k * RATE / size + 1e-3)) ** 2) / 20)
        gain.append(min(cap, 1 / math.sqrt(p + 1e-9)) * shelf)
    log = [math.log(gain[min(k, size - k)]) for k in range(size)]
    cepstrum = [v.real / size for v in fft(log)]
    fold = [v * (1 if i in (0, half) else 2 if i < half else 0) for i, v in enumerate(cepstrum)]
    shape = [cmath.exp(v) for v in fft(fold)]
    out = []
    for s in spectra:
        ear = [v.real / size for v in fft([(a * b).conjugate() for a, b in zip(s, shape)])]
        out.append(ear[START:START + LENGTH])
    fade = LENGTH // 4
    return [[v * (1 if i < LENGTH - fade else 0.5 + 0.5 * math.cos(math.pi * (i - LENGTH + fade) / fade)) for i, v in enumerate(ear)] for ear in out]


if __name__ == "__main__":
    source, out_dir = sys.argv[1:]
    hrirs = Hrirs(zipfile.ZipFile(source))
    near, far = even_tone(hrirs.nearest(Hrirs.vector(110, 0)))
    channels = [near, far, far, near]
    peak = max(abs(v) for c in channels for v in c)
    assert peak < 1, peak
    with wave.open(f"{out_dir}/sides.wav", "wb") as w:
        w.setnchannels(4)
        w.setsampwidth(3)
        w.setframerate(RATE)
        w.writeframes(b"".join(round(c[i] * 8388607).to_bytes(3, "little", signed=True) for i in range(LENGTH) for c in channels))
    print("sides.wav, peak", round(peak, 2))
