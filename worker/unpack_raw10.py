"""Unpack a SkyGoTo RAW10 + JSON pair without changing mosaic values or the source."""
import argparse
import json
from pathlib import Path

import numpy as np


def unpack(path: Path) -> np.ndarray:
    meta = json.loads(path.with_suffix(".json").read_text(encoding="utf-8"))
    w, h, stride = (meta[k] for k in ("width", "height", "rowStride"))
    if meta["format"] != 37 or w <= 0 or w % 4 or h <= 0 or stride < w // 4 * 5:
        raise ValueError("Invalid RAW10 geometry")
    if path.stat().st_size != h * stride or meta["bytes"] != h * stride:
        raise ValueError("File length does not match metadata")
    if not (meta["timestampNs"] == meta["jpegTimestampNs"] == meta["sensorTimestampNs"]):
        raise ValueError("Capture timestamp mismatch")
    rows = np.memmap(path, dtype=np.uint8, mode="r", shape=(h, stride))
    groups = rows[:, :w // 4 * 5].reshape(h, w // 4, 5)
    if not np.all(np.any(groups, axis=(1, 2))):
        raise ValueError("Empty sensor row")
    mosaic = np.empty((h, w), dtype=np.uint16)
    for i in range(4):
        plane = mosaic[:, i::4]
        plane[:] = groups[:, :, i]
        plane <<= 2
        plane |= (groups[:, :, 4] >> (i * 2)) & 3
    return mosaic


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("raw10", type=Path)
    args = parser.parse_args()
    image = unpack(args.raw10)
    output = args.raw10.with_suffix(".npy")
    with output.open("xb") as stream:
        np.save(stream, image, allow_pickle=False)
    print(output, image.shape, int(image.min()), int(image.max()))
