"""Generate two noise-free DTMB streams from the same local MPEG-TS multiplex."""

import sys
import numpy as np
from scipy.signal import resample_poly
from pathlib import Path


def encode(src, multi):
    # SI 22: C3780, 64QAM, FEC 0.6. SI 10: C1, 4QAM, FEC 0.8.
    N, rate, blocks, per_frame = (120, 2, 6, 3) if multi else (240, 3, 8, 1)
    words = N * per_frame
    checks = 7493 - blocks * 762
    size = per_frame * blocks * 94
    payload = np.unpackbits(src[: size * N].reshape(N, size), axis=1)
    # Scramble per frame, then append ten BCH bits per 752 data bits.
    seq = []
    reg = 169
    for i in range(size * 8):
        b = ((reg >> 13) ^ (reg >> 14)) & 1
        reg = (reg * 2 + b) & 32767
        seq.append(b)
    payload ^= np.array(seq, dtype=np.uint8)
    m = payload.reshape(-1, 752)
    bch = np.zeros(len(m), dtype=np.uint16)
    for i in range(762):
        bch *= 2
        if i < 752:
            bch += m[:, i]
        bch[bch >= 1024] ^= 1033
    par = ((bch[:, None] >> np.arange(9, -1, -1)) & 1).astype("u1")
    messages = np.hstack((m, par)).reshape(words, blocks * 762)
    # Standard DTMB parity check rows, one packed column per test frame.
    rows = (
        Path(f"app/build/tv-data/dtmb_ldpc_rate{rate}.alist")
        .read_text()
        .splitlines()[-checks:]
    )
    H = np.zeros((checks, 7493), np.uint8)
    for i, r in enumerate(rows):
        for k in map(int, r.split()):
            if k:
                H[i, k - 1] = 1
    x = np.zeros((checks, words), np.uint8)
    for i, r in enumerate(H[:, checks:]):
        x[i] = np.bitwise_xor.reduce(messages[:, r != 0], axis=1)
    a = np.column_stack((H[:, :checks], x))
    piv = []
    for i in range(checks):
        j = len(piv)
        nz = np.flatnonzero(a[j:, i])
        if not len(nz):
            continue
        piv.append(i)
        k = j + nz[0]
        a[[j, k]] = a[[k, j]]
        sub = np.flatnonzero(a[:, i])
        a[sub[sub != j]] ^= a[j]
    parity = np.zeros_like(x)
    parity[piv] = a[: len(piv), checks:]
    print("ldpc", len(piv), a[len(piv) :, checks:].sum(), flush=True)
    assert not a[len(piv) :, checks:].any()
    code = np.hstack((parity.T[:, 5:], messages))
    Nf = N + 510
    if multi:
        bits = 1 - np.array(list(map(int, "01000100000010110001001000010110")))
        si = (2 * np.r_[np.ones(4, int), bits] - 1) * 4.5 * (1 + 1j)
        lut = np.array([-7.0, -5.0, -1.0, -3.0, 7.0, 5.0, 1.0, 3.0])
        v = lut[code.reshape(-1, 3) @ np.array([1, 2, 4])]
        data = (v[::2] + 1j * v[1::2]).reshape(N, 3744)
    else:
        bits = 1 - np.array(list(map(int, "01001011111110110001110111100110")))
        si = (2 * np.r_[np.zeros(4, int), bits] - 1) * (1 + 1j)
        pn = [0] * 9 + [1]
        for n in range(585):
            pn.append(pn[n] ^ pn[n + 7])
        header = (1 - 2 * np.array(pn)) * (1 + 1j)
        data = (code[:, ::2] * 2.0 - 1) + 1j * (code[:, 1::2] * 2.0 - 1)
    # Mode 2 convolutional interleaver with a full 510-frame drain.
    body = np.tile(data, (6, 1))[:Nf].reshape(-1, 52)
    for k in range(52):
        body[:, k] = np.roll(body[:, k], k * 720)
    if multi:
        mapping = (
            np.arange(3780)
            .reshape(7, 5, 2, 2, 3, 3, 3)
            .transpose(6, 5, 4, 3, 2, 1, 0)
            .ravel()
        )
        idx = (
            np.array([0, 140, 279, 419])[None, :] + 420 * np.arange(9)[:, None]
        ).ravel()
        mask = np.ones(3780, bool)
        mask[idx] = False
        physical = np.empty((Nf, 3780), complex)
        physical[:, mapping[idx]] = si
        physical[:, mapping[mask]] = body.reshape(-1, 3744)
        ofdm = np.fft.ifft(physical, axis=1) * np.sqrt(3780 / 42)
        seq = list(map(int, "10110000"))
        for j in range(412):
            seq.append(seq[j] ^ seq[j + 2] ^ seq[j + 3] ^ seq[j + 7])
        n = np.arange(Nf) % 225
        n = np.minimum(n, 224 - n)
        phase = np.where(n % 2, (n + 1) // 2, -(n // 2))
        pn = (1 - 2 * np.array(seq))[
            (np.arange(420)[None, :] + phase[:, None] - 82) % 255 + 82
        ] * (1 + 1j)
        frames = np.column_stack((pn, ofdm)).ravel()
    else:
        body = body.reshape(-1, 3744)
        frames = np.column_stack(
            (np.tile(header, (len(body), 1)), np.tile(si, (len(body), 1)), body)
        ).ravel()
    samples = resample_poly(frames, 250, 189) * (380 if multi else 500)
    return np.column_stack([samples.real, samples.imag]).astype("<i2")


if __name__ == "__main__":
    folder = Path(sys.argv[1])
    src = np.fromfile(folder / "test.ts", dtype=np.uint8)
    encode(src, False).tofile(folder / "test.iq")
    encode(src, True).tofile(folder / "test.ofdm")
