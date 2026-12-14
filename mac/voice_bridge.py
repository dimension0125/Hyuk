"""Relay TapPin's color commands to a calibrated positioning server."""

import argparse
import base64
from datetime import datetime, timezone
import json
from ipaddress import IPv4Address
from math import isfinite
from pathlib import Path
import signal
import sqlite3
import subprocess
from threading import Lock, Thread
from time import monotonic
from uuid import uuid4
from urllib.error import HTTPError
from urllib.request import ProxyHandler, Request, build_opener

from .pairing import Pairing, pairing_key, service_id
from .touch_calibration import TouchCalibration
from .screen_target import ScreenCalibration, dimensions, identify, read_frame
from .touch_sensor import TouchSensor
from .twin import READY, machine_pose, prediction, stamp
from .http_runtime import create_server
from .server import COLORS
from .storage import Store, TOUCH_LOG
from .touch_monitor import clean_layout

CONTROL = "http://127.0.0.1:8766/control"
opener = build_opener(ProxyHandler({}))


def control(action, **values):
    request = Request(
        CONTROL,
        data=json.dumps({"action": action, **values}).encode(),
        headers={"Content-Type": "application/json"},
    )
    try:
        with opener.open(request, timeout=1280 if action == "demo_home" else 1000) as response:
            return json.load(response)
    except HTTPError as error:
        raise ValueError(json.load(error).get("error", f"Controller HTTP {error.code}")) from error


def calibrated_state():
    status = control("status")
    report = status["uno"]
    box = status["travel_box"]
    if not (status["home"] and box and box[0] != box[1]):
        raise ValueError("원점, 대기 위치, 작업 범위를 먼저 등록해.")
    park, far = box
    targets = {
        color: point
        for color, point in status["targets"].items()
        if color in COLORS and len(point) == 2
        and all(min(a, b) <= p <= max(a, b) for a, b, p in zip(park, far, point))
    }
    if not targets:
        raise ValueError("확인한 작업 범위 안에 있는 버튼을 먼저 등록해.")
    if not report.startswith("<Idle|"):
        raise ValueError("UNO가 대기 상태여야 해.")
    if not status["pen"].endswith("| READY"):
        raise ValueError("서보 설정이 준비되지 않았어.")
    position_field = next(
        (field[5:] for field in report.rstrip(">").split("|") if field.startswith("MPos:")),
        "",
    )
    position = [float(value) for value in position_field.split(",")[:2] if value]
    departure = status.get("demo_departure")
    pins = next((field[3:] for field in report.rstrip(">").split("|") if field.startswith("Pn:")), "")
    if pins:
        if not (pins == "XY" and departure and position == status["home"]):
            raise ValueError("원점 스위치와 현재 좌표가 일치해야 해.")
    elif len(position) != 2 or any(abs(a - b) > 0.05 for a, b in zip(position, park)):
        raise ValueError("저장한 대기 위치로 돌아온 뒤 실행해.")
    return status["home"], box, targets, status.get("tap_profiles", {}), departure


