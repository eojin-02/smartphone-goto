"""python test_stack_worker.py — 서버 없이 합성 식만 점검."""
import hashlib
import io
import json
import tempfile
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import numpy as np

import stack_worker
from hotpixel import hot_map, remove_hot
from stack_worker import align, find_stars, plan, stack, stack_frames


def test_zero_weights_fall_back_to_mean():
    frames = [np.full((1, 8, 8), v, np.float32) for v in (10, 20, 60)]
    img, m = stack([(f, np.zeros((8, 8), np.float32)) for f in frames], baseline=False)
    assert np.isfinite(img).all() and np.allclose(img, 30)
    assert m["fallback_fraction"] == 1.0


def test_only_dead_pixels_fall_back():
    frames = [np.full((1, 8, 8), v, np.float32) for v in (10, 20, 60)]
    weights = [np.ones((8, 8), np.float32), np.ones((8, 8), np.float32), np.zeros((8, 8), np.float32)]
    for w in weights:
        w[0, :4] = 1e-4  # 0은 아니지만 합이 1e-3 이하
    img, m = stack(zip(frames, weights), baseline=False)
    assert np.allclose(img[0, 0, :4], 30) and np.allclose(img[0, 1:], 15)
    assert m["fallback_fraction"] == 4 / 64


def test_uncovered_pixels_do_not_darken():
    a, b = np.full((1, 8, 8), 10, np.float32), np.full((1, 8, 8), 20, np.float32)
    b[:, :, :2] = np.nan  # 정렬로 비는 가장자리
    with tempfile.TemporaryDirectory() as t:
        img, m = stack([(a, np.ones((8, 8))), (b, np.ones((8, 8)))], baseline=True, tmp=Path(t))
    assert np.allclose(img[0, :, :2], 10) and np.allclose(img[0, :, 2:], 15)
    assert m["rejected_fraction"] == 0 and "snr_sigma_clip" in m


# ---------- 별이 흐르고 돌고 배율이 변하는 가짜 RAW ----------

H, W = 300, 400


def scene(r, stars, flux, m, o, noise=3.):
    yy, xx = np.mgrid[0:H, 0:W]
    a = np.full((H, W), 100.)
    for z, f in zip(m * stars + o, flux):
        a += f * np.exp(-((xx - z.real) ** 2 + (yy - z.imag) ** 2) / (2 * 1.4 ** 2))
    return (np.stack([a * c for c in (.6, 1, 1, .8)]) + r.normal(0, noise, (4, H, W))).astype(np.float32)


def session(n=8):
    r = np.random.default_rng(0)
    stars = r.uniform(30, W - 30, 30) + 1j * r.uniform(30, H - 30, 30)
    flux = r.uniform(80, 600, 30)
    hot = [(c, y, x) for c, y, x in zip(r.integers(0, 4, 40), r.integers(0, H, 40), r.integers(0, W, 40))]
    moves = [((1 + .0003 * i) * np.exp(1j * np.radians(.03 * i)), 1.3 * i + .7j * i + (40 - 25j) * (i >= 5)) for i in range(n)]
    frames = []
    for m, o in moves:  # 6번째 장 직전에 마운트 보정으로 크게 뛴다
        a = scene(r, stars, flux, m, o)
        for c, y, x in hot:
            a[c, y, x] += 200
        frames.append(a)
    return frames, stars, flux, hot, moves


def test_hot_pixels_removed_stars_kept():
    frames, *_, hot, _ = session()
    fixed = hot_map(iter(frames))
    assert sum(fixed[h] for h in hot) >= 38 and fixed.sum() <= len(hot) + 5
    assert hot_map(iter(frames[:3])) is None  # 장수가 적으면 만들지 않는다
    one = frames[0]
    cleaned = remove_hot(one, fixed)
    clean = [cleaned[h] - one[h] for h in hot if fixed[h]]
    assert np.median(clean) < -150
    assert (cleaned != one).sum() <= fixed.sum() + 5  # 별은 그대로다


def test_align_recovers_motion():
    frames, _, _, _, moves = session()
    fixed = hot_map(iter(frames))
    s = [find_stars(remove_hot(f, fixed).mean(0)) for f in frames]
    m, o = 1 + 0j, 0j
    corners = np.array([0, W, 1j * H, W + 1j * H])
    for cur, (tm, to) in zip(s[1:], moves[1:]):
        m, o = align(s[0], cur, m, o)
        assert abs((m * corners + o) - (tm * corners + to)).max() < .5
    r = np.random.default_rng(1)  # 상관없는 별밭과는 맞지 않아야 한다
    assert align(s[0], r.uniform(0, W, 30) + 1j * r.uniform(0, H, 30)) is None


