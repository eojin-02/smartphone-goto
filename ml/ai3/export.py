"""체크포인트 → ONNX → TFLite + model_card.json. 두 venv를 쓴다 (README 참고).

  .venv        python export.py onnx runs/ai3-v2/unet.pt      # .onnx + 기준 입출력
  .venv-export python export.py tflite runs/ai3-v2/unet.onnx  # out/ai3-v2/unet/ai3.tflite + model_card.json, 일치 검사
"""
import hashlib
import json
import sys
import time
from pathlib import Path

import numpy as np

HERE = Path(__file__).parent
CONTRACT = json.loads((HERE / "contract.json").read_text(encoding="utf-8"))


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
    out = HERE / "out" / CONTRACT["version"] / path.stem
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
    assert list(i["shape"]) == CONTRACT["inputShape"] and list(o["shape"]) == [1, 256, 256, 5], (i["shape"], o["shape"])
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
    card = {
        **CONTRACT,  # 앱 Ai.kt의 ModelCard가 검사하는 부분
        "normalizationFormula": "(x - median(x)) / max(1e-4, 1.4826 * median(|d - median(d)|) / sqrt(2)), "
                                "d = 가로 이웃 픽셀 차이. 채널별, 타일이 아니라 프레임 전체로 계산",
        "inputUnit": "(DN - black) / (white - black)", "output": "logits NHWC",
        "tiling": {"tile": 256, "overlap": 32, "rule": "마지막 타일은 프레임 끝에 맞춤(패딩 없음). 겹친 쪽 가장자리 "
                   "16px은 버리고 프레임 가장자리만 그대로 사용 (train.py predict_frame)"},
        "evaluationNote": "val 점수는 합성 데이터로 잰 파이프라인 동작 확인용이며 성능 지표가 아니다. "
                          "보고용 성능은 실제 사진 사람 라벨 50장(세션 분리)으로 측정한다.",
        "trainingData": "synthetic only (synth.py)", "sha256": hashlib.sha256(tfl.read_bytes()).hexdigest(),
        **json.loads(str(d["meta"]))}
    (out / "model_card.json").write_text(json.dumps(card, ensure_ascii=False, indent=1), encoding="utf-8")


if __name__ == "__main__":
    {"onnx": to_onnx, "tflite": to_tflite}[sys.argv[1]](Path(sys.argv[2]).resolve())
