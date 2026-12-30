#!/usr/bin/env python3
"""Rebuilds src/main/resources/mixer-hrtf/*.wav from the original datasets (standard library only).

usage: build_bundled_hrtf.py <KEMAR diffuse.zip> <SADIE II D1.zip> <BBC irs directory> <output directory>

  https://sound.media.mit.edu/resources/KEMAR/diffuse.zip
  https://zenodo.org/records/10886409/files/D1.zip
  https://github.com/bbc/bbcrd-brirs (ambix-configs/irs/BBCRD_LR_M*.wav)

Each output is a 14-channel WAV in the HeSuVi 7.1 layout. See NOTICE.txt there for licences.
"""
import io
import math
import struct
import sys
import wave
import zipfile

# HeSuVi channel of (left ear, right ear).
CHANNELS = {"FL": (0, 1), "SL": (2, 3), "BL": (4, 5), "FC": (6, 13), "FR": (8, 7), "SR": (10, 9), "BR": (12, 11)}


def read(archive, name):
    with wave.open(io.BytesIO(archive.read(name))) as w:
        assert w.getnchannels() == 2, name
        width, raw = w.getsampwidth(), w.readframes(w.getnframes())
        full = float(1 << (8 * width - 1))
        x = [int.from_bytes(raw[i:i + width], "little", signed=True) / full for i in range(0, len(raw), width)]
        return w.getframerate(), x[0::2], x[1::2]


def write(path, rate, speakers):
    """speakers: name -> (left ear, right ear)"""
    out = [None] * 14
    for name, ears in speakers.items():
        for ear, channel in enumerate(CHANNELS[name]):
            out[channel] = ears[ear]
    for side in ("L", "R"):  # a left speaker must be louder in the left ear, and the reverse
        for pos in "FSB":
            left, right = (sum(v * v for v in ear) for ear in speakers[pos + side])
            assert (left > right) == (side == "L"), (path, pos + side, left, right)
    scale = 0.9 * 8388607 / max(abs(v) for c in out for v in c)
    data = b"".join(round(c[i] * scale).to_bytes(3, "little", signed=True) for i in range(len(out[0])) for c in out)
    with wave.open(path, "wb") as w:
        w.setnchannels(14)
        w.setsampwidth(3)
        w.setframerate(rate)
        w.writeframes(data)
    print(path, rate, len(out[0]), "samples")


def kemar(archive, path):
    # Azimuth runs clockwise, right half only: the left half is its mirror image.
    speakers = {}
    for pos, az in (("F", 30), ("S", 90), ("B", 135)):
        rate, left, right = read(archive, f"elev0/H0e{az:03d}a.wav")
        speakers[pos + "R"] = (left, right)
        speakers[pos + "L"] = (right, left)
    rate, left, right = read(archive, "elev0/H0e000a.wav")
    speakers["FC"] = (left, right)
    write(path, rate, speakers)


def sadie_speakers(archive, kind, front):
    # Azimuth runs counterclockwise.
    speakers = {}
    for name, az in (("FC", 0), ("FL", front), ("SL", 90), ("BL", 135), ("FR", 360 - front), ("SR", 270), ("BR", 225)):
        rate, left, right = read(archive, f"D1/D1_{kind}_WAV/48K_24bit/azi_{az},0_ele_0,0.wav")
        speakers[name] = (left, right)
    return rate, speakers


def sadie(archive, kind, front, path):
    write(path, *sadie_speakers(archive, kind, front))


def bbc(directory, path):
    # Azimuth runs counterclockwise. Files are 48 kHz stereo 32-bit float, which the wave module cannot read.
    n = 12000  # 0.25 s of the 0.34 s, faded out
    speakers = {}
    for name, az in (("FC", "+000"), ("FL", "+030"), ("SL", "+090"), ("BL", "+135"), ("FR", "-030"), ("SR", "-090"), ("BR", "-135")):
        with open(f"{directory}/BBCRD_LR_M{az}.wav", "rb") as f:
            b = f.read()
        at = b.index(b"fmt ")
        assert struct.unpack("<HHI", b[at + 8:at + 16]) == (3, 2, 48000), az
        at = b.index(b"data") + 8
        x = struct.unpack(f"<{n * 2}f", b[at:at + n * 8])
        fade = [1.0 if i < n - 3000 else 0.5 + 0.5 * math.cos(math.pi * (i - n + 3000) / 3000) for i in range(n)]
        speakers[name] = tuple([v * g for v, g in zip(x[ear::2], fade)] for ear in (0, 1))
    write(path, 48000, speakers)


