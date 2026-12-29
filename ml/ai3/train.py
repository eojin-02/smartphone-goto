"""AI-3 파인튜닝: U-Net+ResNet-18(메인) / LR-ASPP MobileNetV3(기준선).

  python train.py data                               # 합성 데이터 캐시
  python train.py fit --model unet --steps 3000      # 학습 → runs/<이름>.pt
  python train.py test runs/unet.pt runs/lraspp.pt   # 시험셋 평가 (튜닝에 쓰지 않는다)
"""
from __future__ import annotations

import argparse
import json
import time
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

from synth import CLASSES, TILE, fixed_set

HERE = Path(__file__).parent
DATA, RUNS = HERE / "data", HERE / "runs"
# 이름: (시드, 프레임 수, 분포 이동)
SPLITS = {"train": (1, 1200, False), "val": (2, 80, False), "test": (3, 150, False), "test_shifted": (4, 100, True)}
# HF 저장소와 고정 커밋
HF = {
    "unet": ("smp-hub/resnet18.imagenet", "2342da24790e8544df7e13341baea94680e6dee1"),
    "lraspp": ("ferrotorch/lraspp_mobilenet_v3_large", "f78b07d0b8a4b8b006cefc6f8b4aa185ea8ea1dd"),
}


# ---------- 데이터 ----------

def _chunk(a):
    seed, start, n, shifted = a
    from synth import make_frame, tiles
    p = [tiles(*make_frame(np.random.default_rng([seed, i]), shifted)) for i in range(start, start + n)]
    # clip은 float16 범위 때문. 모델이 asinh로 누르므로 정보 손실은 없다시피 하다
    return start, np.concatenate([x for x, _ in p]).clip(-1e4, 1e4).astype(np.float16), np.concatenate([y for _, y in p])


def make_data(workers: int) -> None:
    DATA.mkdir(exist_ok=True)
    with ProcessPoolExecutor(workers) as ex:
        for name, (seed, n, sh) in SPLITS.items():
            t = time.time()
            X = np.lib.format.open_memmap(DATA / f"{name}_x.npy", "w+", np.float16, (n * 4, 5, TILE, TILE))
            Y = np.lib.format.open_memmap(DATA / f"{name}_y.npy", "w+", np.uint8, (n * 4, TILE, TILE))
            for s, x, y in ex.map(_chunk, [(seed, s, min(10, n - s), sh) for s in range(0, n, 10)]):
                X[s * 4:s * 4 + len(x)], Y[s * 4:s * 4 + len(y)] = x, y
            X.flush(), Y.flush()
            print(f"{name}: {n * 4} tiles, {time.time() - t:.0f}s", flush=True)


def load(name: str):
    return np.load(DATA / f"{name}_x.npy", mmap_mode="r"), np.load(DATA / f"{name}_y.npy", mmap_mode="r")


# ---------- 모델 ----------

