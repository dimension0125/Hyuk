"""Estimate bounded target offsets from repeatable pen contacts."""

from collections import deque
from math import hypot
from statistics import median

COLORS = ("blue", "green", "red")
MAX_OFFSET_MM = 1.0
SAMPLES_PER_COLOR = 3


def det(a, b):
    return a[0] * b[1] - a[1] * b[0]


def delta(a, b):
    return a[0] - b[0], a[1] - b[1]


class TouchCalibration:
    def __init__(self, targets, box):
        self.targets = targets
        self.box = box
        self.layout = None
        self.samples = {}
        self.offsets = {}

    def set_layout(self, layout):
        if layout != self.layout:
            self.layout = layout
            self.samples.clear()
            self.offsets.clear()
            return True
        return False

    def record(self, target, touch):
        if self.offsets or target not in self.targets or touch.get("layout") != self.layout:
            return
        origin = self.layout["origin"]
        point = (touch["x_px"] - origin["x"], touch["y_px"] - origin["y"])
        if not (0 <= point[0] <= self.layout["width"] and 0 <= point[1] <= self.layout["height"]):
            return
        points = self.samples.setdefault(target, deque(maxlen=SAMPLES_PER_COLOR))
        points.append(point)
        if not all(len(self.samples.get(color, ())) == SAMPLES_PER_COLOR for color in COLORS):
            return

        pixel = {color: tuple(median(axis) for axis in zip(*self.samples[color])) for color in COLORS}
        if any(hypot(*delta(p, pixel[color])) > 20 for color in COLORS for p in self.samples[color]):
            return
        a, b, c = COLORS
        dx, dy = delta(pixel[b], pixel[a]), delta(pixel[c], pixel[a])
        area = det(dx, dy)
        if abs(area) < 1000 or abs(area) < 0.2 * hypot(*dx) * hypot(*dy):
            return
        mx, my = delta(self.targets[b], self.targets[a]), delta(self.targets[c], self.targets[a])
        for button in self.layout["targets"]:
            color = button["id"]
            center = ((button["left"] + button["right"]) / 2, (button["top"] + button["bottom"]) / 2)
            error = delta(center, pixel[color])
            u, v = det(error, dy) / area, det(dx, error) / area
            correction = [u * a + v * b for a, b in zip(mx, my)]
            scale = 0.999 / max(MAX_OFFSET_MM, hypot(*correction))
            self.offsets[color] = [
                round(max(min(lo, hi), min(max(lo, hi), coordinate + step * scale)) - coordinate, 3)
                for lo, hi, coordinate, step in zip(*self.box, self.targets[color], correction)
            ]
