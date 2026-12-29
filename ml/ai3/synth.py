"""AI-3 합성 결함 생성기. 실제 RAW가 모이기 전 사전학습용 (설계 문서 4절).

프레임(512x512, Bayer를 2x2로 묶은 RGGB 4채널)을 만들고, 정규화는 프레임 전체 통계로 한 뒤 256 타일 4장으로 자른다.
타일마다 따로 정규화하면 타일을 다 덮은 구름이 배경으로 사라진다. 앱도 프레임 통계를 써야 한다.

  python synth.py     # 자체 점검
"""
from __future__ import annotations

import numpy as np

CLASSES = ["ok", "cloud", "trail", "hotpixel", "bloom"]
OK, CLOUD, TRAIL, HOT, BLOOM = range(5)
SIZE, TILE = 512, 256
YY, XX = np.mgrid[0:SIZE, 0:SIZE].astype(np.float32)


def normalize(x: np.ndarray) -> np.ndarray:
    """per_channel_median_mad. x: C,H,W (프레임 전체)."""
    s = x[:, ::4, ::4].reshape(len(x), -1)
    med = np.median(s, axis=1)
    mad = 1.4826 * np.median(np.abs(s - med[:, None]), axis=1)
    return (x - med[:, None, None]) / np.maximum(mad, 1e-3)[:, None, None]


def fractal(r: np.random.Generator, base: int) -> np.ndarray:
    """0~1 프랙털 잡음."""
    out = np.zeros((SIZE, SIZE), np.float32)
    amp, n = 1.0, base
    while n <= 64:
        g = r.standard_normal((n + 2, n + 2)).astype(np.float32)
        p = np.arange(SIZE, dtype=np.float32) * n / SIZE
        i = p.astype(int)
        f = p - i
        f = f * f * (3 - 2 * f)
        rows = g[i] * (1 - f)[:, None] + g[i + 1] * f[:, None]
        out += amp * (rows[:, i] * (1 - f) + rows[:, i + 1] * f)
        amp *= 0.5
        n *= 2
    return (out - out.min()) / (np.ptp(out) + 1e-6)


def draw_stars(stars: np.ndarray, sigma: float, dx: float, dy: float) -> np.ndarray:
    out = np.zeros((SIZE, SIZE), np.float32)
    k = int(np.ceil(4 * sigma))
    for x, y, flux in stars:
        cx, cy = x + dx, y + dy
        x0, x1 = max(0, int(cx) - k), min(SIZE, int(cx) + k + 1)
        y0, y1 = max(0, int(cy) - k), min(SIZE, int(cy) + k + 1)
        if x0 < x1 and y0 < y1:
            gx = np.exp(-((np.arange(x0, x1) - cx) ** 2) / (2 * sigma**2))
            gy = np.exp(-((np.arange(y0, y1) - cy) ** 2) / (2 * sigma**2))
            out[y0:y1, x0:x1] += (flux * gy[:, None] * gx).astype(np.float32)
    return out


