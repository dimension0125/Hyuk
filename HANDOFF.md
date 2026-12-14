# 혁 프로젝트 인계

혁은 Android 음성 명령을 받아 CoreXY 로봇으로 휴대폰을 누르는 프로젝트다. 폰이 인식한 명령은 같은 Wi-Fi의 맥으로 전달된다. 맥은 UNO가 X·Y를 이동하도록 하고 ESP32-C3가 펜을 내려 실제 화면을 터치하게 한다.

## 친구 맥에서 시작

저장소 루트에서 실행한다.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -m mac.start_tappin --connection-only
```

1. 맥에서 [터치 모니터](http://127.0.0.1:8770/)를 연다. `--connection-only`에서는 USB 보드 없이 앱 연결과 캡처 인식을 확인할 수 있다. 캡처 OCR을 빌드하려면 macOS의 Xcode Command Line Tools가 필요하다.
2. [혁 1.7.1 APK](android/build/touch-robot-lab.apk)를 설치한다. 같은 Wi-Fi에서 앱의 **로봇 연결**에 `.venv/bin/python -m mac.start_tappin --pair-code`로 표시되는 코드를 입력한다. 자동 탐색이 안 되면 시작 명령이 출력한 `맥 IPv4:8768`을 수동으로 넣는다. 기기 간 통신이 차단된 Wi-Fi에서는 같은 핫스팟을 쓴다. 맥을 바꾸면 새 맥에서 만든 연결 코드로 등록한다.
3. 실물 시연이 필요하면 UNO와 ESP32-C3를 각각 USB로 연결하고 Arduino IDE 시리얼 모니터를 닫는다. `ls /dev/cu.*`로 찾는다. 자동 탐색은 각각 `/dev/cu.usbserial-*`와 `/dev/cu.usbmodem*`을 사용한다. 필요하면 시작 명령에 `--uno <포트> --pen <포트>`를 지정한다.
4. 휴대폰을 기존 보정 위치에 고정하고 `.venv/bin/python -m mac.start_tappin`을 실행한다. 처음 연결하거나 원점을 잃었으면 복구를 묻는다. 펜이 들려 있고 손과 케이블이 경로 밖에 있고 12V 모터 전원이 켜진 상태에서 진행한다. 복구 중 원점 탐색, 접점 이탈, 펜을 올린 상태의 이동 영역 확인을 거쳐 저장 좌표를 복구한다.
5. 실험 화면에서 음성을 켜고 “혁아”, 이어 “파란 버튼 눌러 줘” 또는 “원점 복귀”라고 말한다. 모니터에서 명령, 예상 이동 경로와 실제 접점을 확인한다. 펜 사이클 완료는 펜 동작 응답이고, 화면 터치 성공은 휴대폰의 실제 입력 로그로 확인한다.

APK는 `bash android/build.sh`로 재빌드한다. JDK 17 이상, Android SDK Platform 36, Build-Tools 36.0.0이 필요하다. 다른 키로 서명한 APK로 바꾸기 전 앱 기록을 CSV로 저장한다. 기존 개발 키, 연결 코드, 폰 주소, 로컬 DB와 로그는 Git에 포함하지 않는다.

## 코드와 데이터의 위치

| 구성 | 시작 파일 |
| --- | --- |
| Java Android 앱, 음성·버튼·페어링 | `android/src/kr/touchrobot/lab/`의 `LabActivity`, `VoiceInput`, `VoiceCommand`, `RobotLink`, `TouchBoard` |
| 다른 앱 화면 공유·음성 인식 | `ScreenVoiceService.java` (MediaProjection, 명령 시 캡처 암호화) |
| 맥 시작 및 복구 절차 | `mac/start_tappin.py` |
| Flask 앱 연결 API와 작업 처리 | `mac/voice_bridge.py` (8768), `mac/pairing.py` |
| 실물 제어와 좌표·리미트 검증 | `mac/server.py` (로컬 제어 8766), `mac/hardware.py`, `mac/corexy_control.py` |
| Flask 터치 모니터 및 예상 경로 | `mac/touch_monitor.py`·`touch_monitor.html` (8770), `mac/twin.py` |
| SQLite, 화면 인식, 보정 | `mac/storage.py`, `mac/screen_target.py`·`screen_ocr.swift` (macOS Vision), `mac/touch_calibration.py`, `mac/touch_sensor.py` |
| 펌웨어와 기구 | [UNO V11과 이전 버전](firmware/uno-contact-homing/README.md), [ESP32-C3 펜 제어](firmware/CoreXY_Pen_Control/), [최종 보강 STL 4개](hardware/print/README.md) |

명령은 `POST /tap`, `/home`, `/screen-command`로 들어온다. 앱은 `/layout`과 `/touch`로 배치와 실제 접점을 보낸다. `trial_id`로 터치 기록을 연결한다. 명령·배치·터치 데이터는 `uno-backup/tappin-runtime/tappin.sqlite3`에 저장되고, 오래된 JSONL은 최초 실행 때 한 번 가져온다. 최근 캡처는 맥의 메모리에만 둔다. 제품명은 **혁**이고, 호환성이 필요한 코드와 DNS-SD 서비스 이름에는 기존 `tappin`이 남아 있다.

## 시연 보정과 문제 해결

- 2026-12-14 기록에 파랑·빨강·초록 세 대상의 실제 터치 성공이 남아 있다. 시연용 UNO는 `COREXY-SPEED-V11`, ESP32-C3의 SG90 제어 핀은 GPIO7이다.
- [시연 보정 파일](uno-backup/tappin-color-reference.json)의 단위는 mm다. 기존 기계 좌표의 원점은 `[-200, -200]`이고, 이탈량은 X 4mm와 Y 5.6mm다. 파랑 `[-96, -132.4]`, 빨강 `[-142, -125.4]`, 초록 `[-117, -111.4]`이며 세 색 모두 1570µs와 700ms를 사용한다. 파일의 V9 표기는 보정값을 얻은 버전이다. 현재 V11에서 같은 기구와 거치 상태로 사용했다.
- X·Y의 5 steps/mm는 이 장비의 점퍼·배선 조건에 맞춘 값이다. 이전 설정에서 5mm 명령에 과이동이 있었으므로 드라이버나 점퍼, 속도, 이동 한도를 바꾸면 눈금으로 짧은 이동부터 확인한다. 다른 폰, 거치 위치, 화면 방향·배치에는 예전 좌표를 그대로 쓰지 않는다.
- **연결 끊김**은 두 USB 포트, 같은 Wi-Fi, 앱 연결 코드 순으로 확인한다. **로봇 점검 필요**는 먼저 `http://127.0.0.1:8768/status`와 `uno-backup/tappin-runtime/`의 로그로 구분한다. `ALARM:9` 또는 X/Y 접점 불일치가 반복되면 모터용 12V를 끈 상태에서 레버와 배선, 눌림·풀림 신호를 점검한다. 접점 경보를 우회하거나 좌표를 임의로 덮어쓰면 안 된다.
- 같은 실험 배치에서 실제 터치를 충분히 모으면 맥이 다음 탭을 최대 1mm 보정한다. 서버를 재시작하거나 앱에서 **보정 초기화**를 누르면 보정이 초기화된다. 모니터의 움직이는 점은 예상 경로, 실제 표시는 Android 또는 USB에서 관측한 터치다.

