# AI-3 아티팩트 분할: 학습과 변환

입력 정의(채널, 정규화, 클래스, 중앙값 프레임 수)는 `contract.json` 하나를 학습과 앱이 같이 쓴다.
앱 쪽 구현은 `core/ai/ModelInput.kt`이고, `golden.json`으로 두 구현의 숫자가 같은지 테스트한다.
정의를 바꾸면 `contract.json`의 `version`을 올리고 `python synth.py golden`으로 정답 파일을 다시 만든다.

## 실행

```bash
python synth.py                                     # 합성기 자체 점검
python preview.py                                   # 합성 예시 → out/<version>/preview.png
python train.py data                                # 합성 데이터 캐시
python train.py fit --model unet --steps 2400       # 학습. --live 6 이면 캐시 대신 매 스텝 새로 합성
python train.py test runs/ai3-v2/unet.pt            # 합성 시험셋
python convert.py <세션 폴더> <출력 폴더>              # 촬영한 DNG → test-real 형식
python train.py test-real <폴더> --ckpt runs/ai3-v2/unet.pt
python export.py onnx runs/ai3-v2/unet.pt           # 학습용 venv
python export.py tflite runs/ai3-v2/unet.onnx       # 변환용 venv
```

venv는 두 개를 쓴다.

- `ml/.venv` (학습): torch, torchvision, segmentation_models_pytorch, huggingface_hub, safetensors, pillow, onnx, rawpy
- `ml/.venv-export` (변환): onnx, onnxsim, onnx2tf, ai_edge_litert

## 점수 읽는 법

**합성 시험셋 점수는 파이프라인 동작 확인용이며 성능 지표가 아니다.** 시험 데이터도 같은 코드로 만들기 때문이다.
보고용 성능은 실제 사진 사람 라벨 50장으로 측정한다. 같은 촬영 세션이 학습과 시험에 나뉘어 들어가면 안 된다.

`test-real` 폴더 형식:

| 파일 | 내용 |
|---|---|
| `<이름>.npy` | (4, H, W) float, [R, G1, G2, B], `(DN - black) / (white - black)`. G1은 R과 같은 행의 G |
| `<이름>.png` | (H, W) 8비트 클래스 번호 0~4. 255는 채점에서 제외 |
| `<이름>.median.npy` | 선택. 현재 프레임에 정렬한 최근 5장의 픽셀별 중앙값 (H, W), 기록 없는 곳은 nan. 없으면 5번째 채널은 0 |

`.npy`와 `.median.npy`는 `convert.py`가 DNG에서 만든다. 정답 `.png`는 `preview/`의 그림을 보고 사람이 만든다.

- 세션 폴더 하나에는 같은 설정으로 이어 찍은 DNG만 넣는다. 파일 이름 순서를 촬영 순서로 본다.
- 앱의 RAW로 찍은 Bayer DNG만 된다. 삼성 Expert RAW는 이미 색을 합성한 3채널(LinearRaw)이라 거부한다.
- 채널 분리, 별 검출, 정렬은 앱의 `Bayer.kt`, `StarDetector.kt`, `MedianHistory`와 같은 식이다. 앱을 고치면 같이 고친다.

## 클래스

`ok`, `cloud`, `trail`, `hotpixel`, `blur`. `blur`는 추적 오차로 별이 늘어진 프레임의 별 픽셀이다.
별 후광과 화면 밖 불빛은 매 프레임 같은 자리라 가중 합성으로 못 없앤다. 그래서 레이블 없이 배경으로만 넣는다.

## 알려진 한계

- 이웃 차이로 재는 노이즈는 픽셀끼리 상관이 있으면(ISP 흔적) 실제보다 작게 나온다. 학습과 앱이 같은 식을 쓰므로 입력은 일치한다.
- 하늘과 구름 밝기는 도심 촬영을 가정한 값이다(밝은 하늘, 구름의 95%가 배경보다 밝음). 실측이 아니라서 실제 사진이 모이면 다시 맞춘다. 어두운 곳에서는 성능이 떨어질 수 있다.
- `make_frame(background=...)`는 실제 배경에 구름·궤적·핫픽셀만 합성한다. `blur`는 만들지 않는다.

## 사전학습 가중치

| 모델 | 출처 | 라이선스 |
|---|---|---|
| U-Net 인코더 | [smp-hub/resnet18.imagenet](https://huggingface.co/smp-hub/resnet18.imagenet) (커밋 고정) | 카드 표시는 `other`이고 조건 설명이 없다. 카드가 밝힌 원본은 torchvision `resnet18-5c106cde.pth` |
| LR-ASPP | torchvision 공식 `LRASPP_MobileNet_V3_Large_Weights.DEFAULT` | torchvision 코드는 BSD-3-Clause |

torchvision은 사전학습 가중치에 학습 데이터에서 온 별도 조건이 있을 수 있다고 안내한다. 상업적으로 쓰기 전에는 따로 확인한다.
