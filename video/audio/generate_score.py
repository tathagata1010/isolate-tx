"""
Generates the launch film's original score and sound design as public/score.wav.

Everything is synthesized here, with no samples and no licensed music, so the film can be published
anywhere. The cue sheet below is timed to src/timeline.ts (30 fps). Re-run after changing scene timing:

    python audio/generate_score.py

Structure (90 s):
  0-27 s   tension: D minor pad, a low heartbeat that speeds up during the bug, hits on the bad moments
  27 s     logo reveal: riser into a deep hit, harmony opens to D major
  27-90 s  confident: brighter major pad, soft pulse, lift at the call to action, resolve and fade
"""
import json
import pathlib
import wave

import numpy as np

SR = 48_000
FPS = 30
ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "public" / "score.wav"
CUES = json.loads((pathlib.Path(__file__).parent / "cues.json").read_text())

SCENES = CUES["scenes"]  # [[name, frames], ...] mirrors timeline.ts
starts = {}
t = 0
for name, frames in SCENES:
    starts[name] = t / FPS
    t += frames
TOTAL = t / FPS + 0.5
N = int(TOTAL * SR)
time = np.arange(N) / SR
rng = np.random.default_rng(7)


def at(scene, local_frame):
    return starts[scene] + local_frame / FPS


def note(n):  # MIDI note -> Hz
    return 440.0 * 2 ** ((n - 69) / 12)


def env(t0, attack, hold, release):
    """Linear attack, hold, exponential-ish release envelope over the whole timeline."""
    e = np.zeros(N)
    a0, a1 = int(t0 * SR), int((t0 + attack) * SR)
    h1 = int((t0 + attack + hold) * SR)
    r1 = int((t0 + attack + hold + release) * SR)
    a1, h1, r1 = min(a1, N), min(h1, N), min(r1, N)
    if a1 > a0:
        e[a0:a1] = np.linspace(0, 1, a1 - a0)
    e[a1:h1] = 1
    if r1 > h1:
        e[h1:r1] = np.linspace(1, 0, r1 - h1) ** 2
    return e


def lowpass(x, cutoff):
    """One-pole low-pass via FFT-free recursion approximated with a moving average cascade."""
    k = max(1, int(SR / (cutoff * 2)))
    kernel = np.ones(k) / k
    for _ in range(2):
        x = np.convolve(x, kernel, mode="same")
    return x


def reverb(x, seconds=3.2, mix=0.35):
    """Convolution with a synthetic decaying-noise impulse response (fast via FFT)."""
    n = int(seconds * SR)
    ir = rng.standard_normal(n) * np.exp(-np.linspace(0, 7, n))
    ir = lowpass(ir, 5000)
    ir /= np.sqrt(np.sum(ir ** 2))
    size = 1 << int(np.ceil(np.log2(len(x) + n)))
    wet = np.fft.irfft(np.fft.rfft(x, size) * np.fft.rfft(ir, size), size)[: len(x)]
    return (1 - mix) * x + mix * wet * 0.6


def pad(chord, t0, t1, bright=0.5, detune=0.12):
    """Warm pad: detuned saw-ish stacks (few harmonics), slow swell, stereo spread."""
    L = np.zeros(N)
    R = np.zeros(N)
    e = env(t0, 2.5, max(0.0, t1 - t0 - 2.5), 3.0)
    idx = e > 0
    tt = time[idx]
    for n in chord:
        f = note(n)
        for side, det in ((L, -detune), (R, detune)):
            ff = f * 2 ** (det / 12)
            wave_ = np.zeros(idx.sum())
            for h in range(1, 6):
                wave_ += (bright ** (h - 1)) * np.sin(2 * np.pi * ff * h * tt + h) / h
            side[idx] += wave_ * e[idx]
    return L, R


def heartbeat(t0, t1, bpm0, bpm1):
    out = np.zeros(N)
    tcur = t0
    while tcur < t1:
        frac = (tcur - t0) / max(1e-6, t1 - t0)
        bpm = bpm0 + (bpm1 - bpm0) * frac
        for offset, amp in ((0.0, 1.0), (0.22, 0.6)):
            s = int((tcur + offset) * SR)
            n = int(0.35 * SR)
            if s + n < N:
                tt = np.arange(n) / SR
                f = 55 * np.exp(-tt * 6) + 38
                out[s:s + n] += amp * np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-tt * 9)
        tcur += 60 / bpm
    return out


def hit(t0, depth=1.0, pitch=60):
    """Cinematic impact: pitched sine drop plus a short noise thump."""
    out = np.zeros(N)
    s = int(t0 * SR)
    n = min(int(2.5 * SR), N - s)
    tt = np.arange(n) / SR
    f = pitch * np.exp(-tt * 3) + 32
    body = np.sin(2 * np.pi * np.cumsum(f) / SR) * np.exp(-tt * 2.2)
    thump = lowpass(rng.standard_normal(n), 900) * np.exp(-tt * 18) * 3
    out[s:s + n] = depth * (body + thump)
    return out


def riser(t_end, length=2.5, amp=0.5):
    out = np.zeros(N)
    s = int((t_end - length) * SR)
    n = int(length * SR)
    tt = np.linspace(0, 1, n)
    noise = rng.standard_normal(n)
    # crude rising filter: blend of progressively less smoothed noise
    smooth = lowpass(noise, 400)
    out[s:s + n] = amp * (smooth * (1 - tt) + noise * tt * 0.35) * tt ** 2.2
    return out


