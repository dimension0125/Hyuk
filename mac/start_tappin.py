"""Start or reconnect the TapPin demonstration on this Mac."""

import argparse
import fcntl
from ipaddress import IPv4Address
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import Request

from .pairing import KEY_FILE, pairing_key
from .screen_target import prepare_ocr
from .touch_monitor import BACKUP, TOUCH_LOG
from .voice_bridge import CONTROL, calibrated_state, control, opener

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = BACKUP / "tappin-runtime"
FLASK_PYTHON = ROOT / ".venv" / "bin" / "python"
PROFILE = BACKUP / "tappin-color-reference.json"
PHONE_SETTINGS = RUNTIME / "phone-addresses.json"
VOICE_PORT = 8768
MONITOR_PORT = 8770


def status(url, *, controller=False):
    request = Request(url, data=b'{"action":"status"}', headers={"Content-Type": "application/json"}) if controller else Request(url)
    with opener.open(request, timeout=8) as response:
        return json.load(response)


def wifi_ip():
    for interface in ("en0", "en1"):
        result = subprocess.run(["ipconfig", "getifaddr", interface], capture_output=True, text=True)
        if result.returncode == 0 and result.stdout.strip():
            return str(IPv4Address(result.stdout.strip()))
    raise ValueError("맥 Wi-Fi IP를 찾을 수 없어. 같은 Wi-Fi에 연결하거나 --mac으로 주소를 지정해.")


def serial_port(explicit, pattern, board):
    if explicit:
        path = Path(explicit)
        if path.exists() and path.parent == Path("/dev") and path.name.startswith("cu."):
            return str(path)
        raise ValueError(f"{board} 포트가 없어. ls /dev/cu.* 로 확인해.")
    candidates = sorted(Path("/dev").glob(pattern))
    if len(candidates) == 1:
        return str(candidates[0])
    raise ValueError(f"{board} USB 포트를 한 개로 확인할 수 없어. 케이블을 확인하고 ls /dev/cu.*를 실행해.")


def listener(port, module):
    result = subprocess.run(["lsof", "-nP", "-t", f"-iTCP:{port}", "-sTCP:LISTEN"],
                            capture_output=True, text=True)
    pids = set(result.stdout.split())
    if not pids:
        return None
    if len(pids) != 1:
        raise ValueError(f"{port}번 포트에 다른 프로그램이 실행 중이야.")
    pid = int(pids.pop())
    args = subprocess.run(["ps", "-p", str(pid), "-o", "args="], check=True,
                          capture_output=True, text=True).stdout.split()
    if len(args) < 3 or not any(a == "-m" and b == module for a, b in zip(args, args[1:])):
        raise ValueError(f"{port}번 포트를 다른 프로그램이 사용 중이야.")
    return pid, args


def stop_service(service, port, module):
    if not service:
        return
    os.kill(service[0], signal.SIGTERM)
    for _ in range(30):
        if listener(port, module) is None:
            return
        time.sleep(.2)
    raise ValueError(f"{port}번 서버가 종료되지 않았어.")


def same_options(service, **options):
    if not service:
        return False
    args = service[1]
    return all(any(a == "--" + key.replace("_", "-") and b == value
                   for a, b in zip(args, args[1:])) for key, value in options.items())


def start_service(module, arguments, probe, *, controller=False):
    log = RUNTIME / f"{module.rsplit('.', 1)[-1]}.log"
    interpreter = sys.executable if controller or not FLASK_PYTHON.exists() else str(FLASK_PYTHON)
    with log.open("ab") as output:
        child = subprocess.Popen([interpreter, "-u", "-m", module, *arguments], cwd=ROOT,
                                 stdin=subprocess.DEVNULL, stdout=output,
                                 stderr=subprocess.STDOUT, start_new_session=True)
    for _ in range(35):
        try:
            return status(probe, controller=controller)
        except OSError:
            if child.poll() is not None:
                break
            time.sleep(.25)
    raise ValueError(f"서버 시작을 확인하지 못했어. 로그 {log}를 열어 봐.")


