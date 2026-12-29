# 촬영팀 → ASTAP 데이터 규격 v1

촬영 완료 후 파일 쓰기를 닫고 같은 프레임의 결과로 AstapCapture(jpeg, optics)를 구성한다.
CaptureSolver.solve가 반환될 때까지 파일을 삭제하거나 덮어쓰지 않는다. JPEG만 지원한다.
Content URI는 호출자가 읽을 수 있는 로컬 File로 복사한다. DNG와 YUV는 변환 후 기하 정보를 갱신한다.

|필수 필드|의미 및 Camera2 출처|
|---|---|
|jpeg|앱이 읽을 수 있는 JPEG File. 실제 저장된 픽셀 폭과 높이는 BitmapFactory가 헤더에서 읽는다.|
|focalLengthMm|CaptureResult.LENS_FOCAL_LENGTH, 실제 초점거리 mm. 35mm 환산값 사용 금지.|
|sensorWidthMm, sensorHeightMm|CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, 물리 센서의 폭과 높이 mm.|
|cropWidthFraction, cropHeightFraction|각 센서 축에 남은 유효 비율 (0,1]. 출력 종횡비 적용 전 값. 전체 영역이 확인된 경우만 1.0.|
|axesSwapped|센서 축 대비 저장 픽셀 축이 90/270도 회전했으면 true. 0/180도면 false. EXIF 표시 회전만 있다면 false.|

모든 광학 필드는 CaptureOptics에 전달한다. mm 값은 유한 양수다. 누락은 null로 전달하면 검증에서 거절한다.
ISO, 노출시간, GPS, 기종명은 계산에 필요하지 않다. 프레임 연결에는 Image.timestamp와 SENSOR_TIMESTAMP의 시간 기준을 확인한다.

## Camera2 매핑 시 주의점

- 논리 카메라는 LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID와 물리 카메라 결과를 확인해 같은 렌즈의 초점거리와 센서 크기를 짝짓는다.
- 단일 센서, 1배 줌, 보정 없는 동일 좌표계라면 SCALER_CROP_REGION의 폭과 높이를 각각 SENSOR_INFO_PIXEL_ARRAY_SIZE의 대응 치수로 나눈다. 활성 영역만 이용할 때도 물리 크기의 기준을 일치시킨다.
- CONTROL_ZOOM_RATIO, 왜곡 보정, 전자식 손떨림 보정, 리사이즈 후 추가 크롭은 단일 키로 최종 비율을 보장하지 않는다. 실제 출력에 반영된 크롭을 한 번만 계상한다. 동일 렌즈의 순수 디지털 줌이 crop에 포함되지 않았을 때만 추가로 줌 배율로 나눈다. 광학 전환이나 좌표계가 불명확하면 추측하지 않는다.
- JPEG_ORIENTATION은 요청 정보다. 실제 픽셀 회전과 EXIF만 변경한 경우를 구분하고 정사각형처럼 모호하면 변환 기록을 전달한다.

## 계산과 반환

직선 투영, 정사각 픽셀, 중앙 종횡비 크롭을 가정한다. 센서 mm에 축별 유효 비율을 곱하고 axesSwapped이면 폭과 높이를 교환한다.
유효 높이 = min(높이, 폭 × JPEG 높이 / JPEG 폭). 수직 FOV = 2 × atan(유효 높이 / (2 × 초점거리))를 도로 변환한다.
어안 렌즈나 강한 왜곡은 별도 교정이 필요하다.

서비스 호출자가 catalogDir, radiusDeg(0~180), timeoutMillis(양수)를 별도 지정한다.
20도 초과 W08, 6도 초과 20도 이하 G05, 0.5~6도 D50, 0.5도 미만 D80을 선택한다.
중간 범위 D50은 프로젝트 기본 정책이다. 카탈로그 설치는 호출자 책임이며 디버그에는 W08만 있다.
현재 설치 검사는 읽을 수 있는 해당 접두사의 .001 파일 존재만 확인한다. 다중 타일 전체 무결성은 별도 확인한다.

잘못된 입력은 IllegalArgumentException, 카탈로그나 실행 파일 부재는 IllegalStateException, 프로세스 시작 등 입출력 실패는 IOException으로 처리한다.
CaptureSolution의 fovDeg, catalog, run을 확인한다. run.solved가 참일 때만 fields의 CRVAL1(적경 도), CRVAL2(적위 도)를 읽고 유한성과 범위를 검증한다.
실패 시 timedOut, exitCode, stdout, stderr를 확인한다.

## 검증 범위

AstapSmoke는 기존 test.jpg와 합성 광학 정보로 실행한다. 실제 촬영 메타데이터 기반 정확도는 미검증이다.
실기기 인수 시 동일 별밭을 가로/세로, 출력 비율, 줌, 렌즈별로 촬영해 기준 WCS와 중심 좌표 및 시야각을 비교한다.

참고 [CameraCharacteristics](https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics), [CaptureResult](https://developer.android.com/reference/android/hardware/camera2/CaptureResult), [ASTAP](https://www.hnsky.org/astap.htm)