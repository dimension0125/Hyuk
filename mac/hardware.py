"""Session-local CoreXY positioning for the Hyuk demonstration."""

from contextlib import ExitStack, suppress
from math import hypot, isfinite
import re
from threading import Lock
import time

from . import corexy_control as control


class Robot:
    def __init__(self, uno_port, pen_port):
        self.ports = (uno_port, pen_port)
        self.connections = None
        self.lock = Lock()
        self.home = None
        self.targets = {}

    def disconnect(self):
        if self.connections:
            self.connections.close()
            self.connections = None
        self.home = None
        self.targets.clear()

    def connect(self):
        if not self.connections:
            with ExitStack() as stack:
                self.uno, self.pen = [stack.enter_context(control.connect(p)) for p in self.ports]
                time.sleep(2)
                self.connections = stack.pop_all()

    def report(self):
        return control.grbl_status(self.uno)

    def position(self):
        report = self.report()
        match = re.search(r"\|MPos:([^|>]+)", report)
        if not report.startswith("<Idle|") or "|Pn:" in report or not match:
            raise control.ControllerError(report)
        return tuple(map(float, match[1].split(",")[:2]))

    def require_home(self):
        if self.home is None:
            raise ValueError("먼저 원점 복귀가 필요해.")

    def wait(self, states, seconds):
        deadline = time.monotonic() + seconds
        while time.monotonic() < deadline:
            report = self.report()
            if report.startswith("<Idle|"):
                return
            if not report.startswith(states):
                raise control.ControllerError(report)
            time.sleep(0.21)
        raise control.ControllerError("이동 완료 시간 초과")

    def home_machine(self):
        if not self.lock.acquire(blocking=False):
            raise ValueError("장치가 작업 중이야.")
        try:
            self.connect()
            report = self.report()
            if not report.startswith(("<Idle|", "<Alarm|")) or "|Pn:" in report:
                raise ValueError("원점 복귀를 시작할 수 없어. " + report)
            if not control.pen_status(self.pen).endswith("| READY"):
                raise ValueError("펜 UP·DOWN 보정이 필요해.")
            control.pen_command(self.pen, "UP")
            self.uno.send("$H\n")
            self.uno.read_until(lambda line: line == "ok", 180)
            home = self.position()
            if self.home != home:
                self.targets.clear()
            self.home = home
            return {"home": home}
        except (OSError, control.ControllerError):
            self.abort()
            raise
        finally:
            self.lock.release()

    def admin(self, payload, colors):
        if payload.get("action") == "home":
            return self.home_machine()
        with self.lock:
            try:
                self.connect()
                action = payload.get("action")
                if action == "status":
                    return {"uno": self.report(), "pen": control.pen_status(self.pen),
                            "home": self.home, "targets": self.targets.copy()}
                self.require_home()
                if action == "jog":
                    axis, distance = payload["axis"], float(payload["mm"])
                    if axis not in ("X", "Y") or not isfinite(distance) or not 0.1 <= abs(distance) <= 5:
                        raise ValueError("X·Y 축에서 0.1~5mm씩만 조정할 수 있어.")
                    before = self.position()
                    i = ("X", "Y").index(axis)
                    if not self.home[i] - 0.01 <= before[i] + distance <= 0:
                        raise ValueError("원점 쪽 또는 기계 좌표 범위를 벗어나.")
                    control.pen_command(self.pen, "UP")
                    control.grbl_command(self.uno, f"$J=G91 G21 {axis}{distance:.3f} F60")
                    self.wait(("<Jog|",), 12)
                    return {"position": self.position()}
                target = payload.get("target")
                if target not in colors:
                    raise ValueError("색을 지정해 줘.")
                if action == "save":
                    self.targets[target] = self.position()
                    return {"target": target, "position": self.targets[target]}
                raise ValueError("지원하지 않는 명령이야.")
            except (OSError, control.ControllerError):
                self.abort()
                raise

    def abort(self):
        if self.connections:
            with suppress(OSError, control.ControllerError):
                self.uno.send("\x18")
            with suppress(OSError, control.ControllerError):
                self.pen.send("STOP\n")
        self.disconnect()

    def tap(self, target):
        if not self.lock.acquire(blocking=False):
            raise ValueError("장치가 작업 중이야.")
        try:
            self.require_home()
            if target not in self.targets:
                raise ValueError("이 버튼의 실물 위치를 먼저 저장해야 해.")
            x, y = self.targets[target]
            self.position()
            control.pen_command(self.pen, "UP")
            control.grbl_command(self.uno, "G21 G90 G94")
            control.grbl_command(self.uno, f"G53 G1 X{x:.3f} Y{y:.3f} F120")
            self.wait(("<Run|",), 180)
            if hypot(*(actual - expected for actual, expected in zip(self.position(), (x, y)))) > 0.08:
                raise control.ControllerError("요청한 좌표에 도착하지 않았어.")
            print(f"{target}: XY 도착", flush=True)
            control.pen_command(self.pen, "TAP")
            print(f"{target}: ESP32 펜 상승 응답", flush=True)
        except (OSError, control.ControllerError):
            self.abort()
            raise
        finally:
            self.lock.release()
