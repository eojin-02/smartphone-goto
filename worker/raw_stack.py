"""Stack a completed SkyGoTo RAW session. Keep other polling workers stopped."""
import argparse
import hashlib
import io
import json
import re
from pathlib import Path

import numpy as np
import rawpy
import requests
from PIL import Image

from stack_worker import API, stretch16


def decode(blob):
    # Linear luminance, no image-specific automatic brightening or embedded preview.
    with rawpy.imread(io.BytesIO(blob)) as raw:
        rgb = raw.postprocess(output_bps=16, gamma=(1, 1), no_auto_bright=True,
                              user_flip=0, user_wb=[1.0] * 4)
    gray = rgb[:, :, 1].astype(np.float32)
    gray *= 2
    gray += rgb[:, :, 0]
    gray += rgb[:, :, 2]
    gray *= 0.25
    return gray


def combine(rows, fetch):
    total = None
    for row in rows:
        n = row["n"]
        blob = fetch(n)
        if hashlib.sha256(blob).hexdigest() != row["sha256"]:
            raise ValueError(f"Frame {n}: SHA-256 mismatch")
        image = decode(blob)
        del blob
        if total is None:
            total = image
        else:
            if image.shape != total.shape:
                raise ValueError(f"Frame {n}: inconsistent dimensions")
            total += image
        print(f"RAW {n}/{len(rows)}", flush=True)
    if total is None:
        raise ValueError("Empty session")
    return total / len(rows)


def run(api, sid, output):
    if not re.fullmatch(r"raw-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", sid):
        raise ValueError("Expected raw- UUID session ID")
    root = f"/sessions/{sid}"

    def call(method, path, **kwargs):
        response = requests.request(method, api.rstrip("/") + path, timeout=(10, 300), **kwargs)
        response.raise_for_status()
        return response

    expected = int(call("GET", root).json()["frames_expected"])
    rows = sorted(call("GET", root + "/frames").json(), key=lambda r: r["n"])
    if not 2 <= expected <= 100 or [r["n"] for r in rows] != list(range(1, expected + 1)):
        raise ValueError("Need 2-100 fully uploaded consecutive DNG frames")
    if call("GET", root + "/result").json()["state"] in ("done", "running"):
        raise RuntimeError("Result already available or in progress: " + api + root + "/result")
    # Filter claim by the same session-specific type so unrelated jobs stay queued.
    kind = {"type": "mean-" + sid}
    call("POST", root + "/stack", params=kind)
    job = call("POST", "/jobs/claim", params=kind).json()
    if job.get("session_id") != sid:
        raise RuntimeError("Cannot claim this session. Check other workers.")
    task = f"/jobs/{job['id']}"
    try:
        mean = combine(rows, lambda n: call("GET", f"{root}/frames/{n}").content)
        png = io.BytesIO()
        Image.fromarray(stretch16(mean)).save(png, format="PNG")
        metrics = dict(frames=expected, method="linear_luminance_mean", alignment="none",
                       width=mean.shape[1], height=mean.shape[0])
    except Exception as error:
        call("POST", task + "/fail", data=str(error)[:500].encode(),
             headers={"Content-Type": "text/plain"})
        raise
    call("POST", task + "/complete", files={"file": ("stack.png", png.getvalue(), "image/png")},
         data={"metrics": json.dumps(metrics)})
    if call("GET", root + "/result/file").content != png.getvalue():
        raise RuntimeError("Server PNG verification failed")
    output.write_bytes(png.getvalue())
    print(f"Saved {output.resolve()} | {api}{root}/result/file")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("session")
    parser.add_argument("--api", default=API)
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()
    run(args.api, args.session, args.output or Path(f"{args.session}.png"))