# Left and right gain by position: 0 center, 1 fully left, beyond 1 slightly out of phase on the far side (wider).
NATURAL = dict(
    hrtf_share=0.15,
    position={"FC": 0.0, "FL": 0.8, "SL": 1.3, "BL": 1.1, "FR": -0.8, "SR": -1.3, "BR": -1.1},
    room_energy={"FC": 0.06, "FL": 0.12, "FR": 0.12, "SL": 0.25, "SR": 0.25, "BL": 0.45, "BR": 0.45},
)
# Dry, clear center; wider and roomier around it. HrtfLibrary adds a gentle tone curve on top.
VIVID = dict(
    hrtf_share=0.12,
    position={"FC": 0.0, "FL": 0.9, "SL": 1.4, "BL": 1.25, "FR": -0.9, "SR": -1.4, "BR": -1.25},
    room_energy={"FC": 0.025, "FL": 0.14, "FR": 0.14, "SL": 0.4, "SR": 0.4, "BL": 0.7, "BR": 0.7},
)


def blend(archive, path, hrtf_share, position, room_energy):
    """Music-first blend: position mostly from level differences, a little HRTF, and a quiet real room.

    A full HRTF colors music and weakens it; published measurements of commercial music binauralizers show
    them staying close to plain amplitude panning, plus some decorrelated room sound. The figures below
    are our own choice, made by ear and measurement, not anyone's data.
    """
    start = 8
    rate, dry = sadie_speakers(archive, "HRIR", 30)
    room_rate, room = sadie_speakers(archive, "BRIR", 45)
    assert rate == room_rate

    def energy(ears):
        return sum(v * v for ear in ears for v in ear)

    def onset(ears):
        peak = max(abs(v) for ear in ears for v in ear)
        return next(i for i, pair in enumerate(zip(*ears)) if max(map(abs, pair)) > 0.3 * peak)

    n = int(0.25 * rate)
    unit = 1 / math.sqrt(energy(dry["FC"]))
    speakers = {}
    for name, x in position.items():
        angle = (1 - x) * math.pi / 4
        pan = (math.cos(angle), math.sin(angle))
        first, arrival = onset(dry[name]), onset(room[name])
        skip = arrival + int(0.0025 * rate)  # leave out the direct sound
        tail = [ear[skip:] for ear in room[name]]
        level = math.sqrt(room_energy[name] / energy(tail))
        ears = []
        for ear in (0, 1):
            out = [0.0] * n
            out[start] = pan[ear] * (1 - hrtf_share)
            for i, v in enumerate(dry[name][ear]):
                at = start + i - first
                if 0 <= at < n:
                    out[at] += v * unit * hrtf_share
            for i, v in enumerate(tail[ear]):
                at = start + skip - arrival + i
                if at < n:
                    out[at] += v * level * math.cos(math.pi / 2 * at / n)
            ears.append(out)
        speakers[name] = tuple(ears)
    write(path, rate, speakers)


if __name__ == "__main__":
    kemar_zip, sadie_zip, bbc_dir, out_dir = sys.argv[1:]
    kemar(zipfile.ZipFile(kemar_zip), f"{out_dir}/compact.wav")
    d1 = zipfile.ZipFile(sadie_zip)
    sadie(d1, "HRIR", 30, f"{out_dir}/direct.wav")
    sadie(d1, "BRIR", 45, f"{out_dir}/room.wav")
    blend(d1, f"{out_dir}/natural.wav", **NATURAL)
    blend(d1, f"{out_dir}/vivid.wav", **VIVID)
    bbc(bbc_dir, f"{out_dir}/lounge.wav")
