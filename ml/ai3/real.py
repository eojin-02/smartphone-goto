"""구름·궤적 없는 실제 하늘 DNG → 학습 타일 (train.py fit --real 이 읽는 data/<version>/real_{x,y}.npy).

  python real.py <맑은 하늘 폴더> ...   # 폴더 하나 = 같은 설정으로 이어 찍은 촬영 한 번 (5장 이상)
  python real.py check                 # 자체 점검

사람이 "결함 없는 하늘"이라고 고른 폴더라는 사실이 곧 정답이다. 평가에 쓸 촬영은 넣지 않는다.
"""
from __future__ import annotations

import argparse
import json
import sys
import tempfile
import time
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

sys.path.insert(1, str(Path(__file__).resolve().parents[2] / "worker"))
from hotpixel import MIN_HOT_FRAMES, _excess, hot_map, remove_hot  # noqa: E402

from convert import MedianHistory, detect, dng_files, read_packed, write_dng  # noqa: E402
from synth import CLOUD, HOT, OK, TILE, TRAIL, block_median, draw_stars, make_frame, model_input  # noqa: E402
from train import DATA  # noqa: E402

CLEAN, FAKE = 32, 10  # 입력 하나에서 뽑는 타일 수: 하늘 그대로 / 결함 합성


def crops(x: np.ndarray, y: np.ndarray, n: int, r: np.random.Generator):
    """무작위 위치의 타일. 격자로 자르면 비네팅이 심한 오른쪽·아래 끝이 늘 빠진다."""
    h, w = y.shape
    at = [(r.integers(0, h - TILE + 1), r.integers(0, w - TILE + 1)) for _ in range(n)]
    return (np.stack([x[:, i:i + TILE, j:j + TILE] for i, j in at]).clip(-1e4, 1e4).astype(np.float16),
            np.stack([y[i:i + TILE, j:j + TILE] for i, j in at]))


def visible(x: np.ndarray, y: np.ndarray) -> bool:
    """타일을 고르게 다 덮고 지난 프레임과도 같은 구름은 맑은 하늘과 구분할 수 없다. 배우면 오검출만 는다."""
    if (y == CLOUD).mean() < .95:
        return True
    x = x.astype(np.float32)
    return bool(np.ptp(block_median(x[:4].mean(0))) >= 3 or abs(np.median(x[4])) > 1)


def fake(a):
    """핫픽셀을 지운 실제 하늘 + 합성 구름·궤적·핫픽셀."""
    path, fixed, seeds = a
    sky = remove_hot(read_packed(path), fixed)
    out = []
    for seed in seeds:
        r = np.random.default_rng(seed)
        good = []
        while not good:  # 프레임 전체가 고른 구름이면 다시 그린다
            x, y = crops(*make_frame(r, background=sky), 2 * FAKE, r)
            good = [i for i in range(len(y)) if visible(x[i], y[i])]
        good = np.resize(good, FAKE)
        out.append((x[good], y[good]))
    return np.concatenate([x for x, _ in out]), np.concatenate([y for _, y in out])


