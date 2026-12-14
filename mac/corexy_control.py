#!/usr/bin/env python3
"""Run a CoreXY job through the UNO (GRBL) and ESP32 (pen) USB ports."""

import argparse
from contextlib import ExitStack, contextmanager, suppress
import os
from pathlib import Path
import re
import select
import sys
import termios
import time
import tty


class ControllerError(Exception):
    pass


@contextmanager
def connect(port):
    fd = os.open(port, os.O_RDWR | os.O_NOCTTY | os.O_NONBLOCK)
    try:
        tty.setraw(fd)
        attrs = termios.tcgetattr(fd)
        attrs[4] = attrs[5] = termios.B115200
        termios.tcsetattr(fd, termios.TCSANOW, attrs)
        yield Serial(fd)
    finally:
        os.close(fd)


class Serial:
    def __init__(self, fd):
        self.fd = fd
        self.buffer = bytearray()

    def send(self, command):
        data = command.encode("ascii")
        if os.write(self.fd, data) != len(data):
            raise ControllerError("Incomplete serial write")

    def read_until(self, match, timeout):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            line_end = self.buffer.find(b"\n")
            if line_end >= 0:
                line = self.buffer[:line_end].decode("ascii", "replace").strip()
                del self.buffer[:line_end + 1]
                if line.startswith(("ERR", "error:", "ALARM:")):
                    raise ControllerError(line)
                if match(line):
                    return line
                continue
            if not select.select([self.fd], [], [], max(0, deadline - time.monotonic()))[0]:
                break
            chunk = os.read(self.fd, 4096)
            if not chunk:
                raise ControllerError("USB serial connection closed")
            self.buffer.extend(chunk)
        raise ControllerError("USB serial response timed out")


def load_job(path):
    """Jobs use absolute XY work coordinates in mm and standalone pen commands."""
    steps = []
    coordinate = r"-?\d{1,4}(?:\.\d{1,3})?"
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        words = line.partition("#")[0].upper().split()
        if not words:
            continue
        if words in (["UP"], ["DOWN"], ["TAP"]):
            steps.append((number, words[0]))
        elif len(words) == 3 and words[0] == "MOVE" and all(
            re.fullmatch(coordinate, value) for value in words[1:]
        ):
            steps.append((number, f"G1 X{words[1]} Y{words[2]} F300"))
        else:
            raise ControllerError(f"Line {number}: expected MOVE x y, UP, DOWN, or TAP")
    if not steps:
        raise ControllerError("Job contains no commands")
    return steps


def pen_status(pen):
    pen.send("?\n")
    return pen.read_until(lambda line: line.startswith("CoreXY PEN |"), 3)


def grbl_status(grbl):
    grbl.send("?")
    return grbl.read_until(lambda line: line.startswith("<") and line.endswith(">"), 3)


def wait_for_idle(grbl, timeout):
    deadline = time.monotonic() + timeout
    while True:
        report = grbl_status(grbl)
        state = report[1:-1].split("|", 1)[0]
        if state == "Idle":
            return
        if state != "Run":
            raise ControllerError(f"GRBL state is {state}")
        if time.monotonic() >= deadline:
            raise ControllerError("GRBL movement timed out")
        time.sleep(0.2)


def grbl_command(grbl, command):
    grbl.send(command + "\n")
    grbl.read_until(lambda line: line == "ok", 4)


def pen_command(pen, command):
    pen.send(command + "\n")
    pen.read_until(lambda line: line == f"OK {command}", 4)
    # The firmware acknowledges the pulse change; allow the horn time to travel.
    time.sleep(0.4)


def pen_tap_at(pen, pulse, hold_ms):
    command = f"JOG {pulse}"
    started = time.monotonic()
    try:
        pen.send(command + "\n")
        pen.read_until(lambda line: line == f"OK {command}", 0.25)
        time.sleep(max(0, hold_ms / 1000 - (time.monotonic() - started)))
    finally:
        pen_command(pen, "UP")


def run_job(grbl, pen, steps):
    if not pen_status(pen).endswith("| READY"):
        raise ControllerError("Calibrate the ESP32 with JOG, SAVE UP and SAVE DOWN first")
    wait_for_idle(grbl, 0)
    grbl_command(grbl, "G21 G90 G94")

    try:
        pen_command(pen, "UP")
        for number, step in steps:
            print(f"{number}  {step}", flush=True)
            if step.startswith("G1 "):
                grbl_command(grbl, step)
                wait_for_idle(grbl, 180)
            else:
                pen_command(pen, step)
        pen_command(pen, "UP")
    except (ControllerError, OSError, KeyboardInterrupt):
        with suppress(OSError, ControllerError):
            grbl.send("!")
        with suppress(OSError, ControllerError):
            pen.send("STOP\n")
        raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pen", required=True, help="ESP32 USB serial port")
    parser.add_argument("--uno", help="UNO USB serial port")
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--status", action="store_true", help="Read status without commanding motion")
    action.add_argument("--job", type=Path, help="Run a job using the current GRBL work origin")
    args = parser.parse_args()
    if args.job and not args.uno:
        parser.error("--job requires --uno")
    if args.uno and os.path.realpath(args.uno) == os.path.realpath(args.pen):
        parser.error("UNO and ESP32 must use different USB ports")

    try:
        steps = load_job(args.job) if args.job else []
        with ExitStack() as stack:
            grbl = stack.enter_context(connect(args.uno)) if args.uno else None
            pen = stack.enter_context(connect(args.pen))
            if grbl:
                time.sleep(2)  # Opening an UNO serial port can reset the board.
            if args.status:
                print(pen_status(pen))
                if grbl:
                    print(grbl_status(grbl))
            else:
                run_job(grbl, pen, steps)
                print("Job completed")
    except (ControllerError, OSError, UnicodeError) as error:
        print(error, file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
