# 혁 프로젝트 작업 안내

- 새 환경에서는 [HANDOFF.md](HANDOFF.md)를 먼저 읽고, [README.md](README.md)의 장비 없는 실행부터 확인한다.
- Android 음성·좌표는 `android/src/kr/touchrobot/lab/`, Flask·SQLite·로봇 제어는 `mac/`, UNO와 ESP32-C3는 `firmware/`에 있다.
- 화상 좌표(px), 기계 좌표(mm), 경로 예측, 휴대폰에서 관측한 실제 입력을 구분한다. 기계 좌표를 바꿀 때는 기존 장비의 리미트와 시연 보정값을 확인한다.
- 실물 이동이나 펌웨어 업로드가 필요한 작업에서는 현장의 전원과 이동 경로를 확인하고, 연결 전용 모드와 모의 시험부터 진행한다.
- `uno-backup/tappin-runtime/`의 연결 코드, 로컬 DB, 로그와 휴대폰 주소는 로컬에 둔다. 시연 장비의 기존 보정값은 `uno-backup/tappin-color-reference.json`에 있다.
