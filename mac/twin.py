"""Predict the controller's axis-by-axis route without reading a busy serial port."""

from datetime import datetime, timezone
import re

READY = ("ready", "pen_cycle_complete", "home_complete")


def machine_pose(report):
    found = re.search(r"\|MPos:([^,]+),([^,]+),", report)
    return [float(n) for n in found.groups()] if found else None


def path(start, end, order):
    current = list(start)
    result = [current.copy()]
    for axis in order:
        if abs(current[axis] - end[axis]) > .05:
            current[axis] = round(end[axis], 3)
            result.append(current.copy())
    return result


def prediction(calibration, position, target):
    home, box, _, _, departure = calibration
    park = box[0]
    start = position or park
    if target == "home":
        # Firmware searches X before Y when neither endstop is already held.
        return {"start_mm": start, "aim_mm": home, "outbound": path(start, home, (0, 1)),
                "return": [], "home_mm": home, "box_mm": box}
    outbound = [start]
    if start == home and departure:
        released = [round(a+b,3) for a,b in zip(home,departure)]
        outbound += path(home,released,(1,0))[1:] + path(released,park,(0,1))[1:]
    outbound += path(park,target,(0,1))[1:]
    return {"start_mm": start, "aim_mm": target, "outbound": outbound,
            "return": path(target,park,(1,0)), "home_mm": home, "box_mm": box}


def stamp():
    return datetime.now(timezone.utc).isoformat()