class VoiceBridge:
    def __init__(self, store, connection_only=False, sensor=None):
        self.calibration = None if connection_only else calibrated_state()
        self.targets = {} if connection_only else self.calibration[2]
        controller = {} if connection_only else control("status")
        self.offset_capable = controller.get("touch_offset_supported", False)
        self.screen_capable = controller.get("screen_tap_supported", False)
        self.screen_calibration = ScreenCalibration()
        self.sensor = sensor
        self.position = machine_pose(controller.get("uno", ""))
        self.snapshot = None
        self.twin = None
        self.screen_read_lock = Lock()
        self.lock = Lock()
        self.store = store
        self.touch_calibration = TouchCalibration(self.targets, None if connection_only else self.calibration[1])
        self.trial = None
        self.state = {
            "mode": "live", "status": "recovery_required" if connection_only else "ready",
            "available_targets": sorted(self.targets), "touch_offset_supported": self.offset_capable,
            "screen_preview_supported": True, "screen_tap_supported": self.screen_capable,
            "twin_supported": True, "http_stack": "flask", "storage": "sqlite",
        }

    def show_twin(self, source, label, target=None, **fields):
        route = prediction(self.calibration, self.position, target) if self.calibration and target is not None else None
        self.twin = {"id": fields.pop("job_id", None) or uuid4().hex,
                     "source": source, "label": label, "route": route, "started": stamp(),
                     "phase": "planned" if route else "preview", **fields}

    def save_twin(self):
        try:
            if self.twin is not None:
                self.store.store_command(self.twin)
            self.state.pop("storage_error", None)
        except sqlite3.Error as error:
            self.state["storage_error"] = "명령 기록을 저장하지 못했어."
            print(f"SQLite command logging: {error}", flush=True)

    def finish_twin(self, outcome):
        if self.twin is not None:
            self.twin.update(phase=outcome["status"], finished=stamp())
            if "error" in outcome:
                self.twin["error"] = outcome["error"]
            if outcome.get("returned_to"):
                self.twin["reported_mm"] = outcome["returned_to"]
            elif outcome.get("home"):
                self.twin["reported_mm"] = outcome["home"]

    def sync_layout(self, layout):
        if self.touch_calibration.set_layout(layout):
            self.trial = None
            self.state.pop("touch_offsets_mm", None)
            self.state.pop("touch_samples", None)
            self.screen_calibration.clear()
            self.state.pop("screen_calibration_samples", None)
            if self.sensor:
                self.sensor.verified.clear()

    def collect_touch(self):
        trial = self.trial
        if trial and trial["finished"] is not None and trial["touch"] is not None:
            window = trial["tap_window"]
            if window and window[0] <= trial["received"] <= window[1] + 1.0:
                touch = trial["touch"]
                actual = [touch["x_px"], touch["y_px"]]
                size = touch.get("display_size")
                self.screen_calibration.record(size, trial["target"], actual, trial["machine_mm"])
                if self.sensor and size:
                    pixel = self.sensor.pixel(trial["sensor_samples"], window, size)
                    self.sensor.verify(trial["target"], size, pixel, actual)
                if self.twin and self.twin.get("trial_id") == trial["id"]:
                    self.twin.update(actual_px=actual, observation="instrumented", result=touch["result"])
                    self.save_twin()
                self.state["screen_calibration_samples"] = self.screen_calibration.counts()
                self.touch_calibration.record(trial["target"], touch)
                self.state["touch_offsets_mm"] = self.touch_calibration.offsets.copy()
                self.state["touch_samples"] = {
                    color: len(points) for color, points in self.touch_calibration.samples.items()
                }
            self.trial = None

    def run(self, target, trial_id, offset):
        started = monotonic()
        window = None
        sensor_samples = []
        try:
            if calibrated_state() != self.calibration:
                raise ValueError("좌표 설정이 바뀌었어. 현재 장착 상태를 다시 확인해.")
            if target == "home":
                result = control("demo_home")
                outcome = {"status": "home_complete", "target": target, "home": result["home"]}
            else:
                if self.sensor:
                    self.sensor.arm()
                try:
                    result = control("round_trip", target=target, offset_mm=offset)
                finally:
                    if self.sensor:
                        sensor_samples = self.sensor.disarm()
                window = result.get("tap_window")
                expected = [round(a + b, 3) for a, b in zip(self.targets[target], offset)]
                if result["target"] != expected:
                    raise ValueError("제어 서버가 보정 좌표를 적용하지 못했어. 제어 서버를 업데이트해.")
                outcome = {"status": "pen_cycle_complete", "target": target,
                           "machine_mm": result["target"], "returned_to": result["returned_to"],
                           "trial_id": trial_id}
        except (OSError, ValueError, KeyError) as error:
            outcome = {"status": "failed", "target": target, "error": str(error)}
        outcome["elapsed_s"] = round(monotonic() - started, 2)
        with self.lock:
            if outcome["status"] == "failed":
                self.trial = None
            elif self.trial and self.trial["id"] == trial_id:
                self.trial["finished"] = monotonic()
                self.trial["tap_window"] = window
                self.trial["machine_mm"] = outcome.get("machine_mm")
                self.trial["sensor_samples"] = sensor_samples
                self.collect_touch()
            self.position = outcome.get("returned_to") or outcome.get("home")
            self.finish_twin(outcome)
            self.save_twin()
            self.state.update(outcome)
        print(json.dumps(outcome, ensure_ascii=False), flush=True)

    def report_touch(self, payload, paired):
        received = monotonic()
        target, detected = payload.get("target"), payload.get("detected")
        result, trial_id = payload.get("result"), payload.get("trial_id")
        x, y = payload.get("x_px"), payload.get("y_px")
        if (not isinstance(target, str) or target not in COLORS
                or detected is not None and (not isinstance(detected, str) or detected not in COLORS)
                or result not in ("hit", "wrong", "outside", "gesture")
                or not isinstance(trial_id, str) or not 1 <= len(trial_id) <= 80
                or any(type(value) not in (int, float) or not 0 <= value <= 10000 or not isfinite(value)
                       for value in (x, y))):
            raise ValueError("invalid_touch")
        record = {"event": "phone_touch", "time": datetime.now(timezone.utc).isoformat(),
                  "trial_id": trial_id, "target": target, "detected": detected,
                  "result": result, "x_px": x, "y_px": y}
        if "display_size" in payload:
            record["display_size"] = dimensions(payload["display_size"])
        if "layout" in payload:
            record["layout"] = clean_layout(payload["layout"])
        line = json.dumps(record, ensure_ascii=False)
        with self.lock:
            if not self.store.record_touch(record):
                return
            self.state["last_touch"] = record
            trial = self.trial
            if (paired and trial and trial["id"] == trial_id and trial["target"] == target
                    and trial["touch"] is None and result != "gesture"
                    and (trial["finished"] is None or monotonic() - trial["finished"] <= 2)):
                trial["touch"] = record
                trial["received"] = received
                self.collect_touch()
        print(line, flush=True)


    def match_screen(self, payload, key):
        label, preview = payload.get("label"), payload.get("preview")
        if not isinstance(label, str) or not 1 <= len(label) <= 50 or type(preview) is not bool:
            raise ValueError("누를 버튼에 적힌 이름을 말해 줘.")
        size = dimensions(payload.get("display_size"))
        if not self.screen_read_lock.acquire(blocking=False):
            raise ValueError("앞서 보낸 화면을 분석하는 중이야.")
        try:
            ocr = read_frame(payload.get("frame"), key)
            snapshot_id = uuid4().hex
            if abs(ocr["width"] / ocr["height"] - size[0] / size[1]) > .005:
                raise ValueError("세로 전체 화면을 공유해 줘.")
            with self.lock:
                if self.state["status"] == "accepted":
                    raise ValueError("로봇이 이미 이동 중이야.")
                self.snapshot = (snapshot_id, base64.b64decode(ocr["jpeg"], validate=True))
                self.show_twin("screen", label, frame_id=snapshot_id, display_size=size)
                try:
                    relative = identify(ocr["regions"], label)
                    point = [round(n * total, 1) for n,total in zip(relative,size)]
                    self.twin["target_px"] = point
                    outcome = {"status": "screen_match", "label": label, "screen_px": point}
                    try:
                        planned_px, command, correction = self.screen_calibration.corrected(size,label,point)
                        outcome["machine_mm"] = command
                        self.twin.update(command_px=planned_px, correction_mm=correction)
                        if preview and self.calibration:
                            self.twin["route"] = prediction(self.calibration,self.position,command)
                    except ValueError as limit:
                        if not preview:
                            raise
                        outcome["calibration"] = str(limit)
                        self.twin["calibration"] = str(limit)
                    if preview:
                        self.state["last_screen_target"] = outcome
                        self.save_twin()
                        return outcome
                    if not self.screen_capable or self.calibration is None:
                        raise ValueError("맥에서 실물 제어 서버를 업데이트하고 원점을 확인해 줘.")
                    if self.state["status"] not in READY:
                        raise ValueError("로봇이 아직 준비되지 않았어. 맥 상태를 확인해 줘.")
                    park, far = self.calibration[1]
                    if not all(min(a,b) <= n <= max(a,b) for a,b,n in zip(park,far,command)):
                        raise ValueError("버튼이 확인한 기계 이동 범위를 벗어나.")
                    outcome["status"] = "screen_tap_accepted"
                    self.trial = None
                    self.state.pop("error", None)
                    self.state.update(target="screen", status="accepted", last_screen_target=outcome)
                    self.show_twin("screen",label,command,frame_id=snapshot_id,display_size=size,
                                   target_px=point,command_px=planned_px,correction_mm=correction,
                                   job_id=self.twin["id"])
                    self.save_twin()
                except ValueError as error:
                    self.twin.update(phase="rejected",error=str(error))
                    self.save_twin()
                    raise
            Thread(target=self.tap_screen, args=(outcome,size,planned_px), name="tappin-screen-job").start()
            return outcome
        finally:
            self.screen_read_lock.release()

    def tap_screen(self, match, size, planned_px):
        sensor = self.sensor if self.sensor and self.sensor.active_for(size) else None
        actual = None
        try:
            if calibrated_state() != self.calibration:
                raise ValueError("좌표 설정이 바뀌었어. 휴대폰 장착과 원점을 다시 확인해.")
            if sensor:
                sensor.arm()
            try:
                result = control("screen_tap", machine_mm=match["machine_mm"])
            finally:
                if sensor:
                    samples = sensor.disarm()
            if sensor:
                actual = sensor.pixel(samples,result.get("tap_window"),size)
            outcome = dict(match, status="pen_cycle_complete", returned_to=result["returned_to"])
        except (OSError, ValueError, KeyError) as error:
            outcome = dict(match, status="failed", error=str(error))
        with self.lock:
            self.position = outcome.get("returned_to")
            self.finish_twin(outcome)
            if self.twin is not None:
                self.twin["observation"] = "usb" if actual is not None else "unobserved"
                if actual is not None:
                    self.twin["actual_px"] = actual
                    self.screen_calibration.record_feedback(match["label"],match["screen_px"],planned_px,actual)
            self.save_twin()
            self.state.update(status=outcome["status"], last_screen_target=outcome)
            if outcome["status"] == "failed":
                self.state["error"] = outcome["error"]
        print(json.dumps(outcome, ensure_ascii=False), flush=True)


