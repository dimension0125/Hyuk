#include <Arduino.h>
#include <Preferences.h>

constexpr uint8_t servoPin = 7;
constexpr uint8_t pwmBits = 14;
constexpr uint16_t minPulse = 1000;
constexpr uint16_t maxPulse = 2000;
constexpr uint32_t tapHoldMs = 350;

Preferences settings;
uint16_t upPulse = 0;
uint16_t downPulse = 0;
uint16_t activePulse = 0;
bool pwmOn = false;
bool tapPending = false;
uint32_t tapStartedAt = 0;
char line[32];
size_t used = 0;
bool overflow = false;

bool validPulse(long pulse) {
  return pulse >= minPulse && pulse <= maxPulse;
}

bool calibrated() {
  return validPulse(upPulse) && validPulse(downPulse) && upPulse != downPulse;
}

void stopServo() {
  tapPending = false;
  if (pwmOn) ledcDetach(servoPin);
  pwmOn = false;
  activePulse = 0;
  pinMode(servoPin, OUTPUT);
  digitalWrite(servoPin, LOW);
}

bool moveServo(uint16_t pulse) {
  if (!pwmOn && !ledcAttach(servoPin, 50, pwmBits)) {
    Serial.println("ERR GPIO7 PWM attach");
    return false;
  }
  pwmOn = true;
  const uint32_t duty = (uint32_t(pulse) * (1UL << pwmBits) + 10000) / 20000;
  if (!ledcWrite(servoPin, duty)) {
    stopServo();
    Serial.println("ERR GPIO7 PWM write");
    return false;
  }
  activePulse = pulse;
  return true;
}

void command(const char* input) {
  if (!strcmp(input, "?")) {
    Serial.printf("CoreXY PEN | UP=%u DOWN=%u PWM=%u | %s\n",
                  unsigned(upPulse), unsigned(downPulse), unsigned(activePulse),
                  calibrated() ? "READY" : "CALIBRATION REQUIRED");
    Serial.println("JOG <us>, SAVE UP, SAVE DOWN, UP, DOWN, TAP, STOP");
    return;
  }
  if (!strcmp(input, "STOP")) {
    stopServo();
    Serial.println("OK STOP");
    return;
  }
  if (tapPending) {
    Serial.println("ERR TAP busy");
    return;
  }
  if (!strncmp(input, "JOG ", 4)) {
    char* end;
    const long pulse = strtol(input + 4, &end, 10);
    if (*end != '\0' || !validPulse(pulse)) {
      Serial.println("ERR JOG range 1000-2000 us");
    } else if (moveServo(pulse)) {
      Serial.printf("OK JOG %ld\n", pulse);
    }
    return;
  }
  const bool saveUp = !strcmp(input, "SAVE UP");
  const bool saveDown = !strcmp(input, "SAVE DOWN");
  if (saveUp || saveDown) {
    uint16_t& pulse = saveUp ? upPulse : downPulse;
    if (!pwmOn || activePulse == (saveUp ? downPulse : upPulse)) {
      Serial.println("ERR jog to a distinct position before saving");
    } else if (settings.putUShort(saveUp ? "up" : "down", activePulse) == sizeof(activePulse)) {
      pulse = activePulse;
      Serial.printf("OK SAVE %s %u\n", saveUp ? "UP" : "DOWN", unsigned(pulse));
    } else {
      Serial.println("ERR saving calibration");
    }
    return;
  }
  const bool up = !strcmp(input, "UP");
  const bool down = !strcmp(input, "DOWN");
  const bool tap = !strcmp(input, "TAP");
  if (!up && !down && !tap) {
    Serial.println("ERR unknown command; send ?");
    return;
  }
  if (!calibrated()) {
    Serial.println("ERR CALIBRATION REQUIRED");
    return;
  }
  if (!moveServo(up ? upPulse : downPulse)) return;
  if (tap) {
    tapStartedAt = millis();
    tapPending = true;
  } else {
    Serial.println(up ? "OK UP" : "OK DOWN");
  }
}

void setup() {
  stopServo();
  Serial.begin(115200);
  if (settings.begin("corexy-pen", false)) {
    upPulse = settings.getUShort("up", 0);
    downPulse = settings.getUShort("down", 0);
  }
}

void loop() {
  if (tapPending && millis() - tapStartedAt >= tapHoldMs) {
    tapPending = false;
    if (moveServo(upPulse)) Serial.println("OK TAP");
  }
  while (Serial.available()) {
    const char c = Serial.read();
    if (c == '\n' || c == '\r') {
      line[used] = '\0';
      if (overflow) Serial.println("ERR command too long");
      else if (used) command(line);
      used = 0;
      overflow = false;
    } else if (used < sizeof(line) - 1) {
      line[used++] = c;
    } else {
      overflow = true;
    }
  }
}
