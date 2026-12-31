"""핫픽셀 찾기와 제거. 합성 워커와 AI-3 학습 데이터(ml/ai3/real.py)가 같이 쓴다. 프레임은 [R, G1, G2, B] (4,H,W)."""
from __future__ import annotations

from collections.abc import Iterable
from concurrent.futures import ThreadPoolExecutor

import numpy as np

MIN_HOT_FRAMES = 5  # 고정 핫픽셀은 이만큼은 모여야 노이즈와 구분된다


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
