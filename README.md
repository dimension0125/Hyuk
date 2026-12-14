# 혁 · CoreXY 터치 로봇

안드로이드에서 “혁아, 파란 버튼 눌러 줘”라고 말하면 맥을 거쳐 CoreXY 로봇이 휴대폰 화면을 누른다. 맥의 터치 모니터에서 목표와 실제 입력을 비교할 수 있다.

- [새 맥과 Codex 인계 문서](HANDOFF.md)
- [안드로이드 앱 설치 및 빌드](android/README.md) · [혁 1.7.1 APK](android/build/touch-robot-lab.apk)
- [UNO 펌웨어](firmware/uno-contact-homing/README.md) · [최종 보강 부품 STL](hardware/print/README.md)

장비 없이 시작하려면 저장소 루트에서 실행한다.

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements.txt
.venv/bin/python -m mac.start_tappin --connection-only
```

맥에서 [터치 모니터](http://127.0.0.1:8770/)를 연다. 샘플 명령을 터미널에서 모의 실행할 때는 `python3 demo.py --command "빨간색 버튼 눌러 줘"`를 사용한다.
