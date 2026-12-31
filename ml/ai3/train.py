"""AI-3 파인튜닝: U-Net+ResNet-18(메인) / LR-ASPP MobileNetV3(기준선).

  python train.py data                               # 합성 데이터 캐시
  python train.py fit --model unet --steps 3000      # 학습 → runs/<version>/<이름>.pt
  python train.py fit --model unet --live 6          # 캐시 대신 매 스텝 새 프레임을 만들어 학습 (워커 6개)
  python train.py fit --model unet --real 0.3        # 배치의 30%를 실제 하늘로 (먼저 python real.py <맑은 하늘 폴더>)
  python train.py test runs/ai3-v2/unet.pt           # 합성 시험셋: 파이프라인 확인용이지 성능 지표가 아니다
  python train.py test-real <폴더> --ckpt runs/ai3-v2/unet.pt   # 실제 사진 + 사람 라벨: 보고용 성능

data/와 runs/는 contract.json의 version별로 나뉜다. 입력 정의가 바뀌면 version을 올려 옛 캐시와 섞이지 않게 한다.
"""
from __future__ import annotations

import argparse
import json
import time
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np

from synth import CLASSES, CONTRACT, TILE, make_frame, normalize, tiles

HERE = Path(__file__).parent
DATA, RUNS = HERE / "data" / CONTRACT["version"], HERE / "runs" / CONTRACT["version"]
OVERLAP = 32  # 추론 타일 겹침(px)
# 이름: (시드, 프레임 수, make_frame의 kind)
SPLITS = {"train": (1, 1200, "train"), "val": (2, 80, "train"), "test": (3, 150, "train"),
          "test_shifted": (4, 100, "shifted"), "test_vignette": (5, 100, "vignette")}
TESTS = [k for k in SPLITS if k.startswith("test")]
MODELS = ["unet", "lraspp"]
# HF 저장소와 고정 커밋 (라이선스는 README 참고)
UNET_WEIGHTS = ("smp-hub/resnet18.imagenet", "2342da24790e8544df7e13341baea94680e6dee1")


# ---------- 데이터 ----------

def _chunk(a):
    seed, start, n, kind = a
    p = [tiles(*make_frame(np.random.default_rng([seed, i]), kind)) for i in range(start, start + n)]
    # clip은 float16 범위 때문. 모델이 asinh로 누르므로 정보 손실은 없다시피 하다
    return start, np.concatenate([x for x, _ in p]).clip(-1e4, 1e4).astype(np.float16), np.concatenate([y for _, y in p])


def make_data(workers: int) -> None:
    DATA.mkdir(parents=True, exist_ok=True)
    with ProcessPoolExecutor(workers) as ex:
        for name, (seed, n, kind) in SPLITS.items():
            t = time.time()
            X = np.lib.format.open_memmap(DATA / f"{name}_x.npy", "w+", np.float16, (n * 4, 5, TILE, TILE))
            Y = np.lib.format.open_memmap(DATA / f"{name}_y.npy", "w+", np.uint8, (n * 4, TILE, TILE))
            for s, x, y in ex.map(_chunk, [(seed, s, min(10, n - s), kind) for s in range(0, n, 10)]):
                X[s * 4:s * 4 + len(x)], Y[s * 4:s * 4 + len(y)] = x, y
            X.flush(), Y.flush()
            print(f"{name}: {n * 4} tiles, {time.time() - t:.0f}s", flush=True)


def load(name: str):
    return np.load(DATA / f"{name}_x.npy", mmap_mode="r"), np.load(DATA / f"{name}_y.npy", mmap_mode="r")


class LiveFrames:
    """i번째 = 새 합성 프레임 하나의 타일 4장. 시드를 i로 정해서 워커가 몇 개든 겹치지 않고 재현된다."""

    def __init__(self, seed: int, frames: int):
        self.seed, self.frames = seed, frames

    def __len__(self):
        return self.frames

    def __getitem__(self, i):
        x, y = tiles(*make_frame(np.random.default_rng([1000 + self.seed, i])))  # val/test 시드(2~5)와 안 겹친다
        return x.clip(-1e4, 1e4), y


def _collate(items):
    return np.concatenate([x for x, _ in items]), np.concatenate([y for _, y in items])


def batches(a, rng):
    """학습 배치 (float32 x, uint8 y)를 a.steps번. --real 이면 그 비율만큼 실제 하늘 타일(real.py)로 바꾼다."""
    if not a.real:
        yield from synthetic(a, rng)
        return
    X, Y = load("real")
    n = min(a.batch, max(1, round(a.batch * a.real)))
    for x, y in synthetic(a, rng):
        idx = np.sort(rng.choice(len(X), n, replace=len(X) < n))
        x[:n], y[:n] = X[idx], Y[idx]
        yield x, y


