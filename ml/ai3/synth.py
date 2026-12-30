"""AI-3 합성 결함 생성기. 실제 RAW가 모이기 전 사전학습용 (설계 문서 4절).

프레임(Bayer를 2x2로 묶은 RGGB 4채널)을 만들고, 정규화는 프레임 전체 통계로 한 뒤 256 타일로 자른다.
타일마다 따로 정규화하면 타일을 다 덮은 구름이 배경으로 사라진다. 앱도 프레임 통계를 써야 한다.
입력 정의(채널, 정규화, 클래스)는 contract.json 하나를 앱(Ai.kt, ModelInput.kt)과 같이 쓴다.

  python synth.py          # 자체 점검
  python synth.py golden   # 앱 테스트와 맞추는 golden.json 다시 만들기 (정의를 바꿨을 때만)
"""
from __future__ import annotations

import json
import math
import sys
from functools import lru_cache
from pathlib import Path

import numpy as np

HERE = Path(__file__).parent
CONTRACT = json.loads((HERE / "contract.json").read_text(encoding="utf-8"))
CLASSES = CONTRACT["classes"]
OK, CLOUD, TRAIL, HOT, BLUR = range(5)
SIZE, TILE = 512, 256
WHITE = 4000.0      # 합성은 DN으로 계산하고 마지막에 나눈다. 앱의 packed(블랙 0, 화이트 1)와 같은 단위
MIN_SIGMA = 1e-4
DRIFT = 80 * CONTRACT["medianFrames"]  # 지난 프레임까지 구름이 흘러가는 최대 거리(px)


# ---------- 앱과 같은 식이어야 하는 부분 (ModelInput.kt) ----------

def diff_sigma(c: np.ndarray) -> float:
    """가로 이웃 차이의 MAD로 잰 노이즈. 비네팅·광해 같은 완만한 기울기에 흔들리지 않는다. c: H,W."""
    d = c[:, 1:] - c[:, :-1]
    return float(max(MIN_SIGMA, 1.4826 * np.median(np.abs(d - np.median(d))) / np.sqrt(2)))


def normalize(x: np.ndarray) -> np.ndarray:
    """per_channel_median_diffmad. x: C,H,W (프레임 전체)."""
    med = np.array([np.median(c) for c in x], np.float32)
    sig = np.array([diff_sigma(c) for c in x], np.float32)
    return (x - med[:, None, None]) / sig[:, None, None]


