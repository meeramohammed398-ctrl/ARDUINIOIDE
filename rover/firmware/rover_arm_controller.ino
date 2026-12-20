/*
 * rover_arm_controller.ino
 * Bluetooth (HC-05 @ 9600) rover + 4-DOF servo arm for Arduino Uno R3.
 *
 * Drive (single char, instant):  F/f B/b L/l R/r  |  S/s/0 = stop
 * Arm   (newline-terminated):    S1:<0-180>\n .. S4:<0-180>\n  |  H\n = home (90 deg)
 *
 * Note: Servo.h uses Timer1 on the Uno, which disables analogWrite() on D9/D10.
 *       IN2 (D9) is only driven with digitalWrite(), so this is fine.
 * Disconnect the HC-05 TX/RX wires (D0/D1) while uploading a sketch.
 */

#include <Servo.h>

// ---------------- Pinout (do not change) ----------------
const uint8_t IN1 = 8;    // Left Motor A
const uint8_t IN2 = 9;    // Left Motor B
const uint8_t IN3 = 12;   // Right Motor A
const uint8_t IN4 = A2;   // Right Motor B

const uint8_t SERVO_BASE    = 4;
const uint8_t SERVO_JOINT2  = 5;
const uint8_t SERVO_JOINT3  = 6;
const uint8_t SERVO_GRIPPER = 7;

// ---------------- Settings ----------------
const unsigned long BAUD               = 9600;
const unsigned long DRIVE_TIMEOUT_MS   = 1200;  // watchdog
const unsigned long PENDING_S_TIMEOUT  = 20;    // ms to decide "S" (stop) vs "S1:.."
const unsigned long LINE_TIMEOUT_MS    = 250;   // drop half-received lines
const uint8_t       HOME_ANGLE         = 90;
const uint8_t       LINE_MAX           = 12;

Servo servos[4];
const uint8_t servoPins[4] = { SERVO_BASE, SERVO_JOINT2, SERVO_JOINT3, SERVO_GRIPPER };
int servoAngle[4] = { HOME_ANGLE, HOME_ANGLE, HOME_ANGLE, HOME_ANGLE };

// Drive state
bool isMoving = false;
unsigned long lastCmdTime = 0;

// Parser state
enum ParseState : uint8_t { IDLE, PENDING_S, IN_LINE };
ParseState pstate = IDLE;
char lineBuf[LINE_MAX + 1];
uint8_t lineLen = 0;
unsigned long stateStart = 0;

// ---------------- Motors ----------------
void setMotors(uint8_t a, uint8_t b, uint8_t c, uint8_t d) {
  digitalWrite(IN1, a);
  digitalWrite(IN2, b);
  digitalWrite(IN3, c);
  digitalWrite(IN4, d);
}

void stopMotors() {
  setMotors(LOW, LOW, LOW, LOW);
  isMoving = false;
}

void forward()   { setMotors(HIGH, LOW, HIGH, LOW); isMoving = true; }
void backward()  { setMotors(LOW, HIGH, LOW, HIGH); isMoving = true; }
void turnLeft()  { setMotors(LOW, HIGH, HIGH, LOW); isMoving = true; }
void turnRight() { setMotors(HIGH, LOW, LOW, HIGH); isMoving = true; }

// Returns true if c was a drive command (other than 'S'/'s', handled separately).
bool handleDriveChar(char c) {
  switch (c) {
    case 'F': case 'f': forward();    break;
    case 'B': case 'b': backward();   break;
    case 'L': case 'l': turnLeft();   break;
    case 'R': case 'r': turnRight();  break;
    case '0':           stopMotors(); break;
    default: return false;
  }
  lastCmdTime = millis();
  return true;
}

void driveStop() {
  stopMotors();
  lastCmdTime = millis();
}

// ---------------- Servos ----------------
void moveServo(uint8_t idx, int angle) {
  if (idx > 3) return;
  angle = constrain(angle, 0, 180);
  if (angle != servoAngle[idx]) {
    servoAngle[idx] = angle;
    servos[idx].write(angle);
  }
}

