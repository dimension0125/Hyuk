"""Read a specifically authorized Android touchscreen through USB debugging."""

from contextlib import suppress
from pathlib import Path
import re
import subprocess
from threading import Lock, Thread
from time import monotonic


class TouchSensor:
    def __init__(self, serial, device):
        if not re.fullmatch(r"[\w.:-]{1,100}", serial) or not re.fullmatch(r"/dev/input/event[0-9]+", device):
            raise ValueError("ADB 기기 ID와 터치 입력 장치 경로를 확인해.")
        adb_path = Path.home() / "Library/Android/sdk/platform-tools/adb"
        base = [str(adb_path) if adb_path.exists() else "adb", "-s", serial, "shell", "getevent"]
        info = subprocess.run([*base, "-lp", device], capture_output=True, text=True, check=True, timeout=6)
        self.limits = []
        for axis in ("X", "Y"):
            found = re.search(rf"ABS_MT_POSITION_{axis}\s*:.*?min\s+(-?\d+),\s+max\s+(-?\d+)", info.stdout)
            if not found or int(found[1]) >= int(found[2]):
                raise ValueError("이 입력 장치에서 터치 좌표 범위를 확인하지 못했어.")
            self.limits.append(tuple(int(n) for n in found.groups()))
        self.process = subprocess.Popen([*base, "-l", device], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                        text=True, bufsize=1)
        self.lock = Lock()
        self.open = False
        self.points = []
        self.verified = set()
        self.display = None
        Thread(target=self.listen, daemon=True, name="tappin-android-touch").start()

    def listen(self):
        position = [None,None]
        slots = set()
        slot = 0
        new_down = False
        for line in self.process.stdout:
            fields = line.split()
            if len(fields)<3:
                continue
            event,value = fields[-2:]
            if event == "ABS_MT_SLOT":
                slot = int(value,16)
            elif event == "ABS_MT_TRACKING_ID":
                if value in ("ffffffff","-1"):
                    slots.discard(slot)
                else:
                    slots.add(slot)
                    new_down = True
                    position = [None,None]
            elif event in ("ABS_MT_POSITION_X","ABS_MT_POSITION_Y"):
                position[event.endswith("Y")] = int(value,16)
            elif event == "SYN_REPORT" and new_down and None not in position:
                new_down = False
                if len(slots)==1:
                    with self.lock:
                        if self.open and len(self.points)<20:
                            self.points.append((monotonic(),tuple(position)))

    def arm(self):
        with self.lock:
            self.points = []
            self.open = True

    def disarm(self):
        with self.lock:
            self.open = False
            return self.points.copy()

    def pixel(self, samples, window, size):
        if not window or not size or self.process.poll() is not None:
            return None
        matches = [point for at,point in samples if window[0]-.04 <= at <= window[1]+.3]
        if len(matches)!=1:
            return None
        raw=matches[0]
        return [round((p-lo)/(hi-lo)*(n-1),1) for p,(lo,hi),n in zip(raw,self.limits,size)]

    def verify(self, color, size, pixel, instrumented):
        if self.display != tuple(size):
            self.display = tuple(size)
            self.verified.clear()
        if pixel is not None and all(abs(a-b)<=15 for a,b in zip(pixel,instrumented)):
            self.verified.add(color)
        elif pixel is not None:
            self.verified.clear()

    def active_for(self, size):
        return self.display == tuple(size) and self.verified == {"blue","green","red"}

    def close(self):
        with suppress(OSError, subprocess.TimeoutExpired):
            self.process.terminate()
            self.process.wait(timeout=2)
