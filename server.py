"""Receive app tap requests and run the robot simulation."""
import argparse
import json
from http.server import BaseHTTPRequestHandler, HTTPServer

from demo import BUTTON_TARGETS, MockRobot, run

COLORS = {"red": "빨간색", "blue": "파란색", "green": "초록색"}


class Handler(BaseHTTPRequestHandler):
    def reply(self, status, body):
        encoded = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(encoded)))
        self.end_headers()
        self.wfile.write(encoded)

    def do_POST(self):
        if self.path != "/tap":
            self.reply(404, {"error": "unknown_route"})
            return
        try:
            self.connection.settimeout(3)
            length = int(self.headers.get("Content-Length", "0"))
            if not 1 <= length <= 1024:
                raise ValueError
            payload = json.loads(self.rfile.read(length))
            if not isinstance(payload, dict) or not isinstance(payload.get("target"), str):
                raise ValueError
        except (ValueError, TimeoutError):
            self.reply(400, {"error": "expected_json_target"})
            return
        target = payload["target"]
        if target not in COLORS:
            self.reply(400, {"error": "unknown_target"})
            return
        color = COLORS[target]
        run(MockRobot("ok"), [(color, BUTTON_TARGETS[color])])
        self.reply(200, {"mode": "simulation", "target": target, "status": "simulated"})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    with HTTPServer((args.host, args.port), Handler) as server:
        print(f"Simulation server: http://{args.host}:{args.port}/tap", flush=True)
        server.serve_forever()
