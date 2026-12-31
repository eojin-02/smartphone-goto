"""합성 워커 (3.6). jobs 큐에서 작업을 받아 가중 합성하고 결과를 서버에 올린다.

  python stack_worker.py --once            # 한 건만 처리하고 종료
  python stack_worker.py                   # 계속 폴링
  python stack_worker.py --baseline        # Siril 기준선(평균/sigma-clip) 지표도 같이 계산

RAW → 색 채널 분리 → 핫픽셀 제거 → 별 정렬 → 가중 평균. 가중치 맵이 없는 프레임은 전부 1이다.
프레임은 디스크에 받아 두고 한 장씩 더하므로 메모리가 장수에 비례해 늘지 않는다.
DB에 직접 붙지 않고 서버 API(/jobs/claim, /jobs/{id}/complete)만 쓴다.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import sys
import tempfile
import time
from collections.abc import Callable, Iterable
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

import numpy as np
import requests
from PIL import Image

API = "http://localhost:8080"
MIN_WSUM = 1e-3  # 가중치 합이 이 이하면 가중 평균을 믿지 않는다
LENS_MOVED = .003  # 배율이 다수와 이만큼 다르면 촬영 중 초점이 움직인 프레임으로 본다
MIN_HOT_FRAMES = 5  # 고정 핫픽셀은 이만큼은 모여야 노이즈와 구분된다


# ---------- 입력 읽기 ----------

def load_frame(blob: bytes) -> tuple[np.ndarray, np.ndarray]:
    """→ (C,H,W) float32, 색별 화이트밸런스. Bayer DNG는 [R, G1, G2, B] 4채널(센서의 1/2 해상도), npy·일반 이미지는 1채널."""
    if blob[:6] == b"\x93NUMPY":
        a = np.load(io.BytesIO(blob))
    elif blob[:4] in (b"II*\0", b"MM\0*"):  # DNG. rawpy가 없으면 섬네일을 읽지 말고 실패해야 한다
        import rawpy
        with rawpy.imread(io.BytesIO(blob)) as raw:
            if raw.raw_pattern is not None and raw.raw_pattern.shape == (2, 2) and raw.raw_image_visible.ndim == 2:
                return split_bayer(raw)
            a = raw.raw_image_visible.astype(np.float32)  # Expert RAW 같은 LinearRaw
    else:
        a = np.asarray(Image.open(io.BytesIO(blob)).convert("I;16"))
    a = np.asarray(a, dtype=np.float32)
    return (a.mean(axis=2) if a.ndim == 3 else a)[None], np.ones(1, np.float32)


def split_bayer(raw) -> tuple[np.ndarray, np.ndarray]:
    """앱의 Bayer.pack()과 같은 배치: 블랙 0 · 화이트 1, G1은 R과 같은 행의 G. 0에서 자르지 않는다."""
    a = raw.raw_image_visible
    colors = raw.raw_colors_visible[:2, :2]
    letter = np.array(list(raw.color_desc.decode()))[colors]
    if sorted(letter.ravel()) != ["B", "G", "G", "R"]:
        raise ValueError(f"모르는 색 배열 {letter.tolist()}")
    (ry, rx), = np.argwhere(letter == "R")
    h, w = a.shape[0] // 2, a.shape[1] // 2
    out = np.empty((4, h, w), np.float32)
    for c, (y, x) in enumerate([(ry, rx), (ry, 1 - rx), (1 - ry, rx), (1 - ry, 1 - rx)]):
        black = raw.black_level_per_channel[colors[y, x]]
        out[c] = (a[y:2 * h:2, x:2 * w:2].astype(np.float32) - black) / (raw.white_level - black)
    r, g, b = raw.camera_whitebalance[:3]
    wb = np.array([r / g, 1, 1, b / g], np.float32) if min(r, g, b) > 0 else np.ones(4, np.float32)
    return out, wb


def load_weight(blob: bytes | None, shape: tuple[int, int]) -> np.ndarray:
    """AI-3 가중치 맵(0~1). 없으면 전부 1."""
    if not blob:
        return np.ones(shape, dtype=np.float32)
    w = np.load(io.BytesIO(blob)).astype(np.float32)
    if w.shape != shape:  # 타일 단위로 추론한 맵을 프레임 크기로 늘린다
        ys = (np.arange(shape[0]) * w.shape[0] // shape[0]).clip(0, w.shape[0] - 1)
        xs = (np.arange(shape[1]) * w.shape[1] // shape[1]).clip(0, w.shape[1] - 1)
        w = w[ys][:, xs]
    return np.clip(w, 0.0, 1.0)


# ---------- 핫픽셀 ----------

def _around(c: np.ndarray) -> np.ndarray:
    """같은 색 이웃 8개의 중앙값."""
    h, w = c.shape
    p = np.pad(c, 1, mode="reflect")
    s = np.stack([p[1 + j:1 + j + h, 1 + i:1 + i + w] for j in (-1, 0, 1) for i in (-1, 0, 1) if i or j])
    s.partition((3, 4), axis=0)
    return (s[3] + s[4]) / 2


def _excess(a: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
    """→ (이웃 중앙값, 이웃보다 튀는 정도를 노이즈 단위로)"""
    with ThreadPoolExecutor(4) as ex:
        near = np.stack(list(ex.map(_around, a)))
    d = a - near
    sub = d[:, ::4, ::4].reshape(len(a), -1)
    sigma = 1.4826 * np.median(np.abs(sub - np.median(sub, axis=1, keepdims=True)), axis=1)
    return near, d / np.maximum(sigma, 1e-9)[:, None, None]


def _others(z: np.ndarray) -> np.ndarray:
    """채널마다, 같은 자리에서 나머지 색의 최댓값."""
    return np.stack([np.delete(z, c, axis=0).max(axis=0) for c in range(len(z))])


def hot_map(frames: Iterable[np.ndarray]) -> np.ndarray | None:
    """절반 넘는 프레임에서 센서의 같은 자리가 한 색만 튀면 핫픽셀. 색이 하나뿐이거나 장수가 적으면 None.

    ponytail: 별이 흐르거나 여러 픽셀에 걸친다는 가정이다. 추적이 정확하고 초점까지 날카로우면 작은 별을
    지울 수 있다 → 그때는 렌즈를 가린 다크 프레임으로 지도를 만든다.
    """
    n, hits, total = 0, 0, 0
    for a in frames:
        if len(a) < 4:
            return None
        z = _excess(a)[1]
        n, hits, total = n + 1, hits + (z > 2.5).astype(np.uint16), total + z.clip(-20, 20)
    if n < MIN_HOT_FRAMES:
        return None
    return (hits * 2 > n) & (_others(total) < .5 * total)


def remove_hot(a: np.ndarray, fixed: np.ndarray | None) -> np.ndarray:
    """고정 핫픽셀과, 이 프레임에서 한 색만 크게 튀는 픽셀을 같은 색 이웃의 중앙값으로 바꾼다."""
    if len(a) < 4:
        return a
    near, z = _excess(a)
    bad = (z > 7) & (_others(z) < 3)
    return np.where(bad if fixed is None else bad | fixed, near, a)


# ---------- 별 정렬 ----------

def flatten(a: np.ndarray, b: int = 32) -> np.ndarray:
    """블록 중앙값으로 만든 배경을 뺀다. 비네팅 때문에 가장자리 별을 놓치지 않게 한다 (검출에만 쓴다)."""
    h, w = a.shape
    if h < b or w < b:
        return a - np.median(a)
    m = np.median(a[:h // b * b, :w // b * b].reshape(h // b, b, w // b, b), axis=(1, 3)).astype(np.float32)
    return a - np.asarray(Image.fromarray(m).resize((w, h), Image.BICUBIC))


def find_stars(a: np.ndarray, k: float = 6., max_blob: int = 400, max_stars: int = 60) -> np.ndarray:
    """밝은 순서의 중심점, 복소수 x + iy. 앱의 StarDetector와 같은 덩어리 방식."""
    p = flatten(a)
    med = np.median(p)
    ys, xs = np.nonzero(p >= med + k * 1.4826 * max(np.median(np.abs(p - med)), 1e-9))
    left = dict(zip(zip(ys.tolist(), xs.tolist()), (p[ys, xs] - med).tolist()))
    stars = []
    while left:
        stack_, blob = [left.popitem()], []
        while stack_:
            (y, x), v = stack_.pop()
            blob.append((v, x, y))
            for q in [(y + j, x + i) for j in (-1, 0, 1) for i in (-1, 0, 1)]:
                if q in left:
                    stack_.append((q, left.pop(q)))
        if 2 <= len(blob) <= max_blob:  # 구름처럼 큰 덩어리는 별이 아니다
            v, x, y = np.array(blob).T
            stars.append((v.sum(), complex((x * v).sum(), (y * v).sum()) / v.sum()))
    stars.sort(key=lambda s: -s[0])
    return np.array([z for _, z in stars[:max_stars]], dtype=complex)


def align(ref: np.ndarray, cur: np.ndarray, m: complex = 1, o: complex = 0,
          max_shift: float = 200.) -> tuple[complex, complex] | None:
    """기준 별 z가 이 프레임의 m*z + o 에 오는 유사 변환(이동·회전·배율). 직전 변환 (m, o)에서 시작한다."""
    need = max(3, .3 * min(len(ref), len(cur)))
    if min(len(ref), len(cur)) < 3:
        return None
    # 가장 많은 짝이 동의하는 이동량으로 시작한다: 마운트 보정 직후의 큰 점프도 따라간다
    d = (cur[None] - (m * ref + o)[:, None]).ravel()
    d = d[abs(d) < max_shift]
    if not len(d):
        return None
    o += d[(abs(d[:, None] - d[None]) < 4).sum(1).argmax()]
    for r in (8, 4, 2.5):
        dist = abs((m * ref + o)[:, None] - cur[None])
        j, ok = dist.argmin(1), dist.min(1) < r
        if ok.sum() < need:
            return None
        x, y = ref[ok], cur[j[ok]]
        if len(x) < 5:  # 별이 적으면 이동만 믿는다
            e = y - m * x
            o = complex(np.median(e.real), np.median(e.imag))
        else:
            m, o = (complex(v) for v in np.linalg.lstsq(np.stack([x, np.ones(len(x))], 1), y, rcond=None)[0])
    return (m, o) if abs(abs(m) - 1) < .05 else None


def warp(c: np.ndarray, m: complex, o: complex) -> np.ndarray:
    """프레임을 기준 좌표로 옮긴다. 비는 곳은 nan."""
    if m == 1 and o == 0:
        return c
    p, q = m.real, m.imag  # +0.5: PIL은 픽셀 중심이 0.5다
    return np.asarray(Image.fromarray(c).transform(c.shape[::-1], Image.AFFINE, (
        p, -q, o.real + .5 - .5 * p + .5 * q, q, p, o.imag + .5 - .5 * q - .5 * p), Image.BILINEAR, fillcolor=np.nan))


# ---------- 합성 ----------

def snr(img: np.ndarray) -> float:
    """배경 잡음 대비 신호. 하위 90%를 배경으로 본다."""
    bg = img[img <= np.percentile(img, 90)]
    noise = float(bg.std()) or 1e-6
    return float((img.max() - np.median(bg)) / noise)


def sigma_clip_mean(cube: np.ndarray, sigma: float = 3.0) -> np.ndarray:
    med = np.nanmedian(cube, axis=0)
    sd = np.nanstd(cube, axis=0)
    keep = np.abs(cube - med) <= sigma * np.maximum(sd, 1e-6)  # nan은 False
    n = keep.sum(axis=0)
    return np.where(n > 0, np.where(keep, cube, 0).sum(axis=0) / np.maximum(n, 1), med)


def _asinh(x: np.ndarray) -> np.ndarray:
    lo, hi = np.percentile(x, 1.0), np.percentile(x, 99.9)
    return np.arcsinh(10 * np.clip((x - lo) / max(hi - lo, 1e-6), 0, 1)) / np.arcsinh(10.0)


def stretch16(img: np.ndarray) -> np.ndarray:
    """흑백 (H,W) → asinh 스트레치 16bit."""
    return (_asinh(img) * 65535).astype(np.uint16)


def stretch(img: np.ndarray, wb: np.ndarray) -> np.ndarray:
    """asinh 스트레치. 1채널 → 16bit 흑백, [R, G1, G2, B] → 8bit RGB."""
    if len(img) == 1:
        return stretch16(img[0])
    x = img * wb[:, None, None]
    x = _asinh(np.stack([x[0], (x[1] + x[2]) / 2, x[3]]))
    return (x * 255).astype(np.uint8).transpose(1, 2, 0)  # ponytail: PIL은 16bit RGB PNG를 못 쓴다


def stack(aligned: Iterable[tuple[np.ndarray, np.ndarray]], baseline: bool, tmp: Path | None = None) -> tuple[np.ndarray, dict]:
    """정렬된 (프레임 (C,H,W), 가중치 (H,W))를 한 장씩 더한다. 프레임이 덮지 않는 곳은 nan."""
    n, wsum, wtotal, total, cover = 0, 0., 0., 0., 0.
    lum = open(tmp / "lum.f32", "wb") if baseline else None  # 기준선은 모든 장이 필요하다 → 밝기만 디스크에
    try:
        for a, w in aligned:
            ok = np.isfinite(a).all(axis=0) & np.isfinite(w)
            if lum:
                np.where(ok, a.mean(axis=0), np.nan).astype(np.float32).tofile(lum)
            a, w = np.where(ok, a, 0), np.where(ok, w, 0)
            n, cover, wsum = n + 1, cover + ok, wsum + w.astype(np.float64)
            wtotal, total = wtotal + a * w.astype(np.float64), total + a.astype(np.float64)
    finally:
        if lum:
            lum.close()
    if not n:
        raise RuntimeError("합성할 프레임이 없다")
    # 모든 프레임이 깎은 픽셀은 분모가 0에 가깝다 → 단순 평균으로 대체하고 비율을 남긴다
    mean = total / np.maximum(cover, 1)
    weighted = np.where(wsum > MIN_WSUM, wtotal / np.maximum(wsum, MIN_WSUM), mean).astype(np.float32)
    metrics = {
        "frames": n,
        "rejected_fraction": round(float(1.0 - wsum.sum() / cover.sum()), 4),
        "fallback_fraction": round(float((wsum <= MIN_WSUM).mean()), 6),
        "snr_weighted": round(snr(weighted.mean(axis=0)), 2),
    }
    if baseline:  # ADR-005: Siril 평균 / sigma-clip 과 같은 입력으로 비교
        metrics["snr_mean"] = round(snr(mean.mean(axis=0)), 2)
        cube = np.memmap(tmp / "lum.f32", np.float32, "r", shape=(n, *mean.shape[1:]))
        metrics["snr_sigma_clip"] = round(snr(np.concatenate(
            [sigma_clip_mean(np.asarray(cube[:, y:y + 64])) for y in range(0, cube.shape[1], 64)])), 2)
        del cube  # Windows는 열려 있는 파일을 못 지운다
    return weighted, metrics


def plan(names: list[int], stars: list[np.ndarray]) -> tuple[dict[int, tuple[complex, complex]], list[int], list[int]]:
    """→ 쓸 프레임의 변환(첫 항목이 기준), 별이 안 맞은 프레임, 렌즈가 움직인 프레임"""
    first = next((s for s in stars if len(s) >= 3), None)
    moves: dict[int, tuple[complex, complex]] = {}
    m, o = 1 + 0j, 0j
    for n, s in zip(names, stars):
        found = None if first is None else (m, o) if s is first else align(first, s, m, o)
        if found:
            m, o = moves[n] = found
    if not moves:
        raise RuntimeError("별이 보이는 프레임이 없다")
    # 초점이 움직이면 배율과 함께 렌즈 왜곡도 변해 모서리 별이 안 맞는다 → 다수와 배율이 같은 프레임만 쓴다
    usual = np.median([abs(m) for m, _ in moves.values()])
    if not any(abs(abs(m) / usual - 1) <= LENS_MOVED for m, _ in moves.values()):
        usual = abs(next(iter(moves.values()))[0])
    keep = {n: t for n, t in moves.items() if abs(abs(t[0]) / usual - 1) <= LENS_MOVED}
    rm, ro = next(iter(keep.values()))
    out = {n: (m / rm, o - m / rm * ro) if k else (1 + 0j, 0j) for k, (n, (m, o)) in enumerate(keep.items())}
    return out, [n for n in names if n not in moves], [n for n in moves if n not in keep]


def stack_frames(names: list[int], frame: Callable[[int], bytes], weight: Callable[[int], bytes | None],
                 baseline: bool, tmp: Path) -> tuple[np.ndarray, np.ndarray, dict]:
    """프레임을 세 번 읽는다(핫픽셀 지도 → 별 위치 → 합성). → 합성 (C,H,W), 화이트밸런스, 지표"""
    fixed = hot_map(load_frame(frame(n))[0] for n in names)
    stars, shape = [], None
    for n in names:
        a = load_frame(frame(n))[0]
        if shape and a.shape != shape:
            raise RuntimeError(f"프레임 {n}의 크기 {a.shape}가 앞 프레임 {shape}과 다르다")
        shape = a.shape
        stars.append(find_stars(remove_hot(a, fixed).mean(axis=0)))
    moves, unmatched, lens_moved = plan(names, stars)

    def aligned():
        for n, (m, o) in moves.items():
            a = remove_hot(load_frame(frame(n))[0], fixed)
            yield np.stack([warp(c, m, o) for c in a]), warp(load_weight(weight(n), a.shape[1:]), m, o)

    img, metrics = stack(aligned(), baseline, tmp)
    metrics["skipped_frames"] = unmatched
    metrics["lens_moved_frames"] = lens_moved
    metrics["hot_pixels"] = 0 if fixed is None else int(fixed.sum())
    return img, load_frame(frame(next(iter(moves))))[1], metrics


# ---------- 작업 한 건 ----------

def process(api: str, job: dict, baseline: bool) -> None:
    sid = job["session_id"]
    rows = requests.get(f"{api}/sessions/{sid}/frames", timeout=30).json()
    if not rows:
        raise RuntimeError("no frames uploaded")
    r = requests.get(f"{api}/sessions/{sid}", timeout=30)
    r.raise_for_status()
    missing = max(0, (r.json().get("frames_expected") or 0) - len(rows))

    def download(path: str, to: Path, sha: str | None = None) -> None:
        r = requests.get(f"{api}/sessions/{sid}/frames/{path}", timeout=120)
        r.raise_for_status()
        if sha and hashlib.sha256(r.content).hexdigest() != sha.lower():
            raise RuntimeError(f"프레임 {path}: 업로드된 파일이 손상됐다 (SHA-256 불일치)")
        to.write_bytes(r.content)

    with tempfile.TemporaryDirectory() as t:
        tmp = Path(t)
        for row in rows:
            n = int(row["n"])
            download(f"{n}", tmp / f"{n}.frame", row.get("sha256"))
            if row.get("weight_path"):
                download(f"{n}/weightmap", tmp / f"{n}.weight")

        def weight(n: int) -> bytes | None:
            f = tmp / f"{n}.weight"
            return f.read_bytes() if f.exists() else None

        img, wb, metrics = stack_frames(sorted(int(r["n"]) for r in rows),
                                        lambda n: (tmp / f"{n}.frame").read_bytes(), weight, baseline, tmp)
    metrics["missing_frames"] = missing
    if missing:
        print(f"job {job['id']} 업로드 안 된 프레임 {missing}장, 있는 것만 합성", flush=True)
    print(f"job {job['id']} 가중치 없는 픽셀 {metrics['fallback_fraction']:.4%} → 평균으로 대체", flush=True)
    if metrics["skipped_frames"]:
        print(f"job {job['id']} 별이 안 맞아 뺀 프레임 {metrics['skipped_frames']}", flush=True)
    if metrics["lens_moved_frames"]:
        print(f"job {job['id']} 초점이 움직여 뺀 프레임 {metrics['lens_moved_frames']}", flush=True)
    buf = io.BytesIO()
    Image.fromarray(stretch(img, wb)).save(buf, format="PNG")
    r = requests.post(f"{api}/jobs/{job['id']}/complete", timeout=300,
                      files={"file": ("stack.png", buf.getvalue(), "image/png")},
                      data={"metrics": json.dumps(metrics)})
    r.raise_for_status()
    print(f"job {job['id']} {sid} done {metrics}", flush=True)


def main() -> int:
    p = argparse.ArgumentParser()
    p.add_argument("--api", default=API)
    p.add_argument("--once", action="store_true")
    p.add_argument("--baseline", action="store_true", help="평균/sigma-clip 기준선 지표도 계산")
    p.add_argument("--poll", type=float, default=3.0)
    a = p.parse_args()

    while True:
        try:
            job = requests.post(f"{a.api}/jobs/claim", timeout=30).json()
        except requests.RequestException as e:
            print(f"server unreachable: {e}", flush=True)
            job = None
        if job:
            try:
                process(a.api, job, a.baseline)
            except Exception as e:  # 실패는 서버가 재시도 횟수를 센다
                print(f"job {job['id']} failed: {e}", flush=True)
                requests.post(f"{a.api}/jobs/{job['id']}/fail", data=str(e)[:500],
                              headers={"Content-Type": "text/plain"}, timeout=30)
            if a.once:
                return 0
            continue
        if a.once:
            print("no job", flush=True)
            return 0
        time.sleep(a.poll)


if __name__ == "__main__":
    sys.exit(main())
