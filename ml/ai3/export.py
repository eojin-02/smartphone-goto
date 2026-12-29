"""체크포인트 → ONNX → TFLite + model_card.json. 두 venv를 쓴다 (README 참고).

  .venv        python export.py onnx runs/unet.pt      # runs/unet.onnx + 기준 입출력
  .venv-export python export.py tflite runs/unet.onnx  # out/unet/ai3.tflite + model_card.json, 일치 검사
"""
import hashlib
import json
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).parent
CLASSES = ["ok", "cloud", "trail", "hotpixel", "bloom"]


def to_onnx(ckpt: Path) -> None:
    import torch
    from train import load, load_ckpt
    model, c = load_ckpt(ckpt)
    x = torch.from_numpy(load("test")[0][:8].astype(np.float32))
    with torch.no_grad():
        ref = torch.cat([model(x[i:i + 1]) for i in range(8)]).numpy()
    torch.onnx.export(model, (x[:1],), str(ckpt.with_suffix(".onnx")), opset_version=17, dynamo=False,
                      input_names=["frame"], output_names=["logits"])
    np.savez(ckpt.with_suffix(".npz"), x=x.numpy(), ref=ref, meta=json.dumps({"args": c["args"], "val": c["val"]}))


def to_tflite(path: Path) -> None:
    import onnx
    import onnx2tf
    import onnxsim
    from ai_edge_litert.interpreter import Interpreter
    out = HERE / "out" / path.stem
    simp, ok = onnxsim.simplify(onnx.load(path))  # U-Net 업샘플의 Shape 계산을 상수로. 안 하면 추론이 깨진다
    assert ok
    onnx.save(simp, path)
    onnx2tf.convert(input_onnx_file_path=str(path), output_folder_path=str(out), non_verbose=True,
                    copy_onnx_input_output_names_to_tflite=True)
    tfl = out / "ai3.tflite"
    (out / f"{path.stem}_float32.tflite").replace(tfl)

    d = np.load(path.with_suffix(".npz"))
    it = Interpreter(str(tfl), num_threads=4)
    it.allocate_tensors()
    i, o = it.get_input_details()[0], it.get_output_details()[0]
    assert list(i["shape"]) == [1, 256, 256, 5] and list(o["shape"]) == [1, 256, 256, 5], (i["shape"], o["shape"])
    agree, err, ms = [], 0.0, []
    for x, ref in zip(d["x"], d["ref"]):
        it.set_tensor(i["index"], x.transpose(1, 2, 0)[None])
        t = time.time()
        it.invoke()
        ms.append((time.time() - t) * 1000)
        y, r = it.get_tensor(o["index"])[0], ref.transpose(1, 2, 0)
        agree.append((y.argmax(-1) == r.argmax(-1)).mean())
        err = max(err, float(np.abs(y - r).max()))
    print(f"픽셀 일치 {min(agree):.5f}, 최대 logit 차 {err:.4f}, PC CPU {np.median(ms):.0f} ms/타일, "
          f"{tfl.stat().st_size / 1e6:.1f} MB")
    assert min(agree) > 0.999, "TFLite 결과가 PyTorch와 다르다"
    card = {  # 앞의 세 필드가 앱 Ai.kt의 ModelCard 계약
        "inputShape": [1, 256, 256, 5], "normalization": "per_channel_median_mad", "classes": CLASSES,
        "channels": ["R", "G1", "G2", "B", "mean4 - 세션 픽셀별 중앙값 (없으면 0)"],
        "normalizationScope": "frame", "output": "logits NHWC",
        "trainingData": "synthetic only (synth.py)", "sha256": hashlib.sha256(tfl.read_bytes()).hexdigest(),
        **json.loads(str(d["meta"]))}
    (out / "model_card.json").write_text(json.dumps(card, ensure_ascii=False, indent=1), encoding="utf-8")


if __name__ == "__main__":
    {"onnx": to_onnx, "tflite": to_tflite}[sys.argv[1]](Path(sys.argv[2]).resolve())
