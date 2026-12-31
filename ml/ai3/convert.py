"""촬영한 DNG → AI-3 데이터셋 (train.py test-real이 읽는 형식).

  python convert.py <세션 폴더> <출력 폴더>   # 폴더 하나 = 같은 설정으로 이어 찍은 촬영 한 번. 파일 이름 순서가 촬영 순서
  python convert.py check                    # 자체 점검

<출력>/<세션>_<이름>.npy          packed (4,H,W)
<출력>/<세션>_<이름>.median.npy   정렬한 지난 최대 5장의 중앙값 (기록이 없는 프레임은 안 만든다)
<출력>/preview/<세션>_<이름>.png, .diff.png   라벨링할 때 보는 그림
정답 마스크 <출력>/<세션>_<이름>.png 는 사람이 만든다.

센서 원본(Bayer) DNG만 된다. Expert RAW는 이미 색을 합성한 3채널이라 앱 입력과 다르므로 거부한다.
"""
from __future__ import annotations

import re
import struct
import sys
import tempfile
from pathlib import Path

import numpy as np
import rawpy
from PIL import Image

from synth import CONTRACT, draw_stars, model_input, normalize, session_median

FULL = CONTRACT["medianFrames"]


# ---------- 앱과 같은 식이어야 하는 부분 ----------

def read_packed(path: Path) -> np.ndarray:
    """Bayer.kt의 pack(): (4,H,W) float32 [R, G1, G2, B], 블랙 0·화이트 1, 0에서 자르지 않는다. G1은 R과 같은 행의 G."""
    try:
        with path.open("rb") as f, rawpy.imread(f) as raw:  # 경로 대신 파일 객체: 한글 경로에서도 열린다
            a = raw.raw_image_visible
            if a.ndim != 2 or raw.raw_pattern is None or raw.raw_pattern.shape != (2, 2):
                raise ValueError("Bayer가 아니다")
            colors = raw.raw_colors_visible[:2, :2]
            black, white = raw.black_level_per_channel, raw.white_level
            letter = np.array(list(raw.color_desc.decode()))[colors]
            a = a.astype(np.float32)
    except (rawpy.LibRawError, ValueError) as e:
        raise SystemExit(f"{path.name}: 센서 원본(Bayer) DNG가 아니거나 읽을 수 없다 ({e}). "
                         "Expert RAW 말고 SkyGoTo 앱의 RAW로 찍은 파일을 써야 한다") from None
    if sorted(letter.ravel()) != ["B", "G", "G", "R"]:
        raise SystemExit(f"{path.name}: 모르는 색 배열 {letter.tolist()}")
    (ry, rx), = np.argwhere(letter == "R")
    h, w = a.shape[0] // 2, a.shape[1] // 2
    out = np.empty((4, h, w), np.float32)
    for c, (y, x) in enumerate([(ry, rx), (ry, 1 - rx), (1 - ry, rx), (1 - ry, 1 - rx)]):
        b = black[colors[y, x]]
        out[c] = (a[y:2 * h:2, x:2 * w:2] - b) / (white - b)
    return out