def build(name: str, pretrained: bool = True):
    import torch
    from torch import nn

    def weights():
        from huggingface_hub import hf_hub_download
        from safetensors.torch import load_file
        repo, rev = HF[name]
        return load_file(hf_hub_download(repo, "model.safetensors", revision=rev))

    def widen(w):  # RGB 첫 합성곱 → 5채널: 필터를 돌려 쓰고 활성 크기를 맞춘다
        return w[:, [0, 1, 1, 2, 1]] * 3 / 5

    if name == "unet":
        import segmentation_models_pytorch as smp
        net = smp.Unet("resnet18", encoder_weights=None, in_channels=5, classes=len(CLASSES))
        if pretrained:
            sd = weights()
            sd["conv1.weight"] = widen(sd["conv1.weight"])
            net.encoder.load_state_dict(sd)  # strict
    else:
        from torchvision.models.segmentation import lraspp_mobilenet_v3_large
        net = lraspp_mobilenet_v3_large(weights=None, weights_backbone=None, num_classes=21)
        if pretrained:  # 이 저장소는 백본 키에 'features.'가 더 붙어 있다. strict가 아니면 조용히 랜덤으로 남는다
            net.load_state_dict({k.replace("backbone.features.", "backbone."): v for k, v in weights().items()})
        old = net.backbone["0"][0]
        new = nn.Conv2d(5, old.out_channels, old.kernel_size, old.stride, old.padding, bias=False)
        new.weight.data = widen(old.weight.data)
        net.backbone["0"][0] = new
        h = net.classifier
        h.low_classifier = nn.Conv2d(h.low_classifier.in_channels, len(CLASSES), 1)
        h.high_classifier = nn.Conv2d(h.high_classifier.in_channels, len(CLASSES), 1)

    class Seg(nn.Module):
        """asinh 압축을 그래프 안에 넣어, 앱은 model_card의 median/MAD 정규화만 하면 된다."""

        def __init__(self):
            super().__init__()
            self.net = net

        def forward(self, x):
            x = x / 3  # asinh를 풀어 쓴 식: ONNX/TFLite 변환기가 asinh를 모른다
            y = self.net(torch.sign(x) * torch.log(x.abs() + torch.sqrt(x * x + 1)))
            return y["out"] if isinstance(y, dict) else y

    return Seg()


def load_ckpt(path, device="cpu"):
    import torch
    c = torch.load(path, map_location="cpu", weights_only=True)
    m = build(c["args"]["model"], pretrained=False)
    m.load_state_dict(c["state"])
    return m.to(device).eval(), c


# ---------- 평가 ----------

def score(cm: np.ndarray) -> dict:
    """cm[정답, 예측]"""
    tp, gt, pr = np.diag(cm).astype(float), cm.sum(1), cm.sum(0)
    iou = tp / np.maximum(gt + pr - tp, 1)
    out = {c: {"iou": round(float(iou[i]), 4), "recall": round(float(tp[i] / max(gt[i], 1)), 4),
               "precision": round(float(tp[i] / max(pr[i], 1)), 4)} for i, c in enumerate(CLASSES)}
    out["defect_miou"] = round(float(iou[1:].mean()), 4)
    return out


def evaluate(model, split: str, device: str, bs: int = 32) -> dict:
    import torch
    X, Y = load(split)
    cm = np.zeros((5, 5), np.int64)
    model.eval()
    with torch.no_grad(), torch.autocast(device, torch.bfloat16):
        for i in range(0, len(X), bs):
            p = model(torch.from_numpy(X[i:i + bs].astype(np.float32)).to(device)).argmax(1).cpu().numpy()
            cm += np.bincount((Y[i:i + bs].astype(np.int64) * 5 + p).ravel(), minlength=25).reshape(5, 5)
    return score(cm)


# ---------- 학습 ----------

def loss_fn(logits, y, kind: str, w):
    import torch
    import torch.nn.functional as F
    logits = logits.float()
    logp = F.log_softmax(logits, 1)
    p = logp.exp()
    ce = F.nll_loss(logp, y, reduction="none")
    if kind == "focal_dice":
        ce = ce * (1 - p.gather(1, y[:, None])[:, 0]) ** 2
    ce = (ce * w[y]).mean()
    t = F.one_hot(y, len(CLASSES)).permute(0, 3, 1, 2).float()
    inter, tot = (p * t).sum((0, 2, 3)), (p + t).sum((0, 2, 3))
    present = t.sum((0, 2, 3)) > 0  # 배치에 없는 클래스는 Dice에서 뺀다
    return ce + (1 - (2 * inter + 1) / (tot + 1))[present].mean()