def synthetic(a, rng):
    if a.live:
        from torch.utils.data import DataLoader
        assert a.batch % 4 == 0, "--live 는 프레임당 타일 4장이라 batch가 4의 배수여야 한다"
        yield from DataLoader(LiveFrames(a.seed, a.steps * a.batch // 4), batch_size=a.batch // 4,
                              num_workers=a.live, collate_fn=_collate)
        return
    X, Y = load("train")
    for _ in range(a.steps):
        idx = np.sort(rng.choice(len(X), a.batch, replace=False))
        yield X[idx].astype(np.float32), Y[idx]


# ---------- 모델 ----------

def build(name: str, pretrained: bool = True, fine: bool = True):
    import torch
    from torch import nn

    def weights():
        from huggingface_hub import hf_hub_download
        from safetensors.torch import load_file
        repo, rev = UNET_WEIGHTS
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
        net = lraspp_mobilenet_v3_large(weights="DEFAULT" if pretrained else None, weights_backbone=None,
                                        num_classes=21)  # torchvision 공식 가중치 (COCO, VOC 21클래스)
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
            if fine:  # 두 모델 다 첫 층에서 절반으로 줄여 1px 핫픽셀을 옆 칸에 찍는다 → 원래 해상도를 보는 경로
                self.fine = nn.Sequential(nn.Conv2d(5, 32, 3, padding=1), nn.ReLU(), nn.Conv2d(32, len(CLASSES), 1))
                nn.init.zeros_(self.fine[2].weight), nn.init.zeros_(self.fine[2].bias)

        def forward(self, x):
            x = x / 3  # asinh를 풀어 쓴 식: ONNX/TFLite 변환기가 asinh를 모른다
            x = torch.sign(x) * torch.log(x.abs() + torch.sqrt(x * x + 1))
            y = self.net(x)
            y = y["out"] if isinstance(y, dict) else y
            return y + self.fine(x) if fine else y

    return Seg()


def load_ckpt(path, device="cpu"):
    import torch
    c = torch.load(path, map_location="cpu", weights_only=True)
    if c.get("contract") != CONTRACT["version"]:  # 모양이 같아 그냥 읽히지만 클래스와 정규화 뜻이 다르다
        raise SystemExit(f"{path}: 입력 정의가 {c.get('contract', '옛 버전')}인 체크포인트 (지금은 {CONTRACT['version']})")
    m = build(c["args"]["model"], pretrained=False, fine="fine.0.weight" in c["state"])
    m.load_state_dict(c["state"])
    return m.to(device).eval(), c


# ---------- 평가 ----------

def score(cm: np.ndarray) -> dict:
    """cm[정답, 예측]"""
    tp, gt, pr = np.diag(cm).astype(float), cm.sum(1), cm.sum(0)
    iou = tp / np.maximum(gt + pr - tp, 1)
    out = {c: None if gt[i] == 0 else {"iou": round(float(iou[i]), 4), "recall": round(float(tp[i] / max(gt[i], 1)), 4),
               "precision": round(float(tp[i] / max(pr[i], 1)), 4)} for i, c in enumerate(CLASSES)}
    seen = [i for i in range(1, 5) if gt[i]]  # 정답에 없는 결함은 평균에서 뺀다
    out["defect_miou"] = round(float(iou[seen].mean()), 4) if seen else None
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


def predict_frame(model, x: np.ndarray, device: str, bs: int = 16) -> np.ndarray:
    """정규화된 (5,H,W) 프레임 → (H,W) 클래스. 앱도 같은 규칙을 쓴다 (model_card의 tiling).

    타일은 OVERLAP만큼 겹치고, 마지막 타일은 프레임 끝에 맞춘다(패딩 없음). 겹친 곳은 타일 가장자리
    OVERLAP/2 px을 버리고, 프레임 가장자리만 그대로 쓴다.
    """
    import torch
    h, w = x.shape[1:]
    assert min(h, w) >= TILE, f"프레임이 타일보다 작다: {h}x{w}"
    starts = [sorted({*range(0, n - TILE, TILE - OVERLAP), n - TILE}) for n in (h, w)]
    ij = [(i, j) for i in starts[0] for j in starts[1]]
    out, m = np.zeros((h, w), np.uint8), OVERLAP // 2
    for s in range(0, len(ij), bs):
        b = torch.from_numpy(np.stack([x[:, i:i + TILE, j:j + TILE] for i, j in ij[s:s + bs]])).to(device)
        with torch.no_grad(), torch.autocast(device, torch.bfloat16):
            p = model(b).argmax(1).cpu().numpy()
        for (i, j), q in zip(ij[s:s + bs], p):
            t, l = m * (i > 0), m * (j > 0)
            out[i + t:i + TILE, j + l:j + TILE] = q[t:, l:]
    return out


def evaluate_real(model, folder: Path, device: str) -> dict:
    """<이름>.npy (packed 4,H,W: 블랙 0·화이트 1) + <이름>.png (클래스 번호 0~4, 255는 채점 제외).

    <이름>.median.npy (H,W, 현재 프레임에 정렬된 세션 중앙값, 기록 없는 곳은 nan)가 있으면 5번째 채널에 쓴다.
    없으면 첫 프레임처럼 0이다.
    """
    from PIL import Image
    masks = sorted(folder.glob("*.png"))
    if not masks:
        raise SystemExit(f"{folder}: 마스크 png가 없다")
    cm, no_median = np.zeros((5, 5), np.int64), 0
    for m in masks:
        packed = np.load(m.with_suffix(".npy")).astype(np.float32)
        y = np.asarray(Image.open(m))
        if packed.shape != (4, *y.shape):
            raise SystemExit(f"{m.name}: 프레임 {packed.shape}과 마스크 {y.shape} 크기가 다르다")
        if not np.isin(y, [0, 1, 2, 3, 4, 255]).all():
            raise SystemExit(f"{m.name}: 클래스 번호는 0~4 또는 255여야 한다")
        med = m.with_suffix(".median.npy")
        no_median += not med.exists()
        diff = np.nan_to_num(packed.mean(0) - np.load(med)) if med.exists() else np.zeros(y.shape, np.float32)
        p = predict_frame(model, normalize(np.concatenate([packed, diff[None]]).astype(np.float32)), device)
        ok = y != 255
        cm += np.bincount(y[ok].astype(np.int64) * 5 + p[ok], minlength=25).reshape(5, 5)
    return {"frames": len(masks), "without_median": no_median, **score(cm)}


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
    model = build(a.model, not a.scratch).to(dev)
    first = {id(p) for p in (model.net.encoder if a.model == "unet" else model.net.backbone).parameters()}
    groups = [{"params": [p for p in model.parameters() if id(p) in first], "lr": a.lr * a.enc_mult},
              {"params": [p for p in model.parameters() if id(p) not in first], "lr": a.lr}]
    opt = torch.optim.AdamW(groups, weight_decay=1e-2)
    sch = torch.optim.lr_scheduler.OneCycleLR(opt, [g["lr"] for g in groups], total_steps=a.steps, pct_start=.1)
    w = torch.tensor([1., 1., 4., 8., 2.], device=dev)
    best, state, t0, run = -1.0, None, time.time(), 0.0
    for step, (x, y) in enumerate(batches(a, rng), 1):
        x = torch.from_numpy(x).to(dev)
        y = torch.from_numpy(y.astype(np.int64)).to(dev)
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
                  + " ".join(f"{c}={v[c]['iou']:.3f}" for c in CLASSES[1:] if v[c]) + f" {time.time() - t0:.0f}s", flush=True)
            if v["defect_miou"] > best:
                best, bestv = v["defect_miou"], v
                state = {k: t.detach().cpu().clone() for k, t in model.state_dict().items()}
    RUNS.mkdir(parents=True, exist_ok=True)
    args = {k: v for k, v in vars(a).items() if isinstance(v, (int, float, str, bool))}
    torch.save({"state": state, "args": args, "val": bestv, "contract": CONTRACT["version"]}, RUNS / f"{a.name}.pt")
    return bestv


