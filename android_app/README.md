# CyberFish Android Remote

Minimal native Android BLE controller for the ESP-IDF CyberFish firmware.

## Pair and use

1. Flash the matching ESP-IDF firmware. It advertises as `CyberFish`.
2. Open this folder in Android Studio and let Gradle sync.
3. Connect an Android phone over USB, enable USB debugging, and press Run. Android Studio installs the debug app.
4. Open the app, grant Nearby Devices/Bluetooth permission, tap **连接鱼缸**, and choose a scene.

The app uses a vertical, scrollable scene list to control the four scenes, starts/pauses/resets a 25-minute focus timer, and displays tomato tokens and fish count. A completed timer awards one token. **用 1 个番茄币兑换鱼** spends one token and adds one fish. The aquarium scene shows small multicolored fish, a turtle, crab, segmented mantis shrimp, seaweed, and bubbles. The device has no physical controls or status LED in V1.

## BLE protocol shared with firmware

- Device name: `CyberFish`
- Service UUID: `12345678-1234-5678-1234-56789abcdef0`
- Command characteristic: `12345678-1234-5678-1234-56789abcdef1` (write)
- Status characteristic: `12345678-1234-5678-1234-56789abcdef2` (read/notify)
- Commands are one-byte opcodes, except timer start which appends a little-endian uint16 duration in minutes.

| Opcode | Action |
|---:|---|
| 1 | Main menu |
| 2 | Aquarium |
| 3 | Fireworks |
| 4 | Particle heart |
| 5 | Start focus timer, followed by duration minutes (uint16 LE) |
| 6 | Pause/resume focus timer |
| 7 | Reset timer and return to menu |
| 8 | Redeem one tomato token for one fish |

Status notification is 10 bytes: scene, timer state, remaining seconds (uint32 LE), tomato tokens (uint16 LE), fish count (uint16 LE). Scene values are menu=0, aquarium=1, timer=2, fireworks=3, heart=4. Timer state values are idle=0, running=1, paused=2, done=3.

## Build note

This project requires Android Studio with Android SDK 35 and Gradle 8.9+ (Android Gradle Plugin 8.7.3). The current workspace did not have Android SDK or Gradle installed, so the APK must be built from Android Studio or a separately installed Android toolchain.
