"""합성 프레임 | 중앙값 차이 채널 | 정답 레이블 미리보기 → out/<version>/preview.png"""
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFont

from synth import BLUR, CLASSES, CONTRACT, SIZE, make_frame

COL = np.array([[25, 25, 30], [70, 130, 255], [255, 60, 60], [255, 240, 0], [255, 150, 40]], np.uint8)
KO = ["정상", "구름", "궤적", "핫픽셀", "트레일링"]


def stretch(a):
    return (np.arcsinh(np.clip(a + 2, 0, 60)) / np.arcsinh(60) * 255).astype(np.uint8)


# 시험셋 시드(3)에서 결함별로 잘 보이는 프레임을 고른다
frames = [make_frame(np.random.default_rng([3, i])) for i in range(40)]
frac = np.array([np.bincount(y.ravel(), minlength=5) / y.size for _, y in frames])
has_diff = np.array([np.ptp(x[4]) > 0 for x, _ in frames])
clean = (frac[:, 1] < .01) & (frac[:, 4] < .01) & has_diff
picks = [("궤적", np.argmax(frac[:, 2] * clean)),
         ("구름", np.argmin(np.abs(frac[:, 1] - .45) + (frac[:, 2] > 0) + ~has_diff)),
         ("트레일링", np.argmax(frac[:, BLUR] * (frac[:, 1] < .01) * has_diff)),
         ("여러 결함", np.argmax(np.minimum(frac[:, 1], .4) * frac[:, 2] * frac[:, 4] * has_diff))]



def load_font(size):
    for name in ("malgun.ttf", "AppleSDGothicNeo.ttc", "NanumGothic.ttf", "NotoSansCJK-Regular.ttc"):
        try:
            return ImageFont.truetype(name, size)
        except OSError:
            pass
    return ImageFont.load_default(size)  # 한글은 네모로 나올 수 있지만 그림은 나온다


font = load_font(22)
P, H = 10, 44
img = Image.new("RGB", (3 * (SIZE + P) + P, H * 2 + len(picks) * (SIZE + P + H)), (12, 12, 15))
d = ImageDraw.Draw(img)
for k, c in enumerate(KO):
    d.rectangle([P + k * 170, 12, P + 22 + k * 170, 34], fill=tuple(COL[k].tolist()), outline="white")
    d.text((P + 30 + k * 170, 8), c, font=font, fill="white")
for r, (name, i) in enumerate(picks):
    x, y = frames[i]
    top = H + r * (SIZE + P + H)
    lab = y.copy()
    for yy, xx in np.argwhere(y == CLASSES.index("hotpixel")):  # 1픽셀이라 안 보여서 미리보기에서만 키움
        lab[max(0, yy - 1):yy + 2, max(0, xx - 1):xx + 2] = 3
    rgb = np.stack([stretch(x[0]), stretch((x[1] + x[2]) / 2), stretch(x[3])], -1)
    for c, (t, a) in enumerate([(f"{name}: 합성 사진 (RGB)", rgb),
                                ("세션 중앙값과의 차이", np.repeat(stretch(x[4])[..., None], 3, 2)),
                                ("정답 레이블 (핫픽셀은 3배 확대)", COL[lab])]):
        px = P + c * (SIZE + P)
        d.text((px, top + 6), t, font=font, fill="white")
        img.paste(Image.fromarray(a), (px, top + H))
    print(name, int(i), frac[i].round(4))
out = Path(__file__).parent / "out" / CONTRACT["version"] / "preview.png"
out.parent.mkdir(parents=True, exist_ok=True)
img.save(out)