def session_median(past: list[tuple[np.ndarray, float, float]], dx: float, dy: float) -> np.ndarray:
    """지난 프레임 (밝기, dx, dy)들을 현재 프레임(dx, dy)에 정수 픽셀로 맞춘 픽셀별 중앙값. 기록이 없는 곳은 nan."""
    h, w = past[0][0].shape
    cube = np.full((len(past), h, w), np.nan, np.float32)
    for out, (img, px, py) in zip(cube, past):
        sx, sy = int(np.floor(px - dx + .5)), int(np.floor(py - dy + .5))
        if abs(sx) < w and abs(sy) < h:
            out[max(0, -sy):min(h, h - sy), max(0, -sx):min(w, w - sx)] = \
                img[max(0, sy):min(h, h + sy), max(0, sx):min(w, w + sx)]
    cube.sort(0)  # nan은 맨 뒤로 간다
    n = (~np.isnan(cube)).sum(0)[None]
    if n.min() == len(past):
        return (cube[(len(past) - 1) // 2] + cube[len(past) // 2]) / 2
    return ((np.take_along_axis(cube, np.maximum(n - 1, 0) // 2, 0)
             + np.take_along_axis(cube, np.minimum(n // 2, len(past) - 1), 0)) / 2)[0]


def model_input(packed: np.ndarray, past, dx: float = 0., dy: float = 0.) -> np.ndarray:
    """packed (4,H,W) + 지난 프레임들 → 정규화된 (5,H,W)."""
    if past:
        diff = np.nan_to_num(packed.mean(0) - session_median(past, dx, dy))
    else:
        diff = np.zeros(packed.shape[1:], np.float32)  # 첫 프레임
    return normalize(np.concatenate([packed, diff[None]]).astype(np.float32))


# ---------- 장면 ----------

@lru_cache(4)
def grid(h: int, w: int):
    return tuple(np.mgrid[0:h, 0:w].astype(np.float32))


def fractal(r: np.random.Generator, h: int, w: int, cell: float) -> np.ndarray:
    """0~1 프랙털 잡음. cell = 가장 큰 덩어리 크기(px). 프레임이 커져도 구름 크기는 그대로다."""
    out = np.zeros((h, w), np.float32)
    amp = 1.0
    while cell >= 8:
        ny, nx = int(h / cell) + 2, int(w / cell) + 2
        g = r.standard_normal((ny, nx)).astype(np.float32)
        py, px = np.arange(h, dtype=np.float32) / cell, np.arange(w, dtype=np.float32) / cell
        iy, ix = py.astype(int), px.astype(int)
        fy, fx = py - iy, px - ix
        fy, fx = fy * fy * (3 - 2 * fy), fx * fx * (3 - 2 * fx)
        rows = g[iy] * (1 - fy)[:, None] + g[iy + 1] * fy[:, None]
        out += amp * (rows[:, ix] * (1 - fx) + rows[:, ix + 1] * fx)
        amp *= .5
        cell /= 2
    return (out - out.min()) / (np.ptp(out) + 1e-6)


def draw_stars(h: int, w: int, stars: np.ndarray, sigma: float, dx: float, dy: float,
               theta: float = 0., length: float = 0.) -> np.ndarray:
    """stars: n x (x, y, 최고 밝기). length > 0 이면 총광량은 그대로 두고 그 길이의 선으로 번지게 한다."""
    k = int(np.ceil(4 * sigma))
    steps = int(np.ceil(length)) + 1
    t = np.linspace(-length / 2, length / 2, steps) if steps > 1 else np.zeros(1)
    cx = (stars[:, 0] + dx + (t * np.cos(theta))[:, None]).ravel()
    cy = (stars[:, 1] + dy + (t * np.sin(theta))[:, None]).ravel()
    flux = np.tile(stars[:, 2] / steps, steps)
    o = np.arange(-k, k + 1)
    ix, iy = np.floor(cx).astype(int)[:, None] + o, np.floor(cy).astype(int)[:, None] + o
    gx = np.exp(-((ix - cx[:, None]) ** 2) / (2 * sigma**2)) * ((ix >= 0) & (ix < w))
    gy = np.exp(-((iy - cy[:, None]) ** 2) / (2 * sigma**2)) * ((iy >= 0) & (iy < h))
    idx = iy.clip(0, h - 1)[:, :, None] * w + ix.clip(0, w - 1)[:, None, :]
    val = flux[:, None, None] * gy[:, :, None] * gx[:, None, :]
    return np.bincount(idx.ravel(), val.ravel(), minlength=h * w).reshape(h, w).astype(np.float32)


def noise_field(r: np.random.Generator, shape: tuple, frac: float, sigma: float) -> np.ndarray:
    """분산 1 노이즈. 분산의 frac만큼은 σ=sigma px 가우시안으로 흐린 성분(ISP 흔적).

    흰 노이즈와 흐린 노이즈를 따로 만들어 섞은 것과 통계가 같도록 스펙트럼을 한 번에 깎는다.
    """
    n = r.standard_normal(shape, dtype=np.float32)
    if frac <= 0:
        return n
    h, w = shape[-2:]
    gy = np.exp(-2 * (np.pi * sigma * np.fft.fftfreq(h)) ** 2) ** 2
    gx = np.exp(-2 * (np.pi * sigma * np.fft.fftfreq(w)) ** 2) ** 2
    spec = np.sqrt(1 - frac + frac * np.outer(gy / gy.mean(), (gx / gx.mean())[:w // 2 + 1])).astype(np.float32)
    return np.fft.irfft2(np.fft.rfft2(n) * spec, s=(h, w)).astype(np.float32)


def block_median(a: np.ndarray, b: int = 32) -> np.ndarray:
    """별을 뺀 완만한 배경: b px 블록 중앙값을 선형 보간으로 원래 크기까지 늘린다."""
    out = a
    for axis in (0, 1):
        n = out.shape[axis]
        edges = np.linspace(0, n, max(n // b, 1) + 1).astype(int)
        mid = (edges[:-1] + edges[1:] - 1) / 2
        blocks = np.stack([np.median(np.take(out, range(i, j), axis), axis) for i, j in zip(edges, edges[1:])], axis)
        out = np.apply_along_axis(lambda v: np.interp(np.arange(n), mid, v), axis, blocks)
    return out.astype(np.float32)


def dilate(m: np.ndarray) -> np.ndarray:
    p = np.pad(m, 1)
    return np.logical_or.reduce([p[1 + i:p.shape[0] - 1 + i, 1 + j:p.shape[1] - 1 + j]
                                 for i in (-1, 0, 1) for j in (-1, 0, 1)])


def make_frame(r: np.random.Generator, kind: str = "train", size: int | tuple[int, int] = SIZE,
               background: np.ndarray | None = None) -> tuple[np.ndarray, np.ndarray]:
    """→ (5,H,W) 정규화 입력, (H,W) 레이블.

    kind: "train" | "shifted"(학습 범위 밖 노이즈·PSF) | "vignette"(강한 비네팅만)
    background: 결함 없는 실제 packed 프레임 (4,H,W), 블랙 0·화이트 1. 주면 수식 배경·별·비네팅 대신 쓰고
        구름·궤적·핫픽셀만 합성한다. 실제 별만 따로 번지게 할 수 없어 blur는 만들지 않는다.
        핫픽셀을 미리 지운 프레임이어야 한다(안 지우면 ok로 학습된다).
    """
    if background is not None:
        size = background.shape[1:]
    h, w = (size, size) if isinstance(size, int) else size
    yy, xx = grid(h, w)
    area = h * w / SIZE**2
    shifted = kind == "shifted"
    gain = r.uniform(2.0, 4.0) if shifted else r.uniform(.3, 2.0)
    sky = math.exp(r.uniform(math.log(100), math.log(1500)))  # 주 촬영지가 도심: 하늘 배경이 밝다
    read = r.uniform(8, 14) if shifted else r.uniform(2, 8)
    color = np.array([r.uniform(.45, .8), 1, 1, r.uniform(.5, .9)], np.float32)[:, None, None]
    label = np.zeros((h, w), np.uint8)
    corr = (r.uniform(0, .5), r.uniform(.7, 1.5))
    if background is not None:
        bg = background.astype(np.float32) * WHITE
        color = np.ones((4, 1, 1), np.float32)
        base = bg.mean(0)
        noise = float(np.mean([diff_sigma(c) for c in background]) * WHITE)
    else:
        noise = float(np.sqrt(sky * gain + read**2))

    # 정지 장면: 기울기(광해) + 은하수(어려운 음성: 구름처럼 보이지만 ok) + 별
    vig = np.ones((h, w), np.float32)
    stars = np.zeros((0, 3))
    psf = 1.0
    if background is None:
        a = r.uniform(0, 2 * np.pi)
        base = sky * (1 + r.uniform(0, .5) * ((xx * math.cos(a) + yy * math.sin(a)) / max(h, w)))
        if r.random() < .15:  # 도심에서는 은하수가 거의 안 보인다
            base = base + noise * r.uniform(.5, 3) * fractal(r, h, w, 256) ** 2
        n = int(r.integers(60, 700) * area)
        stars = np.stack([r.uniform(0, w, n), r.uniform(0, h, n),
                          noise * np.minimum(3 * r.pareto(1.1, n) + 2, 800)], 1)
        psf = r.uniform(1.5, 2.2) if shifted else r.uniform(.7, 1.6)
        # 렌즈 비네팅: 실제 Fold6는 가장자리가 중앙보다 약 70% 어둡다. 센서에 고정
        r2 = (xx / w - r.uniform(.4, .6)) ** 2 + (yy / h - r.uniform(.4, .6)) ** 2
        vig = 1 - (r.uniform(.65, .8) if kind == "vignette" else r.uniform(0, .75)) * (r2 / r2.max())
    # 구름 뒤에서 가려지고 구름 빛으로 메워지는 하늘. 실제 배경은 별을 빼려고 32px 블록 중앙값을 쓴다
    sky_only = base if background is None else block_median(base)
    local = np.sqrt(np.maximum(base * vig, 0) * gain + read**2) if background is None else np.full((h, w), noise)

    # 별 후광·화면 밖 불빛: 매 프레임 같은 자리라 가중 합성으로 못 없앤다 → 레이블 없는 어려운 음성
    glow = np.zeros((h, w), np.float32)
    if background is None and r.random() < .5:
        for _ in range(int(r.integers(1, 4))):
            edge = r.random() < .3
            cx, cy = r.uniform(0, w), r.uniform(0, h)
            if edge:
                cx = float(r.choice([-20, w + 20]))
            rad = r.uniform(60, 160) if edge else r.uniform(8, 45)
            glow += noise * r.uniform(8, 150) / (1 + ((xx - cx) ** 2 + (yy - cy) ** 2) / rad**2 * 4) ** 2

    # 구름: 별빛은 가리고, 도시 불빛을 반사해 하늘 배경보다 밝다. 도심에서도 드물게(5%) 배경보다 어둡다.
    # 배경은 정확히 op * glare 만큼 변하므로, 레이블이 붙은 구름은 항상 눈에 보이는 밝기 차이가 있다
    cloud = np.zeros((h, w), np.float32)
    trans = np.ones((h, w), np.float32)
    cloudy = r.random() < .5
    if cloudy:
        # 화각 29도/2000px 기준 약 2~15도. 512 조각 안에서는 일부만 보일 수 있다
        # 옆으로 DRIFT만큼 넓게 만들어 지난 프레임은 다른 위치를 잘라 쓴다 (바람에 흘러감)
        f = fractal(r, h, w + DRIFT, r.uniform(128, 1024))
        op = np.clip((f - r.uniform(.2, .65)) / r.uniform(.1, .4), 0, 1)
        depth = r.uniform(.3, .95)
        glare = noise * r.uniform(3, 40) * (1 if r.random() < .95 else -.3)

        def cloud_at(shift, amount=1.):
            o = amount * op[:, shift:shift + w]
            t = 1 - o * depth
            change = np.maximum(o * glare, -.6 * sky_only)
            return t, change + (1 - t) * sky_only, change  # 투과율, 더할 빛, 배경의 실제 밝기 변화

        trans, cloud, change = cloud_at(0)
        label[np.abs(change * vig) > 1.5 * local] = CLOUD

    # 트레일링: 노출 중 추적 오차로 이 프레임의 별만 선으로 번진다. 지난 프레임은 멀쩡하다
    theta, length = 0., 0.
    if background is None and r.random() < .4:
        theta, length = r.uniform(0, np.pi), r.uniform(2, 12)
    star_now = draw_stars(h, w, stars, psf, 0, 0, theta, length)
    if length:
        label[dilate(star_now * trans * vig >= 2 * local)] = BLUR

    # 궤적: 위성(실선), 비행기(점선·이중선)
    trail = np.zeros((h, w), np.float32)
    if r.random() < .55:
        for _ in range(int(r.integers(1, 4))):
            th, px, py = r.uniform(0, np.pi), r.uniform(0, w), r.uniform(0, h)
            d = (xx - px) * math.sin(th) - (yy - py) * math.cos(th)
            s = (xx - px) * math.cos(th) + (yy - py) * math.sin(th)
            wid = r.uniform(.5, 1.0) if shifted else r.uniform(.6, 1.8)
            snr = math.exp(r.uniform(math.log(2.5), math.log(60)))  # 픽셀당 SNR. 더 희미하면 사람도 못 본다
            prof = np.exp(-(d**2) / (2 * wid * wid))
            if r.random() < .15:
                prof = np.maximum(prof, np.exp(-((d - r.uniform(4, 10)) ** 2) / (2 * wid * wid)))
            if r.random() < .5:  # 노출 중에 시작하거나 끝난 궤적
                prof = prof * (s > r.uniform(-250, 50)) * (s < r.uniform(60, 400))
            line = prof > .3
            if r.random() < .2:  # 점멸. 레이블은 이어진 선으로 둔다
                prof = prof * (.15 + .85 * (np.sin(s * 2 * np.pi / r.uniform(12, 50)) > 0))
            trail += snr * local * prof
            label[line] = TRAIL

    # 핫픽셀: 센서에 고정이라 한 채널에만, 지난 프레임에도 같은 자리에 있다
    k = int(r.integers(0, 120) * area)
    hc, hy, hx = r.integers(0, 4, k), r.integers(0, h, k), r.integers(0, w, k)
    hot = np.zeros((4, h, w), np.float32)
    hot[hc, hy, hx] = noise * np.exp(r.uniform(np.log(8), np.log(300), k)).astype(np.float32)
    label[hy, hx] = HOT

    if background is None:
        clean = color * (((base + star_now) * trans + cloud) * vig + glow * trans + trail)
        frame = clean + noise_field(r, (4, h, w), *corr) * np.sqrt(np.maximum(clean, 1) * gain + read**2)
    else:  # 실제 노이즈가 이미 있으니 더해진 빛의 광자 노이즈만 보탠다
        added = np.maximum(cloud + trail, 0)
        frame = bg * trans + cloud + trail + r.standard_normal((4, h, w), dtype=np.float32) * np.sqrt(added * gain)
    frame = np.minimum(frame + hot, WHITE)

    # 5번째 채널: 앱과 같이 최근 medianFrames장을 정수 픽셀로 맞춰 중앙값을 낸다
    past = []
    if r.random() >= .15:  # 15%는 첫 프레임: 기록이 없다
        full = CONTRACT["medianFrames"]
        m = full if r.random() < .7 else int(r.integers(1, full))
        jump = r.uniform(-6, 6, 2) if r.random() < 1 / 3 else np.zeros(2)  # 3장마다 solving 보정 직후
        # 구름에 가려 정렬에 실패하면 앱은 직전 위치를 쓴다 → 몇 px 어긋난 채로 남는다
        ang = r.uniform(0, 2 * np.pi)
        miss = r.uniform(2, 6) * np.array([np.cos(ang), np.sin(ang)]) if r.random() < .1 else np.zeros(2)
        cover = r.uniform(0, 1) if cloudy else 0.
        # 실제 배경은 한 장뿐이라 지난 프레임과 노이즈까지 같다. 공통 노이즈를 넣어 차이 채널에 되살린다
        shared = r.standard_normal((h, w), dtype=np.float32) * noise / 2 if background is not None else 0.
        for i in range(m):
            ox, oy = jump + r.normal(0, .7, 2)
            c = cover * r.uniform(.5, 1)
            t_i, c_i, _ = cloud_at(int(r.integers(10, 80)) * (i + 1), c) if cloudy else (1., 0., 0.)
            if background is None:
                img = ((base + draw_stars(h, w, stars, psf, ox, oy)) * t_i + c_i) * vig + glow * t_i
                std = np.sqrt((np.maximum(color * img, 1) * gain + read**2).sum(0)) / 4
                img = float(color.mean()) * img + noise_field(r, (h, w), *corr) * std
            else:
                ox = oy = 0.
                img = base * t_i + c_i + shared + r.standard_normal((h, w), dtype=np.float32) * noise / 2
            img = np.minimum(img + hot.mean(0), WHITE)
            err = miss + r.normal(0, .1, 2)  # 중심점 측정 오차
            past.append((img / WHITE, ox + err[0], oy + err[1]))
    return model_input((frame / WHITE).astype(np.float32), past), label


def tiles(x: np.ndarray, y: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    h, w = y.shape
    ij = [(i, j) for i in range(0, h - TILE + 1, TILE) for j in range(0, w - TILE + 1, TILE)]
    return (np.stack([x[:, i:i + TILE, j:j + TILE] for i, j in ij]),
            np.stack([y[i:i + TILE, j:j + TILE] for i, j in ij]))


def fixed_set(seed: int, frames: int, kind: str = "train") -> tuple[np.ndarray, np.ndarray]:
    parts = [tiles(*make_frame(np.random.default_rng([seed, i]), kind)) for i in range(frames)]
    return np.concatenate([p[0] for p in parts]), np.concatenate([p[1] for p in parts])


# ---------- 점검 ----------

def golden() -> dict:
    """작은 고정 입력과 정답. 앱 테스트(ModelInputTest.kt)가 같은 파일로 Kotlin 구현을 검사한다."""
    r = np.random.default_rng(7)
    h, w = 12, 16
    packed = r.normal(.1, .01, (4, h, w)).round(5).astype(np.float32)
    past = [(r.normal(.1, .005, (h, w)).round(5).astype(np.float32), dx, dy)
            for dx, dy in [(0., 0.), (1.4, -.6), (-2.5, 3.2), (.5, .5)]]
    x = model_input(packed, past, .8, -.3)
    return {"width": w, "height": h, "packed": [round(float(v), 5) for v in packed.ravel()], "dx": .8, "dy": -.3,
            "past": [{"pixels": [round(float(v), 5) for v in p.ravel()], "dx": dx, "dy": dy} for p, dx, dy in past],
            "input": [round(float(v), 5) for v in x.ravel()]}


def self_check() -> None:
    import time
    n = 40
    t = time.time()
    X, Y = fixed_set(0, n)
    print(f"{(time.time() - t) / n * 1000:.0f} ms/frame",
          {c: round(float(v), 4) for c, v in zip(CLASSES, np.bincount(Y.ravel(), minlength=5) / Y.size)})
    assert X.dtype == np.float32 and X.shape == (n * 4, 5, TILE, TILE) and np.isfinite(X).all()
    assert set(np.unique(Y)) == set(range(5)) and len(CLASSES) == 5
    assert np.array_equal(X[:4], fixed_set(0, 1)[0])                         # 재현 가능
    assert np.median(X[:, 4][Y == TRAIL]) > np.median(X[:, 4][Y == OK]) + 1  # 결함이 실제로 보인다

    # 비네팅 70%에서도 주입한 노이즈를 ±10% 안에서 잰다. 예전 방식(전체 MAD)은 못 한다
    r = np.random.default_rng(1)
    yy, xx = grid(SIZE, SIZE)
    r2 = (xx - 256) ** 2 + (yy - 256) ** 2
    img = .2 * (1 - .7 * r2 / r2.max()) + r.normal(0, .003, (SIZE, SIZE))
    new, old = diff_sigma(img), 1.4826 * np.median(np.abs(img - np.median(img)))
    print(f"비네팅 70%: 주입 σ 0.00300, 이웃 차이 {new:.5f}, 예전 전체 MAD {old:.5f}")
    assert abs(new / .003 - 1) < .1 < abs(old / .003 - 1)

    # 상관 노이즈를 섞어도 분산은 그대로, 이웃 상관만 생긴다
    f = noise_field(r, (SIZE, SIZE), .5, 1.2)
    assert abs(f.std() - 1) < .03 and np.mean(f[:, 1:] * f[:, :-1]) > .2

    # 정수 정렬: 이동한 지난 프레임이 제자리로 오고, 기록이 없는 가장자리는 nan
    a = r.random((20, 30)).astype(np.float32)
    m = session_median([(np.roll(a, (2, 3), (0, 1)), 3.2, 1.9)], 0, 0)
    assert np.array_equal(m[:-2, :-3], a[:-2, :-3]) and np.isnan(m[-2:]).all() and np.isnan(m[:, -3:]).all()

    # 번짐은 광량을 보존한다
    s = np.array([[64., 64., 100.]])
    assert abs(draw_stars(128, 128, s, 1.2, 0, 0, .7, 9).sum() / draw_stars(128, 128, s, 1.2, 0, 0).sum() - 1) < 1e-3

    # 구름 레이블은 지난 프레임과 비교해 실제로 밝기가 다르다 (기록 없는 첫 프레임은 뺀다)
    seen_cloud = [abs(np.median(x[4][y == CLOUD]) - np.median(x[4][y == OK])) for x, y in zip(X, Y)
                  if np.ptp(x[4]) > 0 and .05 < (y == CLOUD).mean() < .5]
    print(f"구름 타일 {len(seen_cloud)}개, 차이 채널 대비 중앙값 {np.median(seen_cloud):.1f}σ")
    assert len(seen_cloud) >= 5 and np.median(seen_cloud) > 1.5

    # 직사각형 크기와 실제 배경 인터페이스
    x, y = make_frame(np.random.default_rng(5), size=(300, 520))
    assert x.shape == (5, 300, 520) and tiles(x, y)[0].shape == (2, 5, TILE, TILE)
    bg = (.05 + r.normal(0, .002, (4, 256, 300))).astype(np.float32)
    out = [make_frame(np.random.default_rng(i), background=bg) for i in range(12)]
    assert all(x.shape == (5, 256, 300) and np.isfinite(x).all() for x, _ in out)
    seen = set(np.unique([y for _, y in out]))
    assert BLUR not in seen and {CLOUD, TRAIL, HOT} <= seen

    saved = json.loads((HERE / "golden.json").read_text(encoding="utf-8"))
    now = golden()
    assert np.allclose(saved["input"], now["input"], atol=1e-3) and saved["packed"] == now["packed"]
    print("ok")


if __name__ == "__main__":
    if sys.argv[1:] == ["golden"]:
        (HERE / "golden.json").write_text(json.dumps(golden()), encoding="utf-8")
    else:
        self_check()