def whoosh(t0, length=0.7, amp=0.25):
    out = np.zeros(N)
    s = int((t0 - length * 0.6) * SR)
    n = int(length * SR)
    if s < 0 or s + n > N:
        return out
    tt = np.linspace(0, 1, n)
    shape = np.sin(np.pi * tt) ** 2
    out[s:s + n] = amp * lowpass(rng.standard_normal(n), 1800) * shape * 4
    return out


def tick(t0, amp=0.12, freq=2400):
    out = np.zeros(N)
    s = int(t0 * SR)
    n = int(0.03 * SR)
    if s + n < N:
        tt = np.arange(n) / SR
        out[s:s + n] = amp * np.sin(2 * np.pi * freq * tt) * np.exp(-tt * 180)
    return out


def chime(t0, notes, amp=0.18):
    """Bright bell for success moments."""
    out = np.zeros(N)
    for i, n_ in enumerate(notes):
        s = int((t0 + i * 0.07) * SR)
        n = min(int(2.0 * SR), N - s)
        tt = np.arange(n) / SR
        f = note(n_)
        out[s:s + n] += amp * (np.sin(2 * np.pi * f * tt) + 0.3 * np.sin(2 * np.pi * f * 2.76 * tt)) * np.exp(-tt * 3)
    return out


L = np.zeros(N)
R = np.zeros(N)
mono = np.zeros(N)

reveal = starts["LogoReveal"]
impact = at(*CUES["reveal"])  # the moment the logo squares separate
end = TOTAL - 0.5

# --- harmony -------------------------------------------------------------------------------------
# Tension (D minor -> Bb -> Gm -> A), then release (D major -> G -> Bm -> A -> D)
tension = [([50, 57, 62, 65], 0.0), ([46, 53, 62, 65], 7.0), ([43, 50, 58, 62], 14.0), ([45, 52, 57, 61], 21.0)]
for i, (ch, t0) in enumerate(tension):
    t1 = tension[i + 1][1] if i + 1 < len(tension) else reveal
    l, r = pad(ch, t0, t1 + 1.0, bright=0.42)
    L += l * 0.10
    R += r * 0.10
release = [([50, 57, 62, 66, 69], reveal), ([43, 55, 59, 62, 67], reveal + 11), ([47, 54, 59, 62, 66], reveal + 22),
           ([45, 52, 57, 61, 64], reveal + 33), ([50, 57, 62, 66, 69, 74], reveal + 44)]
for i, (ch, t0) in enumerate(release):
    t1 = release[i + 1][1] if i + 1 < len(release) else end
    l, r = pad(ch, t0, t1 + 1.0, bright=0.55)
    L += l * 0.13
    R += r * 0.13
    bl, br = pad([ch[0] - 12], t0, t1 + 1.0, bright=0.2, detune=0.03)  # bass under the release
    L += bl * 0.16
    R += br * 0.16

# lift for the call to action: a high octave shimmer that swells in
cta = starts["CallToAction"]
l, r = pad([74, 78, 81, 86], cta - 1.0, end, bright=0.3, detune=0.2)
L += l * 0.05
R += r * 0.05

# --- rhythm --------------------------------------------------------------------------------------
mono += heartbeat(starts["TheBug"] + 1.0, reveal - 2.5, 62, 104) * 0.55
# confident soft pulse after the reveal (8th notes at 100 bpm, quiet)
beat = 60 / 100 / 2
tcur = reveal + 4.0
while tcur < end - 4:
    mono += tick(tcur, amp=0.035, freq=900)
    tcur += beat

# --- sound design --------------------------------------------------------------------------------
for name, _ in SCENES[1:]:
    mono += whoosh(starts[name], amp=0.16)
for c in CUES["ticks"]:
    mono += tick(at(c[0], c[1]), amp=0.05, freq=1800 if c[0] == "ColdOpen" else 2400)
for c in CUES["hits"]:
    mono += hit(at(c[0], c[1]), depth=c[2], pitch=c[3])
for c in CUES["chimes"]:
    mono += chime(at(c[0], c[1]), c[2])
mono += riser(impact, 2.6, 0.45)
mono += hit(impact, depth=1.4, pitch=70)

# --- mix -----------------------------------------------------------------------------------------
L = L + mono
R = R + mono
L = reverb(L)
R = reverb(R)
master = env(0, 1.2, end - 4.2, 3.0)
L *= master
R *= master
# Loudness-normalize (target about -17 dBFS RMS over the film), then a soft limiter whose ceiling is
# -1 dBFS, so the big hits saturate gently instead of dictating the level of everything else.
rms = np.sqrt(np.mean(((L + R) / 2) ** 2))
gain = 10 ** (-17 / 20) / rms
ceiling = 10 ** (-1 / 20)
L = ceiling * np.tanh(L * gain / ceiling)
R = ceiling * np.tanh(R * gain / ceiling)

OUT.parent.mkdir(parents=True, exist_ok=True)
pcm = (np.stack([L, R], axis=1) * 32767).astype("<i2")
with wave.open(str(OUT), "wb") as w:
    w.setnchannels(2)
    w.setsampwidth(2)
    w.setframerate(SR)
    w.writeframes(pcm.tobytes())
print(f"wrote {OUT} ({TOTAL:.1f}s)")