def label_hot(raw: np.ndarray, fixed: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """→ (프레임, 핫픽셀 자리). 합성(8σ부터)보다 희미한 핫픽셀은 정답으로 두지 않고 프레임에서 지운다."""
    cleaned = remove_hot(raw, fixed)
    hot = (cleaned != raw) & (_excess(raw)[1] >= 8)
    return np.where(hot, raw, cleaned), hot.any(0)


def clean(files: list[Path], fixed: np.ndarray, r: np.random.Generator):
    """프레임마다 하늘 그대로의 타일: 지난 프레임이 있는 입력과 없는 입력(첫 장)."""
    history = MedianHistory()
    for f in files:
        raw, hot = label_hot(read_packed(f), fixed)
        at, past, _ = history.add(raw.mean(0), detect(raw.mean(0)))
        y = np.where(hot, HOT, OK).astype(np.uint8)
        parts = [crops(model_input(raw, p, *at), y, CLEAN, r) for p in (past, [])]
        yield np.concatenate([x for x, _ in parts]), np.concatenate([y for _, y in parts])


def build(folders: list[Path], out: Path, variants: int = 8, workers: int = 6) -> int:
    sessions = [(d, dng_files(d)) for d in folders]
    for d, files in sessions:
        if len(files) < MIN_HOT_FRAMES:
            raise SystemExit(f"{d}: {len(files)}장. 핫픽셀을 가려내려면 {MIN_HOT_FRAMES}장 이상 이어 찍은 촬영이어야 한다")
    per = 2 * CLEAN + variants * FAKE
    total = per * sum(len(f) for _, f in sessions)
    out.mkdir(parents=True, exist_ok=True)
    X = np.lib.format.open_memmap(out / "real_x.npy", "w+", np.float16, (total, 5, TILE, TILE))
    Y = np.lib.format.open_memmap(out / "real_y.npy", "w+", np.uint8, (total, TILE, TILE))
    at = 0
    with ProcessPoolExecutor(workers) as ex:
        for s, (d, files) in enumerate(sessions):
            t = time.time()
            fixed = hot_map(read_packed(f) for f in files)
            jobs = ex.map(fake, [(f, fixed, [[7, s, i, v] for v in range(variants)]) for i, f in enumerate(files)])
            for source in (clean(files, fixed, np.random.default_rng([8, s])), jobs):
                for x, y in source:
                    X[at:at + len(x)], Y[at:at + len(y)] = x, y
                    at += len(x)
            print(f"{d.name}: {len(files)}장 → 타일 {per * len(files)}개, 고정 핫픽셀 {int(fixed.sum())}개, "
                  f"{time.time() - t:.0f}s", flush=True)
    assert at == total
    X.flush(), Y.flush()
    (out / "real.json").write_text(json.dumps([{"folder": str(d.resolve()), "frames": len(f)} for d, f in sessions],
                                              ensure_ascii=False, indent=1), encoding="utf-8")
    return total


def self_check() -> None:
    r = np.random.default_rng(0)
    with tempfile.TemporaryDirectory() as t:
        src, out = Path(t) / "맑음", Path(t) / "out"
        src.mkdir()
        h, w = 280, 320
        stars = np.stack([r.uniform(20, w - 40, 12), r.uniform(20, h - 40, 12), r.uniform(200, 600, 12)], 1)
        hot = [(c, y, x) for c, y, x in zip(r.integers(0, 4, 60), r.integers(0, h, 60), r.integers(0, w, 60))]
        faint = [(0, 10 + 6 * k, 150) for k in range(12)]
        for i in range(6):
            p = 100 + draw_stars(h, w, stars, 1.3, 1.5 * i, i) + r.normal(0, 3, (4, h, w))
            for c, y, x in hot:
                p[c, y, x] += 300
            for q in faint:
                p[q] += 15  # 5σ
            raw = np.empty((2 * h, 2 * w))
            for c in range(4):
                raw[c // 2::2, c % 2::2] = p[c]
            write_dng(src / f"{i + 1}.dng", raw.round().clip(0, 1023), black=[64] * 4)

        files = dng_files(src)
        fixed = hot_map(read_packed(f) for f in files)
        assert sum(fixed[q] for q in hot) >= 57 and fixed.sum() <= 77
        raw = read_packed(files[2])
        frame, mask = label_hot(raw, fixed)
        assert sum(mask[q[1:]] for q in hot) >= 57 and sum(mask[q[1:]] for q in faint) <= 2
        assert np.mean([raw[q] - frame[q] for q in faint if fixed[q]]) > 0  # 희미한 것은 지워진다
        full = list(clean(files, fixed, np.random.default_rng(1)))
        y = np.concatenate([y for _, y in full])
        assert set(np.unique(y)) == {OK, HOT}                       # 별도 하늘도 ok다
        x = full[-1][0]
        assert np.ptp(x[:CLEAN, 4]) > 0 and not x[CLEAN:, 4].any()  # 기록이 있는 입력과 첫 장
        first = full[0][0]
        assert not first[:, 4].any()                                # 진짜 첫 장은 기록이 없다

        flat = np.random.default_rng(2).normal(0, 1, (5, TILE, TILE))
        full = np.full((TILE, TILE), CLOUD)
        assert not visible(flat, full) and visible(flat, full * 0)
        assert visible(flat + [[[0]], [[0]], [[0]], [[0]], [[5]]], full)

        n = build([src], out, variants=4, workers=2)
        X, Y = np.load(out / "real_x.npy", mmap_mode="r"), np.load(out / "real_y.npy", mmap_mode="r")
        assert len(X) == len(Y) == n == 6 * (2 * CLEAN + 4 * FAKE) and np.isfinite(X).all()
        assert {CLOUD, TRAIL, HOT} <= set(np.unique(Y)) and json.loads((out / "real.json").read_text("utf-8"))[0]["frames"] == 6
        del X, Y  # Windows는 열려 있는 파일을 못 지운다
        for f in files[4:]:
            f.unlink()
        try:
            build([src], out)
        except SystemExit:
            pass
        else:
            raise AssertionError("4장짜리 촬영을 받아들였다")
    print("ok")


if __name__ == "__main__":
    if sys.argv[1:] == ["check"]:
        self_check()
    else:
        p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
        p.add_argument("folders", nargs="+", type=Path)
        p.add_argument("--variants", type=int, default=8, help="한 장에 결함을 몇 번 다르게 그릴지")
        p.add_argument("--workers", type=int, default=6)
        a = p.parse_args()
        print(build(a.folders, DATA, a.variants, a.workers), "tiles →", DATA)
