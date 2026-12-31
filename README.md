# 스마트폰 천체 촬영 플랫폼 v2 — 데이터 파이프라인 + 앱

`스마트폰 천체 촬영 플랫폼 v2 — 아키텍처 설계와 개발 계획.docx` 의 3·4절을 그대로 구현한 것.
마운트·카메라·ASTAP 없이 전체 흐름이 돈다(ADR-003). 실기가 붙으면 Port 구현만 바꾼다.

```
app/      Android 앱 — 상태 머신, 캡처 루프, 보정, AI-3/AI-1 자리, 업로드 큐
server/   Spring Boot 4.2 API + PostgreSQL (세션·프레임·작업 큐·결과·모델 버전)
worker/   Python 합성 워커 — 핫픽셀 제거 + 별 정렬 + 가중 합성 + Siril 기준선(평균/sigma-clip) 지표
smoke.py  파이프라인 엔드투엔드 점검 한 방
```

## 돌려보기

```bash
docker compose up -d                       # PostgreSQL 17
./gradlew :server:bootRun                  # http://localhost:8080
pip install -r worker/requirements.txt
python worker/stack_worker.py --baseline    # 작업 큐 폴링
python smoke.py                             # 전체 경로 점검 → PASS
```

앱:

```bash
./gradlew :app:installDebug
adb reverse tcp:8080 tcp:8080              # 폰에서 로컬 서버 보기
./gradlew :app:testDebugUnitTest           # 하드웨어 없이 캡처 루프 전체 검증 (19개)
```

`local.properties` 의 `sdk.dir` 는 이 PC 기준으로 적혀 있다.

## 서버 API (문서 3.6)

| 메서드 | 경로 | 비고 |
|---|---|---|
| POST | `/sessions` | 같은 id 재전송 허용 |
| PUT | `/sessions/{id}/frames/{n}` | `X-SHA256` 헤더, 멱등(같은 바이트면 `duplicate:true`) |
| PUT | `/sessions/{id}/frames/{n}/weightmap` | AI-3 가중치 맵(float32 npy) |
| GET | `/sessions/{id}/frames` `…/{n}` `…/{n}/weightmap` | 워커가 읽는 쪽 |
| PUT/GET | `/sessions/{id}/log` | JSONL 이어붙이기 |
| POST | `/sessions/{id}/stack` | 작업 등록(대기/실행 중이면 중복 등록 안 함) |
| GET | `/sessions/{id}/result` `…/result/file` | 지표 + 합성 PNG |
| POST | `/jobs/claim` `/jobs/{id}/complete` `/jobs/{id}/fail` | 워커용. `FOR UPDATE SKIP LOCKED` (ADR-007) |
| POST/GET | `/models` `/models/{name}/latest` | AI-1 가중치·AI-3 모델 + model_card 배포 |

워커는 DB에 직접 붙지 않는다. SQL은 서버 한 곳에만 있다.
원본은 `GOTO_STORAGE`(기본 `./data`) 아래 파일, DB에는 경로와 해시만.

## 앱 구조

의존 방향은 `MainActivity/CaptureService → core.session → Port`. 세션 로직은 BLE인지 시뮬레이터인지 모른다.

| 위치 | 내용 | 문서 |
|---|---|---|
| `core/Ports.kt` | MountPort, CameraPort, SolverPort, SessionClock | 3.2 |
| `core/session/SessionMachine.kt` | 상태 머신 9개 + 캡처 루프 | 3.3, 3.4 |
| `core/session/CorrectionPolicy.kt` | PI + 선형 드리프트 + AI-1, 한 번 상한 60″ | 3.4, 3.5 |
| `core/vision/StarDetector.kt` | 별 검출·중심점, 기준 프레임 대비 Δx·Δy | ADR-002 |
| `core/ai/Ai.kt` | AI-3 분할, AI-1 오차 모델, AI-2 힌트 반경 | 4절 |
| `core/ai/ModelInput.kt` `core/vision/Bayer.kt` | AI-3 입력: RGGB 패킹, 세션 중앙값 차이, 정규화 (`ml/ai3/contract.json`과 같은 정의) | 4절 |
| `core/data/SessionLogger.kt` | JSONL, 단조 시계 + UTC | 3.7, ADR-008 |
| `core/data/UploadWorker.kt` | WorkManager 업로드 큐 + 결과 알림 | 3.1, US-4 |
| `core/sim/Simulators.kt` | SimMount(드리프트 + 주기 오차), FakeCamera(구름·궤적), FakeSolver | 품질속성 2 |
| `planner/Catalog.kt` | 고도 20° 이상 대상, 오프라인 즉시 | US-1 |