## 다음에 개발할 부분

1. **다른 앱 실물 검증.** 앱의 **다른 앱 → 인식만 확인**에서 전체 화면 공유 후 “혁아, 저장 눌러 줘”처럼 화면에 보이는 텍스트를 말한다. 화면 캡처, OCR, 좌표 계산 경로가 있다. 실물 모드는 동일한 거치 상태에서 각 색의 유효한 터치 표본을 최소 세 개씩 모은 뒤 사용한다. 보정 삼각형과 기계 이동 범위 안에서만 탭을 허용한다. 다른 앱에서 이동·접점 기록·오차 보정까지 이어지는 실물 통합 시험이 남았다.
2. **다른 앱 실제 접점.** 대상 안드로이드 기기에서 USB 디버깅을 허용한 뒤 `adb devices`, `adb -s <ID> shell getevent -lp`로 터치 입력 장치(`ABS_MT_POSITION_X/Y`가 있는 `/dev/input/eventN`)를 찾는다. 시작 명령에 `--touch-serial <ID> --touch-input /dev/input/eventN`을 함께 준다. 실험 앱에서 세 색의 USB 접점과 앱 접점을 일치시켜야 사용 가능하다. 외부 앱에서 같은 목표의 일관된 오차 세 건으로 최대 1mm를 보정하도록 구현돼 있다. 기기별 USB 입력 권한과 실물 동작은 확인할 부분이다.
3. **이름 없는 아이콘과 중복 후보.** 현재는 화면에서 유일하게 일치하는 글자에만 탭을 허용한다. “돋보기”, “오른쪽 위 톱니바퀴”를 지원하려면 아이콘 후보 탐지와 위치 표현을 추가하고, 모호한 후보는 모니터에서 확인하도록 한다. 실제 이동 전에 캡처→후보→예상 좌표만 연결해 시험한다.

개발할 때 먼저 `python3 -m compileall -q mac`, `git diff --check`, `bash android/build.sh`를 확인한다. 새 동작은 연결 전용 모드와 가상 좌표로 확인한 뒤 실물에서 한 단계씩 검증한다.
