"""Approximations of the Portal's audio path, for augmentation and evaluation.

What reaches the wake word engine on a Portal+ Gen 2: room sound -> Meta's voice DSP (echo
cancelling of the Portal's own playback, noise suppression) -> 16 kHz mono -> our WebRTC NS +
AGC2 (+ AEC3 against what the app itself plays) -> mic gain. Two effects matter for training:

1. Music the Portal plays itself is mostly cancelled. What is left is a quieter, distorted,
   "gated" residual (loudspeaker nonlinearity the linear AEC cannot model, plus the residual
   echo suppressor's time-frequency gating). `aec_residual` makes that from clean music.
2. Noise suppression gates and thins the speech too when music is loud. `ns_numpy` /
   `ns_torch` imitate a spectral-subtraction suppressor with a random strength and floor.

These are approximations. Real Portal captures (PORTAL_CLIPS.md) are better and take priority
when they exist.
"""

from __future__ import annotations

import numpy as np

SR = 16000


# ----------------------------------------------------------------------------- rooms

def simulate_rirs(n: int, seed: int, room_m, rt60_s, distance_m, max_order: int = 40,
                  max_len: int = SR) -> np.ndarray:
    """(n, max_len) far-field RIRs: a device ~0.3 m from a wall at counter height, a talker
    1.5-5 m away. Direct path at index 16, unit energy (the LiveKit pool's convention)."""
    import pyroomacoustics as pra

    rng = np.random.default_rng(seed)
    out = []
    while len(out) < n:
        dim = np.array([rng.uniform(*room_m[0]), rng.uniform(*room_m[1]), rng.uniform(*room_m[2])])
        rt60 = rng.uniform(*rt60_s)
        try:
            absorption, order = pra.inverse_sabine(rt60, dim)
        except ValueError:  # RT60 not reachable in this room
            continue
        mic = np.array([0.3, rng.uniform(0.5, dim[1] - 0.5), rng.uniform(0.8, 1.2)])
        src = None
        for _ in range(50):
            d = rng.uniform(*distance_m)
            az = rng.uniform(-np.pi / 2.5, np.pi / 2.5)
            cand = mic + np.array([d * np.cos(az), d * np.sin(az), 0.0])
            cand[2] = rng.uniform(1.0, 1.8)  # seated or standing mouth height
            if np.all(cand > 0.3) and np.all(cand < dim - 0.3):
                src = cand
                break
        if src is None:
            continue
        room = pra.ShoeBox(dim, fs=SR, materials=pra.Material(absorption),
                           max_order=int(min(order, max_order)), air_absorption=True)
        room.add_source(src)
        room.add_microphone(mic)
        room.compute_rir()
        out.append(align_rir(np.asarray(room.rir[0][0], np.float32), max_len))
    return np.stack(out)


def align_rir(h: np.ndarray, max_len: int = SR) -> np.ndarray:
    pk = int(np.argmax(np.abs(h)))
    h = h[max(0, pk - 16):][:max_len]
    h = np.pad(h, (0, max_len - len(h)))
    return (h / (np.sqrt((h**2).sum()) + 1e-8)).astype(np.float32)


def reverberate(x: np.ndarray, h: np.ndarray) -> np.ndarray:
    """Convolve and keep the active power of the dry signal."""
    from scipy.signal import fftconvolve

    from common import active_power

    y = fftconvolve(x, h)[: len(x)].astype(np.float32)
    return y * np.sqrt(active_power(x) / active_power(y))


# ----------------------------------------------------------------------------- AEC residual

def aec_residual(music: np.ndarray, rng: np.random.Generator) -> np.ndarray:
    """The Portal's own playback after echo cancelling: nonlinear distortion of a loud, close
    echo path plus a little linear leakage, then gated by a residual echo suppressor."""
    from scipy.signal import fftconvolve, butter, sosfilt

    m = music / (np.abs(music).max() + 1e-9)
    drive = rng.uniform(1.5, 4.0)
    # saturating speaker/amplifier minus its best linear fit: the part a linear AEC cannot model
    sat = np.tanh(m * drive) / drive
    nl = sat - m * (float(np.dot(sat, m)) / (float(np.dot(m, m)) + 1e-9))
    n = int(SR * rng.uniform(0.03, 0.12))
    t = np.arange(n) / SR
    h = rng.standard_normal(n) * np.exp(-t / rng.uniform(0.01, 0.04))
    h[0] += 3.0
    h /= np.sqrt((h**2).sum())
    leak = 10 ** (-rng.uniform(12, 30) / 20)
    res = fftconvolve(nl, h)[: len(m)] + leak * fftconvolve(m, h)[: len(m)]
    # residual echo suppressor: random time-frequency gating ("musical noise")
    res = _gate(res, rng, keep=rng.uniform(0.3, 0.7), floor_db=rng.uniform(-30, -12))
    sos = butter(2, rng.uniform(80, 200), "highpass", fs=SR, output="sos")  # small speaker
    return sosfilt(sos, res).astype(np.float32)


