"""Display actual TapPin touches against the Android board geometry."""

import argparse
from ipaddress import IPv4Address
import json
import sqlite3
from math import isfinite
from pathlib import Path
from urllib.request import ProxyHandler, build_opener

from .http_runtime import create_server
from .storage import BACKUP, TOUCH_LOG, Store

COLORS = {"blue", "green", "red"}
PAGE = Path(__file__).with_name("touch_monitor.html")
voice = build_opener(ProxyHandler({}))


def voice_data(path):
    with voice.open(f"http://127.0.0.1:8768{path}", timeout=1.5) as response:
        return response.read(850_000)


def coordinate(value):
    if type(value) not in (int, float) or not (-10000 <= value <= 10000 and isfinite(value)):
        raise ValueError("좌표를 확인해 줘.")
    return value


def clean_layout(data):
    if not isinstance(data, dict) or data.get("units") != "px":
        raise ValueError("혁의 좌표 복사 내용을 붙여 넣어 줘.")
    size = data["board_size"]
    width, height = coordinate(size["width"]), coordinate(size["height"])
    if not (width > 0 and height > 0):
        raise ValueError("화면 크기를 확인해 줘.")
    origin = {axis: coordinate(data["board_origin_on_screen"][axis]) for axis in ("x", "y")}
    targets = []
    buttons = data["targets"]
    if not isinstance(buttons, list) or len(buttons) != 3:
        raise ValueError("파랑·초록·빨강 좌표가 모두 있어야 해.")
    for button in buttons:
        box = {edge: coordinate(button[edge]) for edge in ("left", "top", "right", "bottom")}
        if not (0 <= box["left"] < box["right"] <= width and 0 <= box["top"] < box["bottom"] <= height):
            raise ValueError("버튼 영역이 화면 바깥에 있어.")
        targets.append({"id": button["id"], **box})
    if {target["id"] for target in targets} != COLORS:
        raise ValueError("파랑·초록·빨강 좌표가 모두 있어야 해.")
    fiducials = [
        {"id": point["id"], "x": coordinate(point["x"]), "y": coordinate(point["y"])}
        for point in data.get("fiducials", [])
        if point["id"] in ("A", "B", "C", "D")
    ]
    return {"width": width, "height": height, "origin": origin, "targets": targets,
            "fiducials": fiducials}


def create_app(store, mac, phone):
    from flask import Flask, Response, request

    app = Flask(__name__)

    @app.before_request
    def check_client():
        if request.remote_addr not in ("127.0.0.1", mac, phone):
            return {"error": "연결된 맥과 휴대폰에서만 열 수 있어."}, 403

    @app.after_request
    def no_cache(response):
        response.headers["Cache-Control"] = "no-store"
        return response

    @app.get("/")
    @app.get("/setup")
    def page():
        return Response(PAGE.read_bytes(), mimetype="text/html")

    @app.get("/data")
    def data():
        try:
            result = store.dashboard()
        except sqlite3.Error:
            return {"error": "touch_log_unavailable"}, 500
        twin = None
        if request.remote_addr in ("127.0.0.1", mac):
            try:
                twin = json.loads(voice_data("/twin"))
            except (OSError, ValueError):
                pass
        else:
            result.pop("commands")
        return dict(result, twin=twin, storage="sqlite", http_stack="flask")

    @app.get("/snapshot/<frame_id>")
    def snapshot(frame_id):
        if request.remote_addr not in ("127.0.0.1", mac):
            return {"error": "페이지를 찾을 수 없어."}, 404
        if len(frame_id) != 32 or any(c not in "0123456789abcdef" for c in frame_id):
            return {"error": "no_snapshot"}, 404
        try:
            jpeg = voice_data("/snapshot/" + frame_id)
        except OSError:
            return {"error": "no_snapshot"}, 404
        return Response(jpeg, mimetype="image/jpeg")

    @app.errorhandler(404)
    def unknown_route(_):
        return {"error": "페이지를 찾을 수 없어."}, 404

    return app


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mac", required=True, type=IPv4Address)
    parser.add_argument("--phone", required=True, type=IPv4Address)
    args = parser.parse_args()
    store = Store()
    store.initialize()
    app = create_app(store, str(args.mac), str(args.phone))
    with create_server(app, "0.0.0.0", 8770) as server:
        print(f"TapPin monitor: http://{args.mac}:8770/", flush=True)
        server.serve_forever()


if __name__ == "__main__":
    main()