캡처 루프 한 프레임: 10초 노출 → 별 중심 비교 → (3장마다) ASTAP → 보정량 합산 → `correct` → 다음 노출.
AI-3 추론은 다음 노출과 병렬로 돌고, 끝나면 로그에 `artifact` 이벤트와 가중치 맵을 남긴다.
절대 보정(ASTAP)을 보낸 직후에는 다음 프레임에서 기준 프레임을 다시 잡는다 — 안 그러면 PI가 직전 절대 보정을 되돌린다.

## 지금 가짜인 것 (실기 전환 지점)

| 자리 | 지금 | 바꿀 것 |
|---|---|---|
| `MountPort` | `SimMount` | `BtOnStepMount` — LX200 `:Sr/:Sd/:MS/:Mg…#` (3.5) |
| `CameraPort` | `FakeCamera` (별·구름·궤적 합성) | `Camera2Raw` — 10초 RAW_SENSOR DNG. `packed = image.packRggb()`, `pixels = packed.mean()` 이라 px 단위가 센서의 1/2 해상도다: `arcsecPerPx`는 2배 |
| `SolverPort` | `FakeSolver` | `AstapSolver` — 폰 ASTAP + 경량 카탈로그 |
| `ArtifactSegmenter` | 타일 중앙값 + MAD (구름만 잡음) | LiteRT 모델 (`ml/ai3`). 입력은 `ModelInput.build()`, `EXPECTED` model_card 검사 통과해야 적용 |
| `MountErrorModel` | 가중치 0 → 예측 0, PI+드리프트로만 동작 | 서버 학습 결과 `/models/ai1/latest` 로 내려받기 |
| 합성 워커 프레임 | npy(시뮬레이터) / Bayer DNG. 채널 분리 → 핫픽셀 제거 → 별 정렬(로그의 dx·dy는 solve마다 기준이 바뀌어 안 쓴다) → 가중 평균 | 실측 DNG + 캘리브레이션 프레임 |
| 정렬 | 워커가 별을 직접 찾아 이동·회전·배율까지 서브픽셀로 맞춤. 안 맞는 프레임(`skipped_frames`)과 촬영 중 초점이 움직인 프레임(`lens_moved_frames`)은 빼고 지표에 기록 | 다크 프레임으로 핫픽셀 지도 |

`CaptureService.onStartCommand` 의 세 줄이 전부 교체 지점이다.

## 검증

- `./gradlew :app:testDebugUnitTest` — 19개. 3분 세션 완주(후반 늘어짐 2px 이하), 프레임 18개·가중치 18개,
  로그 이벤트 수와 형식, 구름 프레임만 가중치 깎임, 사용자 중단, 같은 오류 3회 중단, 보정 상한·적분 리셋,
  고도 계산(천정 90°·항성시), AI-1 가중치 길이 검사, npy 레이아웃.
- `python smoke.py` — 업로드 멱등, 해시 불일치 400, 작업 중복 등록 방지, SKIP LOCKED 이중 claim 방지,
  가중 합성이 평균·sigma-clip보다 높은 SNR, 결과 PNG.

## 아직 안 한 것

- 실기 Port 구현(위 표) — 하드웨어·ASTAP 확인 뒤 (M1~M2)
- AI-1 재학습 작업: 지금은 `/models` 등록·배포만 있고 세션 로그 → 학습 스크립트는 없음 (C 담당, M3)
- Siril `siril-cli` 실제 호출: 같은 입력으로 평균·sigma-clip을 numpy로 계산해 기준선만 제시 (3.6 실험 모드)
- 인증: 서버가 열려 있다. 외부에 올릴 때 토큰 추가.
- 프레임별 아티팩트 맵 오버레이(US-6): 세션 화면은 비율만 표시, 맵 시각화 없음