def restore_calibration(profile, park, far, *, resume_released=False):
    home = profile["machine_home"]
    position = home.copy()

    def check(contacts=""):
        state = control("status")
        report = state["uno"]
        match = re.search(r"\|Pn:([^|>]+)", report)
        pins = set(match[1]) if match else set()
        x, y = position
        if not (state["home"] == home and pins == set(contacts)
                and report.startswith(f"<Idle|MPos:{x:.3f},{y:.3f},0.000|")
                and "PWM=2000 | READY" in state["pen"]):
            raise ValueError(f"좌표 또는 스위치가 예상과 달라 중단했어. {report}")
        return state

    def jog(index, distance, before="", after=""):
        check(before)
        result = control("jog", axis="XY"[index], mm=distance)
        position[index] = round(position[index] + distance, 3)
        if result["position"] != position or set(result["switches"]) != set(after):
            raise ValueError(f"이동 후 상태가 예상과 달라 중단했어. {result}")

    def go(point):
        for index, destination in enumerate(point):
            distance = round(destination - position[index], 3)
            if abs(distance) > .05:
                jog(index, distance)

    release_x, release_y = profile["home_release_mm"]
    if resume_released:
        position[:] = [round(home[0] + release_x, 3), round(home[1] + release_y, 3)]
        check()
    else:
        print("원점 스위치를 차례로 찾는 중…", flush=True)
        if control("home", find_origin=True)["home"] != home:
            raise ValueError("원점이 보정 파일과 달라.")
        jog(1, release_y, "XY", "X")
        jog(0, release_x, "X", "")
    print("펜을 든 채 세 버튼 경로를 확인하는 중…", flush=True)
    targets = profile["targets"]
    go(park)
    control("record_corner", corner="park")
    go(targets["blue"])
    go(far)
    control("record_corner", corner="far")
    go(targets["green"])
    go(targets["red"])
    go(park)
    control("load_profile", **profile)
    final = check()
    if final["targets"] != targets or final["tap_profiles"] != profile["tap_profiles"]:
        raise ValueError("버튼 보정값을 다시 확인해 줘.")


def start_controller(uno, pen):
    return start_service("mac.server", [
        "--host", "127.0.0.1", "--port", "8767", "--uno", uno, "--pen", pen,
        "--live-client", "127.0.0.1", "--continuous-trial",
    ], CONTROL, controller=True)


def ensure_monitor(mac,phone,monitor_url):
    monitor = listener(MONITOR_PORT, "mac.touch_monitor")
    monitor_state = status(monitor_url) if same_options(monitor, mac=mac, phone=phone) else {}
    if monitor_state.get("http_stack") != "flask":
        stop_service(monitor, MONITOR_PORT, "mac.touch_monitor")
        start_service("mac.touch_monitor", ["--mac", mac, "--phone", phone], monitor_url)
    else:
        status(monitor_url)