def create_app(bridge, pairing, local_ip, phone_ip):
    from flask import Flask, Response, request

    app = Flask(__name__)
    app.config["MAX_CONTENT_LENGTH"] = 800_000

    def paired(body=b""):
        return pairing is not None and pairing.authorize(request.headers, request.method, request.path, body)

    @app.after_request
    def no_cache(response):
        response.headers["Cache-Control"] = "no-store"
        return response

    @app.get("/status")
    def status():
        registered = paired()
        if not registered and request.remote_addr not in ("127.0.0.1", local_ip, phone_ip):
            return {"error": "phone_not_allowed"}, 403
        with bridge.lock:
            result = bridge.state.copy()
        if registered:
            message = "status\n" + request.headers["X-TapPin-Nonce"]
            result["server_proof"] = pairing.signature(message.encode("ascii"))
        return result

    @app.get("/twin")
    def twin():
        if request.remote_addr != "127.0.0.1":
            return {"error": "local_monitor_only"}, 403
        with bridge.lock:
            return {"job": dict(bridge.twin) if bridge.twin else None, "state": bridge.state["status"],
                    "lab_offsets": bridge.touch_calibration.offsets.copy(),
                    "samples": bridge.screen_calibration.counts(),
                    "usb_touch_ready": bool(bridge.sensor and len(bridge.sensor.verified) == 3)}

    @app.get("/snapshot/<frame_id>")
    def snapshot(frame_id):
        if request.remote_addr != "127.0.0.1":
            return {"error": "no_snapshot"}, 404
        with bridge.lock:
            frame = bridge.snapshot
        if frame is None or frame_id != frame[0]:
            return {"error": "no_snapshot"}, 404
        return Response(frame[1], mimetype="image/jpeg")

    @app.post("/tap")
    @app.post("/home")
    @app.post("/touch")
    @app.post("/layout")
    @app.post("/reset-calibration")
    @app.post("/screen-command")
    def command():
        route = request.path
        if request.mimetype != "application/json":
            return {"error": "expected_json_target"}, 415
        limit = 800_000 if route == "/screen-command" else 8192
        if not 1 <= (request.content_length or 0) <= limit:
            return {"error": "expected_json_target"}, 400
        body = request.get_data()
        registered = paired(body)
        if not registered and request.remote_addr != phone_ip:
            return {"error": "pairing_rejected" if request.headers.get("X-TapPin-Signature")
                    else "phone_not_allowed"}, 403
        try:
            payload = json.loads(body)
        except (ValueError, UnicodeError):
            return {"error": "expected_json_target"}, 400
        if not isinstance(payload, dict):
            return {"error": "expected_json_target"}, 400
        if route == "/screen-command":
            if not registered:
                return {"error": "pairing_required"}, 403
            try:
                return bridge.match_screen(payload, pairing.key.decode("ascii"))
            except ValueError as error:
                return {"error": str(error)}, 422
        if route == "/layout":
            try:
                layout = clean_layout(payload)
                bridge.store.store_layout(layout)
                if registered:
                    with bridge.lock:
                        bridge.sync_layout(layout)
            except (KeyError, TypeError, ValueError):
                return {"error": "invalid_layout"}, 400
            except sqlite3.Error:
                return {"error": "layout_unavailable"}, 500
            return {"status": "layout_synced"}
        if route == "/reset-calibration":
            if not registered:
                return {"error": "pairing_required"}, 403
            with bridge.lock:
                bridge.sync_layout(None)
            return {"status": "calibration_reset"}
        if route == "/touch":
            try:
                bridge.report_touch(payload, registered)
            except (KeyError, TypeError, ValueError):
                return {"error": "invalid_touch"}, 400
            except sqlite3.Error:
                return {"error": "touch_log_unavailable"}, 500
            return {"status": "recorded"}
        return enqueue_motion(bridge, route, payload, registered)

    @app.errorhandler(404)
    def unknown_route(_):
        return {"error": "unknown_route"}, 404

    return app


