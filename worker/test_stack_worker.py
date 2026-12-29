"""python test_stack_worker.py — 서버 없이 합성 식만 점검."""
import numpy as np

from stack_worker import stack


def test_zero_weights_fall_back_to_mean():
    frames = [np.full((8, 8), v, np.float32) for v in (10, 20, 60)]
    img, m = stack(frames, [np.zeros((8, 8), np.float32)] * 3, baseline=False)
    assert np.isfinite(img).all() and np.allclose(img, 30)
    assert m["fallback_fraction"] == 1.0


def test_only_dead_pixels_fall_back():
    frames = [np.full((8, 8), v, np.float32) for v in (10, 20, 60)]
    weights = [np.ones((8, 8), np.float32), np.ones((8, 8), np.float32), np.zeros((8, 8), np.float32)]
    for w in weights:
        w[0, :4] = 1e-4  # 0은 아니지만 합이 1e-3 이하
    img, m = stack(frames, weights, baseline=False)
    assert np.allclose(img[0, :4], 30) and np.allclose(img[1:], 15)
    assert m["fallback_fraction"] == 4 / 64


if __name__ == "__main__":
    test_zero_weights_fall_back_to_mean()
    test_only_dead_pixels_fall_back()
    print("ok")