def make_frame(r: np.random.Generator, shifted: bool = False) -> tuple[np.ndarray, np.ndarray]:
    """→ (5,512,512) 정규화 입력, (512,512) 레이블. shifted=True 는 학습 범위 밖 조건(분포 이동 시험)."""
    gain = r.uniform(0.3, 2.0) if not shifted else r.uniform(2.0, 4.0)
    sky = r.uniform(30, 600)
    read = r.uniform(2, 8) if not shifted else r.uniform(8, 14)
    noise = float(np.sqrt(sky * gain + read**2))
    color = np.array([r.uniform(.45, .8), 1, 1, r.uniform(.5, .9)], np.float32)[:, None, None]
    label = np.zeros((SIZE, SIZE), np.uint8)

    # 정지 장면: 기울기(광해) + 비네팅 + 은하수(어려운 음성: 구름처럼 보이지만 ok) + 별
    a = r.uniform(0, 2 * np.pi)
    grad = 1 + r.uniform(0, .25) * ((XX * np.cos(a) + YY * np.sin(a)) / SIZE)
    vig = 1 - r.uniform(0, .25) * (((XX - 256) ** 2 + (YY - 256) ** 2) / 131072)
    base = sky * grad * vig
    if r.random() < .35:
        base = base + noise * r.uniform(.5, 3) * fractal(r, 2) ** 2
    n = int(r.integers(60, 700))
    stars = np.stack([r.uniform(0, SIZE, n), r.uniform(0, SIZE, n),
                      noise * np.minimum(3 * r.pareto(1.1, n) + 2, 800)], 1)
    psf = r.uniform(.7, 1.6) if not shifted else r.uniform(1.5, 2.2)
    star_now = draw_stars(stars, psf, 0, 0)
    star_ref = draw_stars(stars, psf, r.normal(0, .5), r.normal(0, .5))  # 추적 오차

    # 번짐: 밝은 별 후광 또는 화면 밖 불빛. 매 프레임 같은 자리라 중앙값에도 남는다
    glow = np.zeros((SIZE, SIZE), np.float32)
    if r.random() < .5:
        for _ in range(int(r.integers(1, 4))):
            edge = r.random() < .3
            cx, cy = r.uniform(0, SIZE, 2)
            if edge:
                cx = r.choice([-20, SIZE + 20])
            rad = r.uniform(60, 160) if edge else r.uniform(8, 45)
            peak = noise * r.uniform(8, 150)
            glow += peak / (1 + ((XX - cx) ** 2 + (YY - cy) ** 2) / rad**2 * 4) ** 2
        label[glow > 3 * noise] = BLOOM

    # 구름: 별빛을 가리고(소광) 광해를 반사해 밝아지거나, 어두운 곳에선 어두워진다
    cloud = np.zeros((SIZE, SIZE), np.float32)
    trans = np.ones((SIZE, SIZE), np.float32)
    if r.random() < .5:
        f = fractal(r, int(r.integers(1, 5)))
        op = np.clip((f - r.uniform(.2, .65)) / r.uniform(.1, .4), 0, 1)
        trans = 1 - op * r.uniform(.3, .95)
        cloud = op * noise * r.uniform(3, 40) * (1 if r.random() < .8 else -.3)
        cloud = np.maximum(cloud, -.6 * base)
        label[(np.abs(cloud) > 1.5 * noise) & (label == OK)] = CLOUD

    # 궤적: 위성(실선), 비행기(점선·이중선)
    trail = np.zeros((SIZE, SIZE), np.float32)
    if r.random() < .55:
        for _ in range(int(r.integers(1, 4))):
            th, px, py = r.uniform(0, np.pi), r.uniform(0, SIZE), r.uniform(0, SIZE)
            d = (XX - px) * np.sin(th) - (YY - py) * np.cos(th)
            s = (XX - px) * np.cos(th) + (YY - py) * np.sin(th)
            w = r.uniform(.6, 1.8) if not shifted else r.uniform(.5, 1.0)
            snr = np.exp(r.uniform(np.log(1.5), np.log(60)))  # 픽셀당 SNR
            prof = np.exp(-(d**2) / (2 * w * w))
            if r.random() < .15:
                prof = np.maximum(prof, np.exp(-((d - r.uniform(4, 10)) ** 2) / (2 * w * w)))
            if r.random() < .5:  # 노출 중에 시작하거나 끝난 궤적
                prof = prof * (s > r.uniform(-250, 50)) * (s < r.uniform(60, 400))
            line = prof > .3
            if r.random() < .2:  # 점멸. 레이블은 이어진 선으로 둔다
                prof = prof * (.15 + .85 * (np.sin(s * 2 * np.pi / r.uniform(12, 50)) > 0))
            trail += snr * noise * prof
            label[line] = TRAIL

    clean = (base + star_now + glow) * trans + cloud + trail
    frame = color * clean + r.standard_normal((4, SIZE, SIZE), dtype=np.float32) * np.sqrt(
        np.maximum(color * clean, 1) * gain + read**2)

    # 핫픽셀: 센서에 고정이라 한 채널에만, 중앙값 프레임에도 있다
    k = int(r.integers(0, 120))
    hc, hy, hx = r.integers(0, 4, k), r.integers(0, SIZE, k), r.integers(0, SIZE, k)
    hot = np.zeros((4, SIZE, SIZE), np.float32)
    hot[hc, hy, hx] = noise * np.exp(r.uniform(np.log(8), np.log(300), k)).astype(np.float32)
    frame = np.minimum(frame + hot, 4000)
    label[hy, hx] = HOT

    # 5번째 채널: 정렬 안 된 세션 '픽셀별' 중앙값과의 차이. 구름은 다른 프레임에도 일부 남는다
    if r.random() < .15:
        diff = np.zeros((SIZE, SIZE), np.float32)  # 첫 프레임: 중앙값이 아직 없다
    else:
        m = int(r.integers(3, 17))
        ref = base + star_ref + glow + r.uniform(0, .6) * np.roll(cloud, int(r.integers(10, 80)), 1)
        ref4 = color * ref + r.standard_normal((4, SIZE, SIZE), dtype=np.float32) * noise * 1.25 / m**.5
        diff = (frame - np.minimum(ref4 + hot, 4000)).mean(0)
    x = np.concatenate([frame, diff[None]]).astype(np.float32)
    return normalize(x), label


def tiles(x: np.ndarray, y: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    ij = [(i, j) for i in (0, TILE) for j in (0, TILE)]
    return (np.stack([x[:, i:i + TILE, j:j + TILE] for i, j in ij]),
            np.stack([y[i:i + TILE, j:j + TILE] for i, j in ij]))


def fixed_set(seed: int, frames: int, shifted: bool = False) -> tuple[np.ndarray, np.ndarray]:
    parts = [tiles(*make_frame(np.random.default_rng([seed, i]), shifted)) for i in range(frames)]
    return np.concatenate([p[0] for p in parts]), np.concatenate([p[1] for p in parts])


if __name__ == "__main__":
    import time
    t = time.time()
    X, Y = fixed_set(0, 40)
    print(f"{(time.time() - t) / 40 * 1000:.0f} ms/frame",
          dict(zip(CLASSES, (np.bincount(Y.ravel(), minlength=5) / Y.size).round(4))))
    assert X.shape == (160, 5, TILE, TILE) and np.isfinite(X).all()
    assert set(np.unique(Y)) == set(range(5))
    assert np.array_equal(X[:4], fixed_set(0, 1)[0])                      # 재현 가능
    assert np.median(X[:, 0][Y == TRAIL]) > np.median(X[:, 0][Y == OK]) + 1  # 결함이 실제로 보인다
    print("ok")