def enqueue_motion(bridge, route, payload, registered):
    target = "home" if route == "/home" else payload.get("target")
    if route != "/home" and (not isinstance(target, str) or target not in COLORS):
        return {"error": "unknown_target"}, 400
    trial_id = payload.get("trial_id")
    if trial_id is not None and (not isinstance(trial_id, str) or not 1 <= len(trial_id) <= 80):
        return {"error": "invalid_trial_id"}, 400
    if bridge.calibration is None:
        return {"error": "recovery_required"}, 409
    if target == "home" and not bridge.calibration[4]:
        return {"error": "home_route_not_calibrated"}, 409
    if target != "home" and target not in bridge.targets:
        return {"error": "target_not_calibrated", "target": target}, 409
    layout = None
    if registered and target != "home" and "layout" in payload:
        try:
            layout = clean_layout(payload["layout"])
        except (KeyError, TypeError, ValueError):
            return {"error": "invalid_layout"}, 400
    with bridge.lock:
        state = bridge.state["status"]
        if state not in READY:
            return {"error": state}, 409
        offset = [0, 0]
        bridge.trial = None
        if layout is not None:
            bridge.sync_layout(layout)
            if bridge.offset_capable:
                offset = bridge.touch_calibration.offsets.get(target, offset)
            if trial_id is not None:
                bridge.trial = {"id": trial_id, "target": target, "touch": None, "finished": None}
        bridge.state.pop("error", None)
        bridge.state.update(target=target, status="accepted")
        if target == "home":
            bridge.show_twin("lab", "원점 복귀", "home")
        else:
            aim = [round(a+b,3) for a,b in zip(bridge.targets[target],offset)]
            button = next((row for row in layout["targets"] if row["id"] == target),None) if layout else None
            px = [(button["left"]+button["right"])/2 + layout["origin"]["x"],
                  (button["top"]+button["bottom"])/2 + layout["origin"]["y"]] if button else None
            bridge.show_twin("lab", COLORS[target], aim, trial_id=trial_id,
                             target_px=px, correction_mm=offset)
        bridge.save_twin()
        accepted = bridge.state.copy()
    Thread(target=bridge.run, args=(target, trial_id, offset), name="tappin-robot-job").start()
    return accepted


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True, type=IPv4Address)
    parser.add_argument("--phone", type=IPv4Address)
    parser.add_argument("--pairing-file", type=Path)
    parser.add_argument("--local-ip", type=IPv4Address)
    parser.add_argument("--connection-only", action="store_true")
    parser.add_argument("--port", default=8768, type=int)
    parser.add_argument("--touch-log", type=Path, default=TOUCH_LOG, help="이전 JSONL 기록을 이전할 때 사용")
    parser.add_argument("--touch-serial")
    parser.add_argument("--touch-input")
    args = parser.parse_args()
    if args.phone is None and args.pairing_file is None:
        parser.error("--phone 또는 --pairing-file이 필요해.")
    try:
        key = pairing_key(args.pairing_file) if args.pairing_file else None
        sensor = TouchSensor(args.touch_serial,args.touch_input) if args.touch_serial and args.touch_input else None
        store = Store()
        store.initialize(args.touch_log)
        bridge = VoiceBridge(store, args.connection_only, sensor)
    except (OSError, ValueError, KeyError, sqlite3.Error, subprocess.SubprocessError) as error:
        parser.exit(1, f"{error}\n")
    app = create_app(bridge, Pairing(key) if key else None, str(args.local_ip or args.host),
                     str(args.phone) if args.phone else None)
    with create_server(app, str(args.host), args.port) as server:
        colors = ", ".join(sorted(bridge.targets))
        print(f"TapPin: {args.host}:{server.server_port} ({colors})", flush=True)
        announcement = None
        if key:
            announcement = subprocess.Popen([
                "/usr/bin/dns-sd", "-R", "TapPin", "_tappin._tcp", "local",
                str(server.server_port), f"id={service_id(key)}",
            ], stdin=subprocess.DEVNULL)

        def terminate(signum, frame):
            raise SystemExit(0)

        signal.signal(signal.SIGTERM, terminate)
        try:
            server.serve_forever()
        finally:
            if sensor:
                sensor.close()
            if announcement is not None:
                announcement.terminate()
                announcement.wait(timeout=3)



if __name__ == "__main__":
    main()
