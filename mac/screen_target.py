"""Recognize visible labels and map verified screen pixels to millimeters."""

from collections import deque
from math import hypot, isfinite
from pathlib import Path
import json
import re
from statistics import median
import subprocess
from threading import Lock
import unicodedata

from .touch_monitor import BACKUP

COLORS = ("blue", "green", "red")
RUNTIME = BACKUP / "tappin-runtime"
OCR = Path(__file__).with_name("screen_ocr.swift")
OCR_BIN = RUNTIME / "screen-ocr"
compile_lock = Lock()


def normalize(text):
    return "".join(c for c in unicodedata.normalize("NFKC", text).casefold() if c.isalnum())


def identify(regions, label):
    expected = normalize(label)
    if not 1 <= len(expected) <= 40:
        raise ValueError("누를 버튼에 적힌 이름을 말해 줘.")
    matching = [row for row in regions if normalize(row["text"]) == expected]
    if len(matching) != 1:
        raise ValueError("같은 이름이 여러 곳에 보여." if matching else "화면에서 정확히 일치하는 글자를 못 찾았어.")
    match = matching[0]
    if match["confidence"] < .5:
        raise ValueError("화면의 글자가 또렷하게 인식되지 않았어.")
    x, y, width, height = match["bounds"]
    if not (0 <= x < x + width <= 1 and 0 <= y < y + height <= 1):
        raise ValueError("버튼이 화면 가장자리에 잘려 있어.")
    return [x + width / 2, y + height / 2]


def prepare_ocr():
    with compile_lock:
        if not OCR_BIN.exists() or OCR_BIN.stat().st_mtime < OCR.stat().st_mtime:
            RUNTIME.mkdir(exist_ok=True)
            subprocess.run(["/usr/bin/swiftc", "-module-cache-path", str(RUNTIME / "swift-cache"),
                            str(OCR), "-o", str(OCR_BIN)],
                           capture_output=True, check=True, timeout=90)


def read_frame(frame, key):
    if not isinstance(frame, str) or not re.fullmatch(r"[A-Za-z0-9+/]+={0,2}", frame):
        raise ValueError("화면 이미지를 읽을 수 없어.")
    request = json.dumps({"frame": frame, "key": key}).encode()
    try:
        prepare_ocr()
        output = subprocess.run([str(OCR_BIN)], input=request, capture_output=True, check=True, timeout=8)
        return json.loads(output.stdout)
    except (OSError, subprocess.SubprocessError) as error:
        raise ValueError("맥에서 캡처 이미지를 읽지 못했어.") from error


def dimensions(value):
    if (not isinstance(value, list) or len(value) != 2
            or any(type(n) is not int or not 320 <= n <= 5000 for n in value)
            or value[0] > value[1]):
        raise ValueError("거치한 휴대폰을 세로로 놓고 전체 화면을 공유해 줘.")
    return tuple(value)


def subtract(a, b):
    return a[0]-b[0], a[1]-b[1]


def cross(a, b):
    return a[0]*b[1] - a[1]*b[0]


class ScreenCalibration:
    def __init__(self):
        self.samples = {}
        self.size = None
        self.external = {}

    def clear(self):
        self.samples.clear()
        self.external.clear()
        self.size = None

    def record(self, size, target, pixel, machine):
        if target not in COLORS or not size:
            return
        if not all(0 <= p <= limit for p, limit in zip(pixel, size)):
            return
        if self.size != size:
            self.clear()
            self.size = size
        samples = self.samples.setdefault(target, deque(maxlen=3))
        samples.append((pixel, machine))

    def counts(self):
        return {color: len(self.samples.get(color, ())) for color in COLORS}

    def resolve(self, size, point):
        if size != self.size or min(self.counts().values()) < 3:
            raise ValueError("혁 실험 화면에서 각 색을 로봇으로 3번씩 눌러 화면 좌표를 먼저 보정해 줘.")
        pixels, machines = [], []
        for color in COLORS:
            samples = self.samples[color]
            pixel_center = tuple(median(axis) for axis in zip(*(pair[0] for pair in samples)))
            machine_center = tuple(median(axis) for axis in zip(*(pair[1] for pair in samples)))
            if any(hypot(*subtract(p, pixel_center)) > 18 or hypot(*subtract(m,machine_center)) > .2
                   for p,m in samples):
                raise ValueError("화면 보정점이 흔들렸어. 폰을 고정하고 각 색을 다시 눌러 줘.")
            pixels.append(pixel_center)
            machines.append(machine_center)
        dx, dy = subtract(pixels[1], pixels[0]), subtract(pixels[2], pixels[0])
        determinant = cross(dx, dy)
        if abs(determinant) < max(1000, .2 * hypot(*dx) * hypot(*dy)):
            raise ValueError("화면 보정점이 한쪽에 몰려 좌표를 계산할 수 없어.")
        relative = subtract(point, pixels[0])
        u,v = cross(relative,dy)/determinant, cross(dx,relative)/determinant
        if min(u,v,1-u-v) < .005:
            raise ValueError("이 버튼은 세 기준점 사이에서 검증한 영역을 벗어나.")
        result = [round(a+u*(b-a)+v*(c-a),3) for a,b,c in zip(*machines)]
        if not all(isfinite(n) for n in result):
            raise ValueError("기계 좌표를 계산하지 못했어.")
        return result

    def record_feedback(self, label, target, sent_px, actual):
        if hypot(*subtract(actual,target)) > 32:
            return
        key = normalize(label)
        if key not in self.external and len(self.external) >= 32:
            self.external.pop(next(iter(self.external)))
        samples = self.external.setdefault(key, deque(maxlen=3))
        if samples and hypot(*subtract(samples[-1][0],target)) > 24:
            samples.clear()
        samples.append((target,subtract(actual,sent_px)))

    def corrected(self, size, label, target):
        baseline = self.resolve(size,target)
        samples = self.external.get(normalize(label), ())
        if len(samples) < 3 or any(hypot(*subtract(p,target))>24 for p,_ in samples):
            return target, baseline, [0,0]
        bias = [median(axis) for axis in zip(*(error for _,error in samples))]
        if hypot(*bias)<3 or any(hypot(*subtract(error,bias))>12 for _,error in samples):
            return target, baseline, [0,0]
        change = [a-b for a,b in zip(target,bias)]
        try:
            candidate = self.resolve(size,change)
        except ValueError:
            return target,baseline,[0,0]
        scale = min(1, .995/max(.995,hypot(*subtract(candidate,baseline))))
        point = [a+scale*(b-a) for a,b in zip(target,change)]
        command = self.resolve(size,point)
        return point, command, [round(b-a,3) for a,b in zip(baseline,command)]