def fit(a) -> dict:
    import torch
    dev = a.device or ("xpu" if torch.xpu.is_available() else "cuda" if torch.cuda.is_available() else "cpu")
    torch.manual_seed(a.seed)
    rng = np.random.default_rng(a.seed)
    X, Y = load("train")
    model = build(a.model, not a.scratch).to(dev)
    first = {id(p) for p in (model.net.encoder if a.model == "unet" else model.net.backbone).parameters()}
    groups = [{"params": [p for p in model.parameters() if id(p) in first], "lr": a.lr * a.enc_mult},
              {"params": [p for p in model.parameters() if id(p) not in first], "lr": a.lr}]
    opt = torch.optim.AdamW(groups, weight_decay=1e-2)
    sch = torch.optim.lr_scheduler.OneCycleLR(opt, [g["lr"] for g in groups], total_steps=a.steps, pct_start=.1)
    w = torch.tensor([1., 1., 4., 8., 2.], device=dev)
    best, state, t0, run = -1.0, None, time.time(), 0.0
    for step in range(1, a.steps + 1):
        idx = np.sort(rng.choice(len(X), a.batch, replace=False))
        x = torch.from_numpy(X[idx].astype(np.float32)).to(dev)
        y = torch.from_numpy(Y[idx].astype(np.int64)).to(dev)
        k, flip = int(rng.integers(4)), rng.random() < .5
        x, y = torch.rot90(x, k, (2, 3)), torch.rot90(y, k, (1, 2))
        if flip:
            x, y = x.flip(3), y.flip(2)
        model.train()
        with torch.autocast(dev, torch.bfloat16):
            out = model(x)
        loss = loss_fn(out, y, a.loss, w)
        opt.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step(), sch.step()
        if step % 50 == 0:
            run = loss.item()
            if not np.isfinite(run):
                raise RuntimeError(f"loss {run} at step {step}")
        if step % a.eval_every == 0 or step == a.steps:
            v = evaluate(model, "val", dev)
            print(f"{a.name} {step}/{a.steps} loss {run:.3f} val {v['defect_miou']:.4f} "
                  + " ".join(f"{c}={v[c]['iou']:.3f}" for c in CLASSES[1:]) + f" {time.time() - t0:.0f}s", flush=True)
            if v["defect_miou"] > best:
                best, bestv = v["defect_miou"], v
                state = {k: t.detach().cpu().clone() for k, t in model.state_dict().items()}
    RUNS.mkdir(exist_ok=True)
    args = {k: v for k, v in vars(a).items() if isinstance(v, (int, float, str, bool))}
    torch.save({"state": state, "args": args, "val": bestv}, RUNS / f"{a.name}.pt")
    return bestv


def main() -> None:
    p = argparse.ArgumentParser()
    s = p.add_subparsers(dest="cmd", required=True)
    d = s.add_parser("data")
    d.add_argument("--workers", type=int, default=6)
    f = s.add_parser("fit")
    f.add_argument("--model", choices=list(HF), required=True)
    f.add_argument("--name")
    f.add_argument("--steps", type=int, default=3000)
    f.add_argument("--batch", type=int, default=16)
    f.add_argument("--lr", type=float, default=1e-3)
    f.add_argument("--enc-mult", type=float, default=0.3, help="사전학습 인코더 학습률 배수")
    f.add_argument("--loss", choices=["ce_dice", "focal_dice"], default="ce_dice")
    f.add_argument("--eval-every", type=int, default=500)
    f.add_argument("--seed", type=int, default=0)
    f.add_argument("--scratch", action="store_true", help="HF 가중치 없이 (사전학습 효과 확인용)")
    f.add_argument("--device")
    t = s.add_parser("test")
    t.add_argument("ckpt", nargs="+")
    t.add_argument("--device")
    a = p.parse_args()
    if a.cmd == "data":
        make_data(a.workers)
    elif a.cmd == "fit":
        a.name = a.name or a.model
        fit(a)
    else:
        import torch
        dev = a.device or ("xpu" if torch.xpu.is_available() else "cuda" if torch.cuda.is_available() else "cpu")
        res = {}
        for c in a.ckpt:
            m, _ = load_ckpt(c, dev)
            res[Path(c).stem] = {sp: evaluate(m, sp, dev) for sp in ("test", "test_shifted")}
        print(json.dumps(res, indent=1))
        (RUNS / "test.json").write_text(json.dumps(res, indent=1))


if __name__ == "__main__":
    main()
