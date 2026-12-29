"""합성 워커 (3.6). jobs 큐에서 작업을 받아 가중 합성하고 결과를 서버에 올린다.

  python stack_worker.py --once            # 한 건만 처리하고 종료
  python stack_worker.py                   # 계속 폴링
  python stack_worker.py --baseline        # Siril 기준선(평균/sigma-clip) 지표도 같이 계산

DB에 직접 붙지 않고 서버 API(/jobs/claim, /jobs/{id}/complete)만 쓴다.
"""
from __future__ import annotations

import argparse
import io
import json
import sys
import time

import numpy as np
import requests
from PIL import Image

API = "http://localhost:8080"
MIN_WSUM = 1e-3  # 가중치 합이 이 이하면 가중 평균을 믿지 않는다


# ---------- 입력 읽기 ----------

def load_frame(blob: bytes) -> np.ndarray:
    """DNG / npy / 일반 이미지 → float32 2D (밝기)."""
    if blob[:6] == b"\x93NUMPY":
        a = np.load(io.BytesIO(blob))
    else:
        try:
            import rawpy  # 실기 DNG. 없으면 PIL로 떨어진다.
            with rawpy.imread(io.BytesIO(blob)) as raw:
                a = raw.raw_image_visible.astype(np.float32)
        except Exception:
            a = np.asarray(Image.open(io.BytesIO(blob)).convert("I;16"), dtype=np.float32)
    a = np.asarray(a, dtype=np.float32)
    return a.mean(axis=2) if a.ndim == 3 else a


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


def shifts_from_log(log_text: str) -> dict[int, tuple[int, int]]:
    """세션 로그의 frame 이벤트 centroid dx/dy를 정렬량으로 쓴다 (3.7)."""
    out: dict[int, tuple[int, int]] = {}
    for line in log_text.splitlines():
        try:
            ev = json.loads(line)
        except Exception:
            continue
        if ev.get("type") == "frame" and "centroid" in ev:
            c = ev["centroid"]
            out[int(ev["n"])] = (int(round(c.get("dx_px", 0))), int(round(c.get("dy_px", 0))))
    return out


def shift(a: np.ndarray, dx: int, dy: int) -> np.ndarray:
    """정수 픽셀 이동. 비는 곳은 0 (가중치도 같이 0이 된다)."""
    if dx == 0 and dy == 0:
        return a
    out = np.zeros_like(a)
    h, w = a.shape
    ys, ye = max(0, -dy), min(h, h - dy)
    xs, xe = max(0, -dx), min(w, w - dx)
    out[ys + dy:ye + dy, xs + dx:xe + dx] = a[ys:ye, xs:xe]
    return out


# ---------- 합성 ----------

def snr(img: np.ndarray) -> float:
    """배경 잡음 대비 신호. 하위 90%를 배경으로 본다."""
    bg = img[img <= np.percentile(img, 90)]
    noise = float(bg.std()) or 1e-6
    return float((img.max() - np.median(bg)) / noise)


def sigma_clip_mean(cube: np.ndarray, sigma: float = 3.0) -> np.ndarray:
    med = np.median(cube, axis=0)
    sd = cube.std(axis=0)
    keep = np.abs(cube - med) <= sigma * np.maximum(sd, 1e-6)
    n = keep.sum(axis=0)
    return np.where(n > 0, (cube * keep).sum(axis=0) / np.maximum(n, 1), med)


def stretch16(img: np.ndarray) -> np.ndarray:
    """asinh 스트레치 → 16bit."""
    lo, hi = np.percentile(img, 1.0), np.percentile(img, 99.9)
    x = np.clip((img - lo) / max(hi - lo, 1e-6), 0, 1)
    x = np.arcsinh(10 * x) / np.arcsinh(10.0)
    return (x * 65535).astype(np.uint16)


def stack(frames: list[np.ndarray], weights: list[np.ndarray], baseline: bool) -> tuple[np.ndarray, dict]:
    cube = np.stack(frames)
    wcube = np.stack(weights)
    wsum = wcube.sum(axis=0)
    # 모든 프레임이 깎은 픽셀은 분모가 0에 가깝다 → 단순 평균으로 대체하고 비율을 남긴다
    weighted = np.where(wsum > MIN_WSUM, (cube * wcube).sum(axis=0) / np.maximum(wsum, MIN_WSUM), cube.mean(axis=0))
    metrics = {
        "frames": len(frames),
        "rejected_fraction": round(float(1.0 - wcube.mean()), 4),
        "fallback_fraction": round(float((wsum <= MIN_WSUM).mean()), 6),
        "snr_weighted": round(snr(weighted), 2),
    }
    if baseline:  # ADR-005: Siril 평균 / sigma-clip 과 같은 입력으로 비교
        metrics["snr_mean"] = round(snr(cube.mean(axis=0)), 2)
        metrics["snr_sigma_clip"] = round(snr(sigma_clip_mean(cube)), 2)
    return weighted, metrics


# ---------- 작업 한 건 ----------

def process(api: str, job: dict, baseline: bool) -> None:
    sid = job["session_id"]
    rows = requests.get(f"{api}/sessions/{sid}/frames", timeout=30).json()
    if not rows:
        raise RuntimeError("no frames uploaded")

    log = requests.get(f"{api}/sessions/{sid}/log", timeout=30)
    offsets = shifts_from_log(log.text if log.ok else "")

    frames, weights = [], []
    for row in rows:
        n = int(row["n"])
        img = load_frame(requests.get(f"{api}/sessions/{sid}/frames/{n}", timeout=120).content)
        w = None
        if row.get("weight_path"):
            w = requests.get(f"{api}/sessions/{sid}/frames/{n}/weightmap", timeout=120).content
        dx, dy = offsets.get(n, (0, 0))
        frames.append(shift(img, -dx, -dy))
        weights.append(shift(load_weight(w, img.shape), -dx, -dy))

    img, metrics = stack(frames, weights, baseline)
    print(f"job {job['id']} 가중치 없는 픽셀 {metrics['fallback_fraction']:.4%} → 평균으로 대체", flush=True)
    buf = io.BytesIO()
    Image.fromarray(stretch16(img)).save(buf, format="PNG")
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
