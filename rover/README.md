# Rover + 4-DOF Arm — Bluetooth Controller

## Contents
- `firmware/rover_arm_controller.ino` — Arduino Uno R3 sketch (needs only the built-in `Servo` library)
- `android-app/` — Android Gradle project (Java, AppCompat only, minSdk 23, targetSdk 35)
- `.github/workflows/build-apk.yml` — builds the APK on GitHub Actions

## Build the APK
**Android Studio:** File > Open > `android-app/` > Build > Build APK(s).
**Command line** (JDK 17+ and Android SDK installed, `ANDROID_HOME` set):
```
cd android-app
./gradlew assembleDebug
```
Output: `android-app/app/build/outputs/apk/debug/app-debug.apk`

**GitHub:** push this folder to a repo > Actions tab > "Build debug APK" > download the artifact.

## Upload firmware
1. Unplug HC-05 TX/RX from D0/D1 (they share USB serial).
2. Arduino IDE > Board: Arduino Uno > Upload.
3. Reconnect HC-05. Servos go to 90° on boot — mount the horns now.

## Protocol (9600 baud)
| Command | Action |
|---|---|
| `F` `B` `L` `R` (any case) | Drive (instant) |
| `S` / `s` / `0` | Stop motors |
| `S1:<0-180>\n` .. `S4:<0-180>\n` | Base / Joint 2 / Joint 3 / Gripper |
| `H\n` | All servos to 90° |

Drive watchdog: motors stop if no drive command for 1200 ms. Servos are untouched.

## Wiring
**Power (12V LiPo)**
- LiPo + → L298N 12V and Buck IN+
- LiPo − → L298N GND and Buck IN−
- L298N 5V out → Arduino 5V (5V jumper ON, do not use Vin)
- Buck OUT+ (5–6V) → all servo red wires
- Buck OUT− → all servo brown/black wires AND Arduino GND

**L298N:** ENA/ENB jumpers on · IN1→D8 · IN2→D9 · IN3→D12 · IN4→A2

**HC-05:** VCC→5V · GND→GND · TX→D0 · RX→D1 via 1kΩ/2kΩ divider

**Servos (signal):** Base→D4 · Joint 2→D5 · Joint 3→D6 · Gripper→D7
