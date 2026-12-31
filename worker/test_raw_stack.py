"""Run from worker/ with python -m unittest test_raw_stack (requires tifffile)."""
import hashlib
import io
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import numpy as np
import tifffile
from PIL import Image
from raw_stack import combine, decode, run, stretch16


def make_dng(seed):
    buf = io.BytesIO()
    pixels = np.random.default_rng(seed).integers(50, 1500, (256, 320), dtype=np.uint16)
    pixels[80:120, 120:170] += 1000
    matrix = tuple(y for x in np.eye(3, dtype=int).flatten() for y in (int(x), 1))
    tifffile.imwrite(buf, pixels, photometric=32803, metadata=None, extratags=[
        (50706, 'B', 4, (1, 4, 0, 0), False), (50707, 'B', 4, (1, 1, 0, 0), False),
        (50708, 's', 0, 'Test Camera', False), (33421, 'H', 2, (2, 2), False),
        (33422, 'B', 4, (0, 1, 1, 2), False), (50717, 'I', 1, 4095, False),
        (50721, '2i', 9, matrix, False), (50778, 'H', 1, 21, False)])
    return buf.getvalue()


class TestRawStack(unittest.TestCase):
    sid = "raw-00000000-0000-4000-8000-000000000001"

    def test_corruption(self):
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            combine([dict(n=1, sha256="bad")], lambda n: b"corrupt")

    @patch("raw_stack.requests.request")
    def test_incomplete(self, request):
        request.return_value.json.side_effect = [{"frames_expected": 3}, [{"n": 1}, {"n": 3}]]
        with self.assertRaisesRegex(ValueError, "consecutive"):
            run("http://localhost", self.sid, Path("unused.png"))
        self.assertEqual(request.call_count, 2)

    @patch("raw_stack.requests.request")
    def test_three_dng(self, request):
        frames = [make_dng(i) for i in range(3)]
        rows = [dict(n=i, sha256=hashlib.sha256(blob).hexdigest())
                for i, blob in enumerate(frames, 1)]
        def respond(method, url, **kwargs):
            r = Mock()
            if url.endswith(self.sid):
                r.json.return_value = {"frames_expected": 3}
            elif url.endswith("/frames"):
                r.json.return_value = rows[::-1]
            elif url.endswith("/result"):
                r.json.return_value = {"state": "none"}
            elif url.endswith(("/claim", "/stack")):
                self.assertEqual(kwargs["params"]["type"], "mean-" + self.sid)
                r.json.return_value = {"session_id": self.sid, "id": 1}
            elif "/frames/" in url:
                r.content = frames[int(url[-1]) - 1]
            elif url.endswith("/jobs/1/complete"):
                self.png = kwargs["files"]["file"][1]
            elif url.endswith("/result/file"):
                r.content = self.png
            else:
                self.fail(url)
            return r
        request.side_effect = respond
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "out.png"
            run("http://localhost", self.sid, path)
            expected = stretch16(np.mean([decode(b) for b in frames], axis=0))
            with Image.open(path) as image:
                np.testing.assert_array_equal(np.asarray(image), expected)
