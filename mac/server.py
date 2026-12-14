"""Serve the Hyuk demonstration and receive robot commands."""
import argparse
import json
from threading import Thread
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from demo import BUTTON_TARGETS, MockRobot, run

COLORS = {"red": "빨간색", "blue": "파란색", "green": "초록색"}


class Handler(BaseHTTPRequestHandler):
    robot = None
    live_origin = None
    live_client = None

    def do_GET(self):
        if self.path.split("?", 1)[0] != "/":
            self.reply(404, {"error": "unknown_route"})
            return
        page = Path(__file__).with_name("index.html").read_bytes()
        page = page.replace(b"__MODE__", b"live" if self.robot else b"simulation")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(page)))
        self.end_headers()
        self.wfile.write(page)

    def reply(self, status, body):
        encoded = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def payload(self, max_length=1024):
        self.connection.settimeout(3)
        length = int(self.headers.get("Content-Length", "0"))
        if not 1 <= length <= max_length:
            raise ValueError
        payload = json.loads(self.rfile.read(length))
        if not isinstance(payload, dict):
            raise ValueError
        return payload

    def do_POST(self):
        if self.path == "/home" and self.robot:
            self.run_live(self.robot.home_machine)
            return
        if self.path != "/tap":
            self.reply(404, {"error": "unknown_route"})
            return
        try:
            payload = self.payload()
        except (ValueError, TimeoutError):
            self.reply(400, {"error": "expected_json_target"})
            return
        target = payload.get("target")
        if not isinstance(target, str) or target not in COLORS:
            self.reply(400, {"error": "unknown_target"})
            return
        if self.robot:
            def tap():
                self.robot.tap(target)
                return {"mode": "live", "target": target, "status": "pen_cycle_complete"}

            self.run_live(tap)
            return
        color = COLORS[target]
        run(MockRobot("ok"), [(color, BUTTON_TARGETS[color])])
        self.reply(200, {"mode": "simulation", "target": target, "status": "simulated"})

    def run_live(self, action):
        from .hardware import control

        if (self.client_address[0] != self.live_client
                or self.headers.get("Origin") != self.live_origin
                or self.headers.get_content_type() != "application/json"):
            self.reply(403, {"error": "시연용 아이폰에서 이 페이지를 열어 줘."})
            return
        try:
            result = action()
        except (ValueError, OSError, control.ControllerError) as error:
            self.reply(409, {"error": str(error)})
        else:
            self.reply(200, result)


class Admin(Handler):
    def do_GET(self):
        self.reply(404, {"error": "unknown_route"})

    def do_POST(self):
        from .hardware import control

        if self.path != "/control":
            self.reply(404, {"error": "unknown_route"})
            return
        if self.headers.get("Origin") or self.headers.get_content_type() != "application/json":
            self.reply(403, {"error": "Local terminal JSON requests only"})
            return
        try:
            self.reply(200, self.robot.admin(self.payload(), COLORS))
        except (ValueError, KeyError, TypeError, OSError, control.ControllerError) as error:
            self.reply(409, {"error": str(error)})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--uno")
    parser.add_argument("--pen")
    parser.add_argument("--live-client")
    parser.add_argument("--held-y-home", "--held-contact-home", action="store_true",
                        help="Test homing with one switch already pressed; requires matching UNO firmware")
    parser.add_argument("--positioning-trial", action="store_true",
                        help="Enable guarded local jogs with the matching UNO firmware")
    parser.add_argument("--continuous-trial", action="store_true",
                        help="Enable axis-by-axis homing and continuous jogs with V8 firmware")
    args = parser.parse_args()
    if args.uno or args.pen or args.held_y_home or args.positioning_trial or args.continuous_trial:
        if not (args.uno and args.pen and args.live_client):
            parser.error("--uno, --pen and --live-client are required together")
        from .hardware import Robot

        Handler.robot = Robot(args.uno, args.pen, held_y_home=args.held_y_home,
                              positioning_trial=args.positioning_trial,
                              continuous_trial=args.continuous_trial)
        Handler.live_origin = f"http://{args.host}:{args.port}"
        Handler.live_client = args.live_client
        admin = ThreadingHTTPServer(("127.0.0.1", 8766), Admin)
        Thread(target=admin.serve_forever, daemon=True).start()
    with ThreadingHTTPServer((args.host, args.port), Handler) as server:
        print(f"Hyuk {'live' if Handler.robot else 'simulation'}: http://{args.host}:{args.port}/", flush=True)
        server.serve_forever()