def main() -> None:
    p = argparse.ArgumentParser()
    s = p.add_subparsers(dest="cmd", required=True)
    d = s.add_parser("data")
    d.add_argument("--workers", type=int, default=6)
    f = s.add_parser("fit")
    f.add_argument("--model", choices=MODELS, required=True)
    f.add_argument("--name")
    f.add_argument("--steps", type=int, default=3000)
    f.add_argument("--batch", type=int, default=16)
    f.add_argument("--lr", type=float, default=1e-3)
    f.add_argument("--enc-mult", type=float, default=0.3, help="사전학습 인코더 학습률 배수")
    f.add_argument("--loss", choices=["ce_dice", "focal_dice"], default="ce_dice")
    f.add_argument("--eval-every", type=int, default=500)
    f.add_argument("--seed", type=int, default=0)
    f.add_argument("--scratch", action="store_true", help="사전학습 가중치 없이 (사전학습 효과 확인용)")
    f.add_argument("--live", type=int, default=0, metavar="워커수", help="캐시 대신 매 스텝 새로 합성")
    f.add_argument("--real", type=float, default=0, metavar="비율", help="배치에서 실제 하늘 타일의 비율. 먼저 real.py를 돌린다")
    f.add_argument("--device")
    t = s.add_parser("test")
    t.add_argument("ckpt", nargs="+")
    t.add_argument("--device")
    t = s.add_parser("test-real")
    t.add_argument("folder", type=Path)
    t.add_argument("--ckpt", required=True)
    t.add_argument("--device")
    a = p.parse_args()
    if a.cmd == "data":
        make_data(a.workers)
    elif a.cmd == "fit":
        if not 0 <= a.real <= 1:
            p.error("--real 은 0~1")
        a.name = a.name or a.model
        fit(a)
    else:
        import torch
        dev = a.device or ("xpu" if torch.xpu.is_available() else "cuda" if torch.cuda.is_available() else "cpu")
        if a.cmd == "test-real":
            print(json.dumps(evaluate_real(load_ckpt(a.ckpt, dev)[0], a.folder, dev), indent=1))
            return
        res = {}
        for c in a.ckpt:
            m, _ = load_ckpt(c, dev)
            res[Path(c).stem] = {sp: evaluate(m, sp, dev) for sp in TESTS}
        print(json.dumps(res, indent=1))
        (RUNS / "test.json").write_text(json.dumps(res, indent=1))


if __name__ == "__main__":
    main()