def detect(p: np.ndarray, k: float = 6., max_blob: int = 400, max_stars: int = 60) -> np.ndarray:
    """StarDetector.kt의 detect(): 밝은 순서의 (x, y)."""
    def median(a):
        return np.partition(a.ravel(), a.size // 2)[a.size // 2]

    med = median(p)
    ys, xs = np.nonzero(p >= med + k * 1.4826 * max(median(np.abs(p - med)), 1e-6))
    left = dict(zip(zip(ys.tolist(), xs.tolist()), (p[ys, xs] - med).tolist()))
    stars = []
    while left:
        first = next(iter(left))
        stack, blob, overflow = [(first, left.pop(first))], [], False
        while stack:
            (y, x), v = stack.pop()
            blob.append((x, y, v))
            for q in [(y + j, x + i) for j in (-1, 0, 1) for i in (-1, 0, 1)]:
                if q in left:
                    if len(stack) >= max_blob:  # 구름처럼 큰 덩어리는 별이 아니다
                        overflow = True
                    else:
                        stack.append((q, left.pop(q)))
        if not overflow and 2 <= len(blob) <= max_blob:
            b = np.array(blob)
            s = b[:, 2].sum()
            stars.append((s, *(b[:, :2] * b[:, 2:]).sum(0) / s))
    stars.sort(key=lambda s: -s[0])
    return np.array([s[1:] for s in stars[:max_stars]]).reshape(-1, 2)


def offset(ref: np.ndarray, cur: np.ndarray, search: float = 12.) -> np.ndarray | None:
    """Registrar.offset(): 가장 가까운 별끼리 짝지은 이동량의 중앙값."""
    if not len(ref) or not len(cur):
        return None
    d = cur[None] - ref[:30, None]
    dist = np.hypot(d[..., 0], d[..., 1])
    near = dist.argmin(1)
    ok = dist.min(1) < search
    return np.median(d[np.arange(len(d)), near][ok], 0) if ok.sum() >= 3 else None


class MedianHistory:
    """ModelInput.kt의 MedianHistory."""

    def __init__(self):
        self.ref, self.at, self.misses, self.past = np.zeros((0, 2)), np.zeros(2), 0, []

    def add(self, pixels: np.ndarray, stars: np.ndarray):
        """→ (이 프레임의 위치, 넣기 전의 기록, 별 정렬에 성공했는지)"""
        step = offset(self.ref + self.at, stars)
        if step is not None:
            self.at = self.at + step
        else:
            miss = len(stars) >= 3
            if miss and len(self.ref):
                self.misses += 1
            if not (miss and (not len(self.ref) or self.misses >= FULL)):
                return self.at, list(self.past), False
            self.ref, self.at, self.past = stars, np.zeros(2), []
        self.misses = 0
        history = list(self.past)
        self.past = (self.past + [(pixels, *self.at)])[-FULL:]
        return self.at, history, True


# ---------- 변환 ----------

def stretch(a: np.ndarray) -> np.ndarray:
    return (np.arcsinh(np.clip(a + 2, 0, 60)) / np.arcsinh(60) * 255).astype(np.uint8)


def dng_files(src: Path) -> list[Path]:
    """촬영 순서(파일 이름의 숫자 순서)대로."""
    files = sorted((p for p in src.iterdir() if p.suffix.lower() == ".dng"),
                   key=lambda p: [(not s.isdigit(), int(s) if s.isdigit() else 0, s) for s in re.split(r"(\d+)", p.name)])
    if not files:
        raise SystemExit(f"{src}: DNG가 없다")
    return files


def convert(src: Path, out: Path) -> int:
    files = dng_files(src)
    (out / "preview").mkdir(parents=True, exist_ok=True)
    history, shape = MedianHistory(), None
    for f in files:
        packed = read_packed(f)
        if packed.shape != (shape or packed.shape):
            raise SystemExit(f"{f.name}: 크기가 앞 프레임과 다르다. 촬영 설정이 다르면 폴더를 나눠야 한다")
        shape = packed.shape
        mean = packed.mean(0)
        stars = detect(mean)
        at, past, aligned = history.add(mean, stars)
        name = f"{src.resolve().name}_{f.stem}"
        np.save(out / f"{name}.npy", packed)
        med = out / f"{name}.median.npy"
        med.unlink(missing_ok=True)  # 다시 변환할 때 옛 중앙값이 남지 않게
        diff = np.zeros(mean.shape, np.float32)
        if past:
            m = session_median(past, *at)
            np.save(med, m)
            diff = np.nan_to_num(mean - m)
        x = normalize(np.concatenate([packed, diff[None]]).astype(np.float32))
        rgb = np.stack([stretch(x[0]), stretch((x[1] + x[2]) / 2), stretch(x[3])], -1)
        Image.fromarray(rgb).save(out / "preview" / f"{name}.png")
        Image.fromarray(stretch(x[4])).save(out / "preview" / f"{name}.diff.png")
        print(f"{name}: {mean.shape[1]}x{mean.shape[0]}, 별 {len(stars)}, 이동 ({at[0]:+.1f}, {at[1]:+.1f}), "
              f"지난 프레임 {len(past)}장" + ("" if aligned else "  ← 별 정렬 실패(구름?), 직전 위치 사용"), flush=True)
    return len(files)


# ---------- 자체 점검 ----------

def write_dng(path: Path, a: np.ndarray, cfa=(0, 1, 1, 2), black=(0, 0, 0, 0), white=1023) -> None:
    """압축 없는 최소 DNG. a가 (H,W)면 Bayer, (H,W,3)이면 Expert RAW 같은 LinearRaw."""
    bayer, spp = a.ndim == 2, 1 if a.ndim == 2 else 3
    data = a.astype("<u2").tobytes()
    tags = [(254, "I", [0]), (256, "I", [a.shape[1]]), (257, "I", [a.shape[0]]), (258, "H", [16] * spp),
            (259, "H", [1]), (262, "H", [32803 if bayer else 34892]), (271, "s", b"Test\0"), (272, "s", b"Test\0"),
            (273, "I", [8]), (274, "H", [1]), (277, "H", [spp]), (278, "I", [a.shape[0]]), (279, "I", [len(data)]),
            (50706, "B", [1, 4, 0, 0]), (50708, "s", b"Test\0"), (50717, "I", [white] * spp)]
    if bayer:
        tags += [(33421, "H", [2, 2]), (33422, "B", list(cfa)), (50713, "H", [2, 2]), (50714, "I", list(black))]
    tags.sort()
    ifd = 8 + len(data)
    extra_at, extra, body = ifd + 2 + 12 * len(tags) + 4, b"", b""
    for t, ty, v in tags:
        raw = v if ty == "s" else struct.pack(f"<{len(v)}{ty}", *v)
        value = raw.ljust(4, b"\0")
        if len(raw) > 4:
            value = struct.pack("<I", extra_at + len(extra))
            extra += raw + b"\0" * (len(raw) % 2)
        body += struct.pack("<HHI", t, {"B": 1, "s": 2, "H": 3, "I": 4}[ty], len(v)) + value
    path.write_bytes(struct.pack("<2sHI", b"II", 42, ifd) + data + struct.pack("<H", len(tags)) + body + b"\0" * 4 + extra)


def self_check() -> None:
    r = np.random.default_rng(0)
    with tempfile.TemporaryDirectory() as t:
        tmp = Path(t)
        # 네 가지 Bayer 배열 × 위치마다 다른 블랙 레벨. pos = Bayer.kt의 POSITIONS
        a, black = r.integers(40, 1023, (64, 96)), [60, 61, 62, 63]
        for cfa, pos in {(0, 1, 1, 2): (0, 1, 2, 3), (1, 0, 2, 1): (1, 0, 3, 2),
                         (1, 2, 0, 1): (2, 3, 0, 1), (2, 1, 1, 0): (3, 2, 1, 0)}.items():
            write_dng(tmp / "x.dng", a, cfa, black)
            want = np.stack([(a[p // 2::2, p % 2::2] - black[p]) / (1023 - black[p]) for p in pos])
            assert np.allclose(read_packed(tmp / "x.dng"), want, atol=1e-6), cfa
            assert want.min() < 0  # 블랙보다 어두운 값도 잘리지 않는다

        # Expert RAW 같은 3채널은 거부한다
        write_dng(tmp / "x.dng", np.stack([a] * 3, -1))
        try:
            read_packed(tmp / "x.dng")
        except SystemExit:
            pass
        else:
            raise AssertionError("LinearRaw를 받아들였다")

        # 별이 흐르는 촬영: 이동량을 되찾고, 새로 생긴 궤적만 차이 채널에 남는다
        src, out = tmp / "촬영1", tmp / "out"
        src.mkdir()
        h, w, n = 200, 300, 12  # 이름이 1..12: 숫자 순서로 읽는지도 본다
        stars = np.stack([r.uniform(20, w - 60, 40), r.uniform(20, h - 40, 40), r.uniform(100, 400, 40)], 1)
        for i in range(n):
            img = 100 + draw_stars(h, w, stars, 1.3, 2. * i, 1. * i) + r.normal(0, 3, (h, w))
            if i == n - 1:
                img[150] += 60
            write_dng(src / f"{i + 1}.dng", np.repeat(np.repeat(img, 2, 0), 2, 1).round().clip(0, 1023), black=[64] * 4)
        assert convert(src, out) == n
        packed, med = np.load(out / "촬영1_12.npy"), np.load(out / "촬영1_12.median.npy")
        diff = np.nan_to_num(packed.mean(0) - med)
        noise = np.median(np.abs(diff)) * 1.4826
        assert np.median(diff[150, 30:250]) > 10 * noise
        assert np.mean(np.abs(np.delete(diff, 150, 0)) > 10 * noise) < .01
        assert not (out / "촬영1_1.median.npy").exists() and not list(out.glob("*.png"))  # 미리보기를 마스크로 읽으면 안 된다

        # 파일로 저장한 결과가 앱과 같은 식(model_input)과 일치한다
        hist = MedianHistory()
        for i in range(n):
            p = read_packed(src / f"{i + 1}.dng")
            at, past, _ = hist.add(p.mean(0), detect(p.mean(0)))
        assert np.allclose(at, [2. * (n - 1), n - 1], atol=.2), at
        assert np.allclose(normalize(np.concatenate([packed, diff[None]]).astype(np.float32)), model_input(p, past, *at))
    print("ok")


if __name__ == "__main__":
    if sys.argv[1:] == ["check"]:
        self_check()
    elif len(sys.argv) == 3:
        convert(Path(sys.argv[1]), Path(sys.argv[2]))
    else:
        raise SystemExit(__doc__)
