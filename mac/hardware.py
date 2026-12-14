"""Session-local CoreXY positioning for the Hyuk demonstration."""

from contextlib import ExitStack, suppress
from math import hypot, isfinite
import re
from threading import Lock
import time

from . import corexy_control as control


def report_pins(report):
    match = re.search(r"\|Pn:([^|>]+)", report)
    return frozenset(match[1]) if match else frozenset()


class Robot:
    def __init__(self, uno_port, pen_port, *, held_y_home=False, positioning_trial=False,
                 continuous_trial=False):
        self.ports = (uno_port, pen_port)
        self.continuous_trial = continuous_trial
        self.positioning_trial = positioning_trial or continuous_trial
        self.held_y_home = held_y_home or self.positioning_trial
        self.jog_limit = 120 if continuous_trial else (10 if positioning_trial else 5)
        self.connections = None
        self.lock = Lock()
        self.home = None
        self.firmware_marker = None
        self.targets = {}
        self.tap_profiles = {}
        self.demo_departure = None
        self.travel_box = None

    def disconnect(self):
        if self.connections:
            self.connections.close()
            self.connections = None
        self.home = None
        self.firmware_marker = None
        self.targets.clear()
        self.tap_profiles.clear()
        self.demo_departure = None
        self.travel_box = None

    def connect(self):
        if not self.connections:
            with ExitStack() as stack:
                self.uno, self.pen = [stack.enter_context(control.connect(p)) for p in self.ports]
                time.sleep(2)
                self.connections = stack.pop_all()

    def report(self):
        return control.grbl_status(self.uno)

    def position(self, *, expected_pins=frozenset(), report=None):
        if report is None:
            report = self.report()
        match = re.search(r"\|MPos:([^|>]+)", report)
        if not report.startswith("<Idle|") or report_pins(report) != expected_pins or not match:
            raise control.ControllerError(report)
        return tuple(map(float, match[1].split(",")[:2]))

    def require_home(self, *, positioning=False):
        if self.held_y_home and not (positioning and self.positioning_trial):
            raise ValueError("접점 원점 시험 모드에서는 조그와 버튼 터치를 사용할 수 없어.")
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

    def home_machine(self, *, find_origin=False, keep_calibration=False):
        if find_origin and not self.continuous_trial:
            raise ValueError("재연결 후 원점 탐색에는 V9 이상의 시연 펌웨어가 필요해.")
        if not self.lock.acquire(blocking=False):
            raise ValueError("장치가 작업 중이야.")
        try:
            self.connect()
            old_home = self.home
            if keep_calibration and (self.demo_departure is None or not self.targets or not self.travel_box):
                raise ValueError("원점에서 다시 출발할 수 있는 시연 경로를 먼저 등록해.")
            report = self.report()
            pins = report_pins(report)
            allowed = (frozenset("X"), frozenset("Y")) if self.held_y_home else (frozenset(),)
            if self.positioning_trial:
                allowed += (frozenset("XY"),)
            if find_origin or (self.continuous_trial and self.home is not None and report.startswith("<Idle|")):
                allowed += (frozenset(),)
            if not report.startswith(("<Idle|", "<Alarm|")) or pins not in allowed:
                raise ValueError("원점 복귀를 시작할 수 없어. " + report)
            search_axis = "X"
            if self.held_y_home:
                held_axis = "".join(sorted(pins))
                search_axis = {"X": "Y", "Y": "X", "": "XY"}.get(held_axis)
                self.check_held_y_firmware(held_axis, find_origin=find_origin)
            if not control.pen_status(self.pen).endswith("| READY"):
                raise ValueError("펜 UP·DOWN 보정이 필요해.")
            control.pen_command(self.pen, "UP")
            self.uno.send("$H\n")
            self.wait_for_homing_response(search_axis)
            final_pins = frozenset("XY") if self.held_y_home else frozenset()
            home = self.position(expected_pins=final_pins)
            if (self.positioning_trial and not keep_calibration) or old_home != home:
                self.targets.clear()
                self.tap_profiles.clear()
                self.demo_departure = None
                self.travel_box = None
            self.home = home
            return {"home": home}
        except (OSError, control.ControllerError):
            self.abort()
            raise
        finally:
            self.lock.release()

    def wait_for_homing_response(self, search_axis):
        reason = None
        held_axis = "Y" if search_axis == "X" else "X"

        def finished(line):
            nonlocal reason
            if line in ("[HYUK-HOME:HELD_RELEASED]", "[HYUK-HOME:Y_RELEASED]"):
                reason = ("원점 탐색 중 접점 조합이 예상과 달라졌어." if self.continuous_trial
                          else f"{search_axis}를 찾는 중 {held_axis} 접점 신호가 풀렸어.")
            elif line in ("[HYUK-HOME:SEARCH_LIMIT]", "[HYUK-HOME:X_SEARCH_LIMIT]"):
                reason = f"{search_axis} 탐색 한도까지 {search_axis} 스위치가 눌리지 않았어."
            return line == "ok"

        try:
            timeout = 660 if self.held_y_home and search_axis == "Y" else 180
            if self.continuous_trial:
                timeout = {"XY": 1260, "Y": 660, "X": 660}.get(search_axis, 180)
            self.uno.read_until(finished, timeout)
        except control.ControllerError as error:
            if reason and str(error) == "ALARM:9":
                raise control.ControllerError(f"{error} · {reason}") from error
            raise

    def check_held_y_firmware(self, held_axis="Y", *, find_origin=False):
        self.uno.send("$I\n")
        seen_marker = None
        supported = {"[HYUK:HELD-XY-V2]"}
        if held_axis == "Y":
            supported.add("[HYUK:HELD-Y-V1]")
        if self.positioning_trial:
            supported = {"[HYUK:HELD-XY-JOG-V7]"}
        if self.continuous_trial:
            supported = {"[HYUK:COREXY-HOME-V9]", "[HYUK:COREXY-SPEED-V10]", "[HYUK:COREXY-SPEED-V11]"}
            if not find_origin:
                supported.add("[HYUK:COREXY-CONTINUOUS-V8]")

        def build_report_finished(line):
            nonlocal seen_marker
            if line in supported:
                seen_marker = line
            return line == "ok"

        self.uno.read_until(build_report_finished, 4)
        if not seen_marker:
            if self.continuous_trial:
                raise ValueError("UNO에서 요청한 시연 모드에 맞는 펌웨어 버전을 확인하지 못했어.")
            raise ValueError(f"UNO에 {held_axis} 접점 유지 모드를 지원하는 시험 펌웨어가 없어.")
        self.firmware_marker = seen_marker

    def admin(self, payload, colors):
        if payload.get("action") == "home":
            return self.home_machine(find_origin=payload.get("find_origin") is True)
        if payload.get("action") == "demo_home":
            return self.home_machine(keep_calibration=True)
        with self.lock:
            try:
                self.connect()
                action = payload.get("action")
                if action == "status":
                    return {"uno": self.report(), "pen": control.pen_status(self.pen),
                            "home": self.home, "targets": self.targets.copy(),
                            "travel_box": self.travel_box, "tap_profiles": self.tap_profiles.copy(),
                            "demo_departure": self.demo_departure, "touch_offset_supported": True,
                            "screen_tap_supported": True}
                self.require_home(positioning=True)
                if self.positioning_trial and action == "load_profile":
                    return self.load_profile(payload, colors)
                if self.positioning_trial and action == "record_corner":
                    corner = self.position()
                    if payload.get("corner") == "park":
                        self.travel_box = (corner, corner)
                        return {"park": corner}
                    if payload.get("corner") != "far" or self.travel_box is None:
                        raise ValueError("먼저 안전한 대기 위치를 park로 저장해 줘.")
                    park = self.travel_box[0]
                    if any(abs(a - b) < 1 for a, b in zip(park, corner)):
                        raise ValueError("두 축 모두 이동 범위를 확보해 줘.")
                    self.travel_box = (park, corner)
                    return {"travel_box": self.travel_box}
                if self.positioning_trial and action == "screen_tap":
                    point = payload.get("machine_mm")
                    if (not isinstance(point, list) or len(point) != 2
                            or any(type(n) not in (int, float) or not isfinite(n) for n in point)):
                        raise ValueError("화면 탭 좌표를 확인해 줘.")
                    profile = self.tap_profiles.get("green")
                    if profile is None:
                        raise ValueError("실물 탭 프로필을 먼저 등록해 줘.")
                    return self.positioning_round_trip(tuple(point), profile)
                if self.positioning_trial and action == "round_trip":
                    target = payload.get("target")
                    if not isinstance(target, str) or target not in self.targets:
                        raise ValueError("먼저 실물에서 맞춘 버튼 위치를 저장해 줘.")
                    offset = payload.get("offset_mm", [0, 0])
                    if (not isinstance(offset, list) or len(offset) != 2
                            or any(type(value) not in (int, float) or not isfinite(value) for value in offset)
                            or sum(value * value for value in offset) > 1.00001):
                        raise ValueError("터치 보정이 1mm 범위를 벗어나.")
                    point = tuple(round(a + b, 3) for a, b in zip(self.targets[target], offset))
                    return self.positioning_round_trip(point, self.tap_profiles.get(target))
                if action == "jog":
                    axis, distance = payload["axis"], float(payload["mm"])
                    max_distance = self.jog_limit
                    if axis not in ("X", "Y") or not isfinite(distance) or not 0.1 <= abs(distance) <= max_distance:
                        raise ValueError(f"X·Y 축에서 0.1~{max_distance}mm씩만 조정할 수 있어.")
                    if self.positioning_trial:
                        return self.positioning_jog(axis, distance)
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
                    self.tap_profiles.pop(target, None)
                    return {"target": target, "position": self.targets[target]}
                raise ValueError("지원하지 않는 명령이야.")
            except (OSError, control.ControllerError):
                self.abort()
                raise

    def positioning_jog(self, axis, distance):
        report = self.report()
        pins = report_pins(report)
        if not pins <= frozenset("XY"):
            raise ValueError("원점 스위치 외 다른 입력이 활성 상태야.")
        before = self.position(expected_pins=pins, report=report)
        index = "XY".index(axis)
        if abs(distance) > self.jog_limit:
            raise ValueError(f"한 명령으로 최대 {self.jog_limit}mm까지 이동해.")
        if pins:
            if abs(distance) > 10:
                raise ValueError("리미트가 눌렸을 때는 한 명령에 10mm까지만 이동해.")
            inward = 1 if self.home[index] < 0 else -1
            if distance * inward <= 0:
                raise ValueError("접점 해제 중에는 원점에서 멀어지는 방향으로만 움직일 수 있어.")
            offset = (before[index] + distance - self.home[index]) * inward
            if offset > (10 if axis in pins else 12) + 0.001:
                raise ValueError("접점 해제 중 원점에서 허용한 거리를 넘었어.")
        control.pen_command(self.pen, "UP")
        long_jog = abs(distance) > 10
        feed = 60 if long_jog else 30
        if not pins:
            if self.firmware_marker == "[HYUK:COREXY-SPEED-V11]":
                feed = 300 if long_jog else 180
            elif self.firmware_marker == "[HYUK:COREXY-SPEED-V10]":
                feed *= 2
        control.grbl_command(self.uno, f"$J=G91 G21 {axis}{distance:.3f} F{feed}")
        timeout = max(30, abs(distance) * 60 / feed + 30) if self.continuous_trial else 30
        self.wait(("<Jog|",), timeout)
        report = self.report()
        remaining = report_pins(report)
        if not remaining <= pins:
            raise control.ControllerError("이동 중 새 스위치 입력이 감지됐어.")
        return {"position": self.position(expected_pins=remaining, report=report),
                "switches": sorted(remaining), "previous": before}

    def load_profile(self, payload, colors):
        if payload.get("machine_home") != list(self.home):
            raise ValueError("보정 파일의 원점과 현재 원점이 달라.")
        if self.travel_box is None or self.travel_box[0] == self.travel_box[1]:
            raise ValueError("먼저 이동 경로의 두 모서리를 확인하고 저장해.")
        park, far = self.travel_box
        if any(abs(a - b) > 0.05 for a, b in zip(self.position(), park)):
            raise ValueError("보정값은 대기 위치에서 불러올 수 있어.")
        verified = payload["touch_verified_by_user"]
        departure = payload.get("home_release_mm")
        if departure is not None and (
            not self.continuous_trial or len(departure) != 2
            or not all(0.2 <= distance <= 10 and h + distance <= p
                       for distance, h, p in zip(departure, self.home, park))
        ):
            raise ValueError("원점에서 빠져나오는 경로를 확인해 줘.")
        verified_targets, tap_profiles = {}, {}
        for color, point in payload["targets"].items():
            if color not in colors or verified.get(color) is not True:
                raise ValueError(f"실물 터치가 확인된 색만 등록할 수 있어. {color}")
            if len(point) != 2 or not all(isfinite(value) for value in point):
                raise ValueError(f"버튼 좌표를 확인해 줘. {color}")
            if not all(min(a, b) <= p <= max(a, b) for a, b, p in zip(park, far, point)):
                raise ValueError(f"버튼 좌표가 확인된 작업 범위를 벗어났어. {color}")
            pulse, hold_ms = payload["tap_profiles"][color]
            if type(pulse) is not int or type(hold_ms) is not int or not (
                1000 <= pulse <= 2000 and 0 < hold_ms <= 1000
            ):
                raise ValueError(f"서보 깊이와 유지 시간을 확인해 줘. {color}")
            verified_targets[color] = tuple(point)
            tap_profiles[color] = (pulse, hold_ms)
        if not verified_targets:
            raise ValueError("보정 파일에 확인된 버튼 좌표가 없어.")
        self.targets = verified_targets
        self.tap_profiles = tap_profiles
        self.demo_departure = departure
        return {"targets": self.targets.copy(), "travel_box": self.travel_box}

    def positioning_round_trip(self, target, tap_profile=None):
        if self.travel_box is None or self.travel_box[0] == self.travel_box[1]:
            raise ValueError("실측한 작업 범위의 두 모서리를 먼저 등록해 줘.")
        park, far = self.travel_box
        if any(not min(a, b) <= value <= max(a, b) for a, b, value in zip(park, far, target)):
            raise ValueError("버튼 위치가 확인한 작업 범위를 벗어나.")
        if any(not isfinite(value) for point in (park, far, target) for value in point):
            raise ValueError("좌표를 다시 등록해 줘.")
        if not control.pen_status(self.pen).endswith("| READY"):
            raise ValueError("펜 UP·DOWN 보정이 필요해.")
        report = self.report()
        if self.demo_departure is not None and report_pins(report) == frozenset("XY"):
            self.depart_home_for_demo(park, report)
            report = None
        start = self.position(report=report)
        if any(abs(a - b) > 0.05 for a, b in zip(start, park)):
            raise ValueError("왕복 시험은 저장한 대기 위치에서 시작해 줘.")

        self.move_within_box(park, target, (0, 1))
        tap_started = time.monotonic()
        if tap_profile is None:
            control.pen_command(self.pen, "TAP")
        else:
            control.pen_tap_at(self.pen, *tap_profile)
        tap_finished = time.monotonic()
        self.move_within_box(target, park, (1, 0))
        return {"target": target, "returned_to": self.position(),
                "tap_window": [tap_started, tap_finished]}

    def depart_home_for_demo(self, park, report):
        position = list(self.position(expected_pins=frozenset("XY"), report=report))
        if tuple(position) != self.home:
            raise ValueError("두 접점이 눌렸지만 저장한 원점 좌표와 달라.")
        for index, axis, remaining in ((1, "Y", ["X"]), (0, "X", [])):
            distance = self.demo_departure[index]
            position[index] = round(position[index] + distance, 3)
            result = self.positioning_jog(axis, distance)
            if list(result["position"]) != position or result["switches"] != remaining:
                raise control.ControllerError("원점 접점이 예상대로 풀리지 않아 이동을 중단했어.")
        self.move_within_box(position, park, (0, 1))

    def move_within_box(self, start, target, axes):
        expected = list(start)
        for index in axes:
            while abs(target[index] - expected[index]) > 0.05:
                current = self.position()
                if any(abs(a - b) > 0.05 for a, b in zip(current, expected)):
                    raise control.ControllerError("이동 전 위치가 달라서 왕복을 중단했어.")
                delta = target[index] - current[index]
                step = max(-self.jog_limit, min(self.jog_limit, delta))
                expected[index] = round(current[index] + step, 3)
                result = self.positioning_jog("XY"[index], step)
                if result["switches"] or any(
                    abs(a - b) > 0.05 for a, b in zip(result["position"], expected)
                ):
                    raise control.ControllerError("예상 위치나 스위치 상태가 달라서 왕복을 중단했어.")

    def abort(self):
        if self.continuous_trial:
            self.home = None
            self.targets.clear()
            self.travel_box = None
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
