"""파이프라인 엔드투엔드 점검.

  python smoke.py [http://localhost:8080]

세션 생성 → 프레임·가중치 맵·로그 업로드(멱등 확인) → 합성 작업 → 워커 처리 → 결과 확인.
서버와 Postgres가 떠 있어야 한다 (README 참고).
"""
import hashlib
import io
import json
import sys
import time

import numpy as np
import requests

sys.path.insert(0, "worker")
import stack_worker  # noqa: E402

API = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080"
SID = "s_smoke_%d" % int(time.time())
H, W, N = 64, 96, 6
CLOUDY = 3


def frame(n: int) -> np.ndarray:
    rng = np.random.default_rng(n)
    a = (100 + rng.normal(0, 4, (H, W))).astype(np.float32)
    for y, x in [(6, 12), (8, 50), (10, 80), (14, 33), (32, 60), (50, 20), (52, 44), (56, 70), (58, 88)]:
        a[y - 1:y + 2, x - 1:x + 2] += 3000          # 별
    if n == CLOUDY:
        a[H // 3:2 * H // 3, :] += 150               # 구름 띠
    return a


def weight(n: int) -> np.ndarray:
    w = np.ones((H // 8, W // 8), np.float32)
    if n == CLOUDY:
        w[1:3, :] = 0.0                              # AI-3가 구름 띠를 깎았다고 가정
    return w


def npy(a: np.ndarray) -> bytes:
    buf = io.BytesIO()
    np.save(buf, a.astype(np.float32))
    return buf.getvalue()


def log_lines() -> str:
    out = []
    for n in range(1, N + 1):
        out.append(json.dumps({
            "type": "frame", "session": SID, "n": n, "t_mono_ms": n * 10_000,
            "t_utc": "2026-12-10T13:0%d:11.120Z" % (n % 10), "exp_s": 10, "iso": 800,
            "centroid": {"dx_px": 0.0, "dy_px": 0.0},
            "corr_arcsec": {"pi": -12.1, "lin": -4.0, "ai": -1.6},
            "artifact_ratio": 0.25 if n == CLOUDY else 0.0,
        }))
    return "\n".join(out) + "\n"


def ok(label: str) -> None:
    print("  ok  " + label, flush=True)


def main() -> int:
    r = requests.post(f"{API}/sessions", timeout=30, json={
        "id": SID, "target": "M42", "ra": 83.822, "dec": -5.391,
        "framesExpected": N, "device": "smoke",
    })
    assert r.status_code == 201, r.text
    ok(f"세션 생성 {SID}")

    for n in range(1, N + 1):
        body = npy(frame(n))
        sha = hashlib.sha256(body).hexdigest()
        r = requests.put(f"{API}/sessions/{SID}/frames/{n}", data=body, timeout=60,
                         headers={"Content-Type": "application/octet-stream", "X-SHA256": sha})
        assert r.status_code == 201, r.text
        # 같은 바이트 재전송은 멱등 (업로드 큐 재시도)
        r2 = requests.put(f"{API}/sessions/{SID}/frames/{n}", data=body, timeout=60,
                          headers={"Content-Type": "application/octet-stream", "X-SHA256": sha})
        assert r2.json()["duplicate"] is True, r2.text

        wbody = npy(weight(n))
        r3 = requests.put(f"{API}/sessions/{SID}/frames/{n}/weightmap", data=wbody, timeout=60,
                          headers={"Content-Type": "application/octet-stream",
                                   "X-SHA256": hashlib.sha256(wbody).hexdigest()})
        assert r3.status_code == 201, r3.text
    ok(f"프레임 {N}장 + 가중치 맵 업로드, 재전송 멱등")

    bad = requests.put(f"{API}/sessions/{SID}/frames/1", data=b"xx", timeout=30,
                       headers={"Content-Type": "application/octet-stream", "X-SHA256": "00" * 32})
    assert bad.status_code == 400, bad.status_code
    ok("해시가 다르면 400")

    r = requests.put(f"{API}/sessions/{SID}/log", data=log_lines().encode(), timeout=30,
                     headers={"Content-Type": "text/plain; charset=utf-8"})
    assert r.status_code == 200, r.text
    assert len(requests.get(f"{API}/sessions/{SID}/log", timeout=30).text.splitlines()) == N
    ok("세션 로그 JSONL 적재")

    r = requests.post(f"{API}/sessions/{SID}/stack", timeout=30)
    assert r.status_code == 202, r.text
    again = requests.post(f"{API}/sessions/{SID}/stack", timeout=30)
    assert again.json()["queued"] is False, again.text
    ok("합성 작업 큐 등록 (중복 등록 안 됨)")

    job = requests.post(f"{API}/jobs/claim", timeout=30).json()
    assert job and job["session_id"] == SID, job
    assert requests.post(f"{API}/jobs/claim", timeout=30).json() == {}, "SKIP LOCKED: 두 번 잡히면 안 된다"
    ok(f"작업 claim #{job['id']}")

    stack_worker.process(API, job, baseline=True)

    res = requests.get(f"{API}/sessions/{SID}/result", timeout=30).json()
    assert res["state"] == "done", res
    metrics = json.loads(res["metrics"])
    assert metrics["frames"] == N, metrics
    assert metrics["snr_weighted"] > 0 and metrics["snr_mean"] > 0, metrics
    ok("결과 지표 " + json.dumps(metrics, ensure_ascii=False))

    png = requests.get(f"{API}/sessions/{SID}/result/file", timeout=60).content
    assert png[:8] == b"\x89PNG\r\n\x1a\n" and len(png) > 1000, len(png)
    ok(f"합성 결과 PNG {len(png)}바이트")

    print("PASS", SID)
    return 0


if __name__ == "__main__":
    sys.exit(main())
