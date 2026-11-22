#!/usr/bin/env python3
"""Generate DCS (Digital Coded Squelch) test WAV files.

DCS is a sub-audible baseband signal: a 23-bit Golay(23,12) word is sent
continuously as NRZ levels at 134.4 bps (not as audio-frequency FSK tones),
low-pass filtered so it stays below ~300 Hz.

Word layout, in transmit order:
  9 code bits (octal code, LSB first), then 0 0 1, then 11 Golay parity bits.
Parity uses the generator polynomial x^11+x^10+x^6+x^5+x^4+x^2+1 (0xC75).

Usage:
  python3 dcs_tones.py                  # 023 025 031 032 131
  python3 dcs_tones.py 073 754 --inverted --level -15
"""
import argparse

import numpy as np
from scipy.io import wavfile
from scipy.signal import butter, lfilter

BIT_RATE = 134.4
GOLAY_POLY = 0xC75


def dcs_word(code):
    """Return the 23 bits of the DCS word for an octal code string, in transmit order."""
    value = int(code, 8)
    if not 0 <= value <= 0o777:
        raise ValueError(f"DCS code must be 000-777 octal: {code}")
    data12 = 0x800 | value                      # code bits 0-8, fixed "001" in bits 9-11
    remainder = data12 << 11
    for shift in range(11, -1, -1):
        if remainder & (1 << (shift + 11)):
            remainder ^= GOLAY_POLY << shift
    parity = remainder & 0x7FF
    return [(data12 >> i) & 1 for i in range(12)] + [(parity >> i) & 1 for i in range(11)]


def generate_dcs_wav(code, duration=3.0, sample_rate=44100, level_db=-20.0,
                     inverted=False, output=None):
    bits = np.array(dcs_word(code))
    n = int(duration * sample_rate)
    # Fractional bit timing so 134.4 bps doesn't drift at sample rates it doesn't divide evenly.
    bit_index = (np.arange(n) * BIT_RATE / sample_rate).astype(np.int64) % len(bits)
    signal = np.where(bits[bit_index] == 1, 1.0, -1.0)
    if inverted:
        signal = -signal

    b, a = butter(2, 300.0 / (sample_rate / 2))
    signal = lfilter(b, a, signal) * 10 ** (level_db / 20.0)

    if output is None:
        output = f"DCS_{code}{'_inv' if inverted else ''}.wav"
    wavfile.write(output, sample_rate, np.clip(signal * 32767, -32768, 32767).astype(np.int16))
    print(f"Written: {output}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("codes", nargs="*", default=["023", "025", "031", "032", "131"],
                        help="octal DCS codes")
    parser.add_argument("--duration", type=float, default=3.0, help="seconds (default 3)")
    parser.add_argument("--rate", type=int, default=44100, help="sample rate (default 44100)")
    parser.add_argument("--level", type=float, default=-20.0, help="peak level in dBFS (default -20)")
    parser.add_argument("--inverted", action="store_true", help="generate inverted polarity")
    args = parser.parse_args()
    for c in args.codes:
        generate_dcs_wav(c, args.duration, args.rate, args.level, args.inverted)