def run(args):
    web_python = str(FLASK_PYTHON) if FLASK_PYTHON.exists() else sys.executable
    if subprocess.run([web_python, "-c", "import flask"], capture_output=True).returncode:
        raise ValueError("Flask가 필요해. python3 -m venv .venv 후 .venv/bin/python -m pip install -r requirements.txt를 실행해.")
    mac = str(args.mac) if args.mac else wifi_ip()
    saved = json.loads(PHONE_SETTINGS.read_text(encoding="utf-8")) if PHONE_SETTINGS.exists() else {}
    phone = str(IPv4Address(args.phone or saved.get(mac, "127.0.0.1")))
    voice_url = f"http://127.0.0.1:{VOICE_PORT}/status"
    pairing_file = str(KEY_FILE)
    voice_options = {"host": "0.0.0.0", "pairing_file": pairing_file}
    if args.phone:
        voice_options["phone"] = phone
    pairing_key()
    monitor_url = f"http://127.0.0.1:{MONITOR_PORT}/data"
    profile = json.loads(PROFILE.read_text(encoding="utf-8"))
    targets = profile["targets"]
    park = [min(point[i] for point in targets.values()) for i in range(2)]
    far = [max(point[i] for point in targets.values()) for i in range(2)]
    expected = (profile["machine_home"], [park, far], targets, profile["tap_profiles"], profile["home_release_mm"])

    voice = listener(VOICE_PORT, "mac.voice_bridge")
    updated_voice = same_options(voice, **voice_options) and (args.phone or "--phone" not in voice[1])
    voice_state = {}
    if voice:
        existing_host = "127.0.0.1" if "--pairing-file" in voice[1] else voice[1][voice[1].index("--host") + 1]
        try:
            voice_state = status(f"http://{existing_host}:{VOICE_PORT}/status")
        except OSError:
            pass
    updated_voice = updated_voice and voice_state.get("http_stack") == "flask"
    if args.touch_serial:
        updated_voice = updated_voice and same_options(voice, touch_serial=args.touch_serial, touch_input=args.touch_input)
    elif voice:
        updated_voice = updated_voice and "--touch-serial" not in voice[1]
    if voice_state.get("status") == "accepted":
        raise ValueError("지금 음성 명령이 실행 중이야. 정지한 뒤 다시 실행해.")

    arguments = [
        "--host", "0.0.0.0", "--local-ip", mac, "--pairing-file", pairing_file,
        "--port", str(VOICE_PORT), "--touch-log", str(TOUCH_LOG),
    ]
    if args.phone:
        arguments.extend(("--phone", phone))
    if args.touch_serial:
        arguments.extend(("--touch-serial", args.touch_serial, "--touch-input", args.touch_input))
    preview_running = voice is not None and "--connection-only" in voice[1]
    if args.connection_only:
        if not updated_voice or not preview_running or voice_state.get("status") != "recovery_required":
            prepare_ocr()
            stop_service(voice, VOICE_PORT, "mac.voice_bridge")
            start_service("mac.voice_bridge", [*arguments, "--connection-only"], voice_url)
        ensure_monitor(mac,phone,monitor_url)
        print(f"혁 연결 서버 {mac}:{VOICE_PORT} · 로봇 제어는 원점 점검 뒤 시작")
        return

    uno = serial_port(args.uno, "cu.usbserial-*", "UNO")
    pen = serial_port(args.pen, "cu.usbmodem*", "ESP32")
    if uno == pen:
        raise ValueError("UNO와 ESP32에는 서로 다른 포트를 지정해야 해.")
    controller = listener(8766, "mac.server")
    if controller:
        if not same_options(controller, uno=uno, pen=pen):
            raise ValueError("기존 제어 서버가 다른 USB 포트를 사용 중이야. 기존 서버를 닫은 후 다시 실행해.")
        try:
            state = status(CONTROL, controller=True)
        except OSError:
            # The first read of a disconnected serial handle clears it in the server.
            state = status(CONTROL, controller=True)
    else:
        state = start_controller(uno, pen)

    if not state["uno"].startswith(("<Idle|", "<Alarm|")):
        raise ValueError(f"로봇이 정지해 있는지 먼저 확인해. {state['uno']}")
    try:
        ready = calibrated_state() == expected
    except ValueError:
        ready = False
    controller_needs_update = controller is not None and not state.get("screen_tap_supported")
    if not ready or controller_needs_update:
        print("모터용 12V를 켜고 폰은 이전과 같은 자리에 고정해.", flush=True)
        answer = input("손과 케이블이 이동 경로 밖에 있고 다시 원점을 잡아도 되면 Y를 눌러 줘 [y/N] ")
        if answer.strip().lower() != "y":
            raise ValueError("원점 복구를 취소했어. 이동 명령을 보내지 않았어.")
        stop_service(voice, VOICE_PORT, "mac.voice_bridge")
        voice = None
        if controller_needs_update:
            stop_service(controller, 8766, "mac.server")
            start_controller(uno, pen)
        restore_calibration(profile, park, far)

    if not voice or not updated_voice or preview_running or voice_state.get("status") in ("failed", "recovery_required"):
        prepare_ocr()
        stop_service(voice, VOICE_PORT, "mac.voice_bridge")
        start_service("mac.voice_bridge", arguments, voice_url)

    ensure_monitor(mac,phone,monitor_url)

    if saved.get(mac) != phone:
        saved[mac] = phone
        PHONE_SETTINGS.write_text(json.dumps(saved, indent=2) + "\n", encoding="utf-8")

    print(f"혁 로봇 연결  {mac}:{VOICE_PORT} · 앱에서 최초 한 번 연결 코드 등록")
    print(f"맥 터치 모니터  http://127.0.0.1:{MONITOR_PORT}/")
    print(f"터치·명령 기록  {RUNTIME / 'tappin.sqlite3'}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mac", type=IPv4Address)
    parser.add_argument("--phone", type=IPv4Address)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--pair-code", action="store_true", help="앱에 입력할 연결 코드만 표시")
    mode.add_argument("--connection-only", action="store_true", help="장비 제어 없이 앱 연결 서버만 시작")
    parser.add_argument("--uno")
    parser.add_argument("--pen")
    parser.add_argument("--touch-serial", help="실제 터치를 기록할 USB 디버깅 기기 ID")
    parser.add_argument("--touch-input", help="해당 휴대폰의 /dev/input/eventN 터치스크린")
    args = parser.parse_args()
    if bool(args.touch_serial) != bool(args.touch_input):
        parser.error("--touch-serial과 --touch-input을 함께 지정해.")
    try:
        if args.pair_code:
            print(pairing_key())
            return
        RUNTIME.mkdir(exist_ok=True)
        with (RUNTIME / "launch.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            run(args)
    except (OSError, ValueError, KeyError, EOFError, subprocess.SubprocessError) as error:
        parser.exit(1, f"혁 연결 중단: {error}\n")
    except KeyboardInterrupt:
        parser.exit(130, "혁 시작 명령을 중단했어. 기구가 움직이는 중이라면 현장에서 12V를 꺼 줘.\n")


if __name__ == "__main__":
    main()