void homeServos() {
  for (uint8_t i = 0; i < 4; i++) {
    servoAngle[i] = HOME_ANGLE;
    servos[i].write(HOME_ANGLE);
  }
}

// ---------------- Line commands ----------------
void resetLine() {
  lineLen = 0;
  lineBuf[0] = '\0';
  pstate = IDLE;
}

void executeLine() {
  lineBuf[lineLen] = '\0';

  if (lineLen == 1 && (lineBuf[0] == 'H' || lineBuf[0] == 'h')) {
    homeServos();
  } else if (lineLen >= 4 && (lineBuf[0] == 'S' || lineBuf[0] == 's') &&
             lineBuf[1] >= '1' && lineBuf[1] <= '4' && lineBuf[2] == ':') {
    // Parse digits manually (no atoi on garbage)
    int val = 0;
    bool ok = false;
    for (uint8_t i = 3; i < lineLen; i++) {
      char d = lineBuf[i];
      if (d < '0' || d > '9') { ok = false; break; }
      val = val * 10 + (d - '0');
      ok = true;
      if (val > 999) break;
    }
    if (ok) moveServo(lineBuf[1] - '1', val);
  }
  resetLine();
}

void appendLine(char c) {
  if (lineLen < LINE_MAX) {
    lineBuf[lineLen++] = c;
  } else {
    resetLine();  // overflow: discard
  }
}

// ---------------- Parser (non-blocking) ----------------
void processChar(char c) {
  switch (pstate) {
    case IDLE:
      if (c == '\n' || c == '\r' || c == ' ') return;
      if (c == 'S' || c == 's') {           // could be stop OR start of "S1:.."
        lineLen = 0;
        appendLine(c);
        pstate = PENDING_S;
        stateStart = millis();
        return;
      }
      if (c == 'H' || c == 'h') {           // home, waits for newline
        lineLen = 0;
        appendLine(c);
        pstate = IN_LINE;
        stateStart = millis();
        return;
      }
      handleDriveChar(c);                   // unknown chars are ignored
      return;

    case PENDING_S:
      if (c >= '1' && c <= '4') {           // servo command
        appendLine(c);
        pstate = IN_LINE;
        stateStart = millis();
        return;
      }
      // Anything else: the 'S' was a stop command
      resetLine();
      driveStop();
      processChar(c);                       // handle the new char normally
      return;

    case IN_LINE:
      if (c == '\n' || c == '\r') {
        executeLine();
        return;
      }
      if ((c >= '0' && c <= '9') || c == ':') {
        appendLine(c);
        return;
      }
      // Unexpected char mid-line: drop the line, treat char as fresh input
      resetLine();
      processChar(c);
      return;
  }
}

void checkTimeouts() {
  unsigned long now = millis();

  if (pstate == PENDING_S && now - stateStart >= PENDING_S_TIMEOUT) {
    resetLine();
    driveStop();                            // lone 'S' = stop
  } else if (pstate == IN_LINE && now - stateStart >= LINE_TIMEOUT_MS) {
    resetLine();                            // incomplete line, drop it
  }

  // Drive watchdog (servos are NOT touched)
  if (isMoving && now - lastCmdTime >= DRIVE_TIMEOUT_MS) {
    stopMotors();
  }
}

// ---------------- Arduino ----------------
void setup() {
  pinMode(IN1, OUTPUT);
  pinMode(IN2, OUTPUT);
  pinMode(IN3, OUTPUT);
  pinMode(IN4, OUTPUT);
  stopMotors();

  for (uint8_t i = 0; i < 4; i++) {
    servos[i].write(HOME_ANGLE);            // set pulse before attach = no twitch
    servos[i].attach(servoPins[i]);
  }
  homeServos();

  Serial.begin(BAUD);
  lastCmdTime = millis();
  resetLine();
}

void loop() {
  while (Serial.available() > 0) {
    processChar((char)Serial.read());
  }
  checkTimeouts();
}