def _stft(x: np.ndarray, n_fft: int = 512, hop: int = 128):
    from scipy.signal import stft

    return stft(x, fs=SR, nperseg=n_fft, noverlap=n_fft - hop, boundary="even")[2]


def _istft(S, length: int, n_fft: int = 512, hop: int = 128) -> np.ndarray:
    from scipy.signal import istft

    y = istft(S, fs=SR, nperseg=n_fft, noverlap=n_fft - hop, boundary=True)[1]
    y = y[:length]
    return np.pad(y, (0, length - len(y))).astype(np.float32)


def _gate(x: np.ndarray, rng: np.random.Generator, keep: float, floor_db: float) -> np.ndarray:
    from scipy.ndimage import uniform_filter

    S = _stft(x)
    g = (rng.random(S.shape) < keep).astype(np.float32)
    g = uniform_filter(g, size=(3, 3))
    g = np.maximum(g, 10 ** (floor_db / 20))
    return _istft(S * g, len(x))


# ----------------------------------------------------------------------------- noise suppression

def ns_numpy(x: np.ndarray, rng: np.random.Generator, floor_db=(-25, -10), oversub=(1.0, 2.5)) -> np.ndarray:
    """Spectral-subtraction noise suppressor: noise floor = 20th percentile of each bin's power
    over the clip, gain = max(1 - a * N / P, floor), lightly smoothed. Keeps the peak level."""
    from scipy.ndimage import uniform_filter1d

    S = _stft(x)
    P = np.abs(S) ** 2
    N = np.quantile(P, 0.2, axis=1, keepdims=True)
    a = rng.uniform(*oversub)
    floor = 10 ** (rng.uniform(*floor_db) / 20)
    g = np.maximum(1 - a * N / (P + 1e-10), floor)
    g = uniform_filter1d(g, size=3, axis=1)
    y = _istft(S * g, len(x))
    return y * (np.abs(x).max() / (np.abs(y).max() + 1e-9))


def ns_torch(x, p: float, floor_db=(-25, -10), oversub=(1.0, 2.5), gen=None, quantize: bool = False):
    """`ns_numpy` for a batch (B, T) on the GPU, applied to a share `p` of the rows."""
    import torch
    import torch.nn.functional as F

    B, T = x.shape
    dev = x.device
    m = torch.rand(B, device=dev, generator=gen) < p
    if p <= 0 or not bool(m.any()):
        return x
    xs = x[m]
    b = xs.shape[0]
    win = torch.hann_window(512, device=dev)
    S = torch.stft(xs, 512, 128, window=win, return_complex=True)  # (b, F, N)
    P = S.real**2 + S.imag**2
    k = max(0, int(0.2 * P.shape[2]) - 1)
    N = P.sort(dim=2).values[:, :, k : k + 1]
    a = torch.rand(b, 1, 1, device=dev, generator=gen) * (oversub[1] - oversub[0]) + oversub[0]
    fdb = torch.rand(b, 1, 1, device=dev, generator=gen) * (floor_db[1] - floor_db[0]) + floor_db[0]
    g = torch.maximum(1 - a * N / (P + 1e-10), 10 ** (fdb / 20))
    g = F.avg_pool1d(g.reshape(-1, 1, g.shape[2]), 3, 1, 1, count_include_pad=False).reshape(g.shape)
    y = torch.istft(S * g, 512, 128, window=win, length=T)
    y = y * (xs.abs().amax(1, keepdim=True) / (y.abs().amax(1, keepdim=True) + 1e-9))
    y = y.clamp(-1, 1)
    if quantize:
        y = torch.round(y * 32767) / 32767
    out = x.clone()
    out[m] = y
    return out