def test_lens_moved_frames_are_dropped():
    """첫 장만 초점이 다르면 첫 장을 빼고, 기준은 남은 첫 프레임이 된다."""
    r = np.random.default_rng(3)
    z = r.uniform(30, W - 30, 30) + 1j * r.uniform(30, H - 30, 30)
    at = [z * 1.02, z, z + 2, z + 4 + 1j, z[:2]]
    moves, unmatched, moved = plan([1, 2, 3, 4, 5], at)
    assert list(moves) == [2, 3, 4] and unmatched == [5] and moved == [1]
    assert moves[2] == (1, 0) and abs(moves[4][0] * z + moves[4][1] - at[3]).max() < 1e-6


def test_stack_frames_end_to_end():
    frames, stars, flux, hot, _ = session()
    cloudy = np.full((4, H, W), 500, np.float32) + np.random.default_rng(2).normal(0, 3, (4, H, W)).astype(np.float32)
    data = {i + 1: f for i, f in enumerate(frames)} | {9: cloudy}
    keep, stack_worker.load_frame = stack_worker.load_frame, lambda b: (data[b], np.ones(4, np.float32))
    try:
        with tempfile.TemporaryDirectory() as t:
            img, _, m = stack_frames(sorted(data), lambda n: n, lambda n: None, True, Path(t))
    finally:
        stack_worker.load_frame = keep
    assert m["frames"] == 8 and m["skipped_frames"] == [9]  # 별이 안 보이는 장은 뺀다
    bg = np.median(img[1])
    for z, f in zip(stars, flux):  # 별이 제자리에서 번지지 않고 남는다
        y, x = round(z.imag), round(z.real)
        assert img[1, y - 1:y + 2, x - 1:x + 2].max() - bg > .7 * f
    assert max(img[h] - np.median(img[h[0]]) for h in hot
               if min(abs(stars - complex(h[2], h[1]))) > 8) < 40  # 핫픽셀 흔적이 없다


def test_load_frame_kinds():
    buf = io.BytesIO()
    np.save(buf, np.ones((6, 8), np.float32))
    a, wb = stack_worker.load_frame(buf.getvalue())
    assert a.shape == (1, 6, 8) and wb.shape == (1,)
    assert stack_worker.stretch(a, wb).dtype == np.uint16
    assert stack_worker.stretch(np.ones((4, 6, 8), np.float32), np.ones(4)).shape == (6, 8, 3)


def test_process_checks_upload():
    """서버 응답을 흉내 내 업로드 손상과 누락을 본다."""
    r = np.random.default_rng(4)
    a = r.normal(100, 3, (96, 128)).astype(np.float32)
    for y, x in r.integers(8, 88, (8, 2)):
        a[y - 1:y + 2, x - 1:x + 2] += 2000
    buf = io.BytesIO()
    np.save(buf, a)
    blob, sent = buf.getvalue(), {}
    rows = [{"n": n, "sha256": hashlib.sha256(blob).hexdigest(), "weight_path": None} for n in (1, 2, 3)]

    def reply(body):
        return SimpleNamespace(content=body, json=lambda: json.loads(body), raise_for_status=lambda: None)

    def get(url, **_):
        if url.endswith("/frames"):
            return reply(json.dumps(rows).encode())
        return reply(blob if "/frames/" in url else b'{"frames_expected": 5}')

    def post(url, files, data, **_):
        sent.update(json.loads(data["metrics"]), png=files["file"][1])
        return reply(b"{}")

    with patch.object(stack_worker.requests, "get", get), patch.object(stack_worker.requests, "post", post):
        stack_worker.process("http://x", {"id": 1, "session_id": "s"}, baseline=False)
        assert sent["frames"] == 3 and sent["missing_frames"] == 2 and sent["png"][:4] == b"\x89PNG"
        rows[1]["sha256"] = "0" * 64
        try:
            stack_worker.process("http://x", {"id": 1, "session_id": "s"}, baseline=False)
        except RuntimeError as e:
            assert "SHA-256" in str(e)
        else:
            raise AssertionError("손상된 프레임을 합성했다")


if __name__ == "__main__":
    for name, test in list(globals().items()):
        if name.startswith("test_"):
            test()
    print("ok")
