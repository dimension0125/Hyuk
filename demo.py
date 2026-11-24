"""Offline rehearsal of two CoreXY taps. Coordinates are placeholders in mm."""
import argparse
import re
from dataclasses import dataclass
from math import dist

BUTTON_TARGETS = {"빨간색": (150.0, 180.0), "파란색": (190.0, 240.0), "초록색": (170.0, 210.0)}


def target_from_command(command):
    match = re.fullmatch(r"(빨간색|파란색|초록색)\s*버튼\s*(?:을\s*)?눌러\s*(?:줘|주세요)[.!?]?", command.strip())
    if not match:
        raise ValueError("지원 명령 예: 빨간색 버튼 눌러 줘")
    color = match.group(1)
    return color, BUTTON_TARGETS[color]


@dataclass
class MockRobot:
    fault: str
    status: int = 0
    target: tuple[float, float] = (0.0, 0.0)

    def pen_up(self):
        print("펜 상승 확인")

    def move(self, target):
        self.target = target
        self.status = 0
        print(f"G1 X{target[0]} Y{target[1]} → ok (접수)")

    def poll(self):
        self.status += 1
        if self.status == 1:
            return "Idle", (0.0, 0.0)
        if self.fault == "move-timeout" or self.status == 2:
            return "Run", (0.0, 0.0)
        return "Idle", self.target

    def tap(self, button):
        print(f"{button} 터치 명령")

    def poll_pen_up(self):
        return self.fault != "pen-timeout"


def run(robot, targets):
    robot.pen_up()
    for button, target in targets:
        robot.move(target)
        for _ in range(5):
            state, position = robot.poll()
            print(f"  새 상태: {state} {position}")
            if state == "Idle" and dist(position, target) <= 0.1:
                break
        else:
            raise TimeoutError("XY 이동 완료 시간초과")
        robot.tap(button)
        for _ in range(5):
            if robot.poll_pen_up():
                print(f"{button} 터치 후 펜 상승 확인")
                break
        else:
            raise TimeoutError("터치 후 펜 상승 시간초과")
    print("모의 실행 완료")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scenario", choices=("ok", "move-timeout", "pen-timeout"), default="ok")
    parser.add_argument("--command", help="앱 음성 인식 결과를 텍스트로 전달")
    args = parser.parse_args()
    try:
        targets = (target_from_command(args.command),) if args.command is not None else [(color, BUTTON_TARGETS[color]) for color in ("빨간색", "파란색")]
        run(MockRobot(args.scenario), targets)
    except ValueError as error:
        parser.error(str(error))
    except TimeoutError as error:
        print(f"중단: {error}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
