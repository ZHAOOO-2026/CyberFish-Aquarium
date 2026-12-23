# CyberFish ESP-IDF firmware

Built with ESP-IDF 6.1.1, LVGL 9.6, and Espressif's LVGL port. It drives the ST7789 with a vertically scrollable retro-phone menu, advertises as `CyberFish` over BLE, supports scene/timer commands, and persists tomato tokens and fish count in NVS. Aquarium sprites are intentionally small and include multicolored fish, turtle, crab, mantis shrimp, seaweed, and bubbles. No IMU, SD card, physical controls, or extra LED is used.

## Wiring

ST7789: VCC to 3V3, GND to GND, SCK to GPIO4, MOSI/SDA to GPIO6, CS to GPIO7, DC to GPIO5, RST to GPIO3, BL to GPIO10. No IMU, SD card, or external button is used in this version.

## Build and flash

Use an ESP-IDF PowerShell terminal. From this folder run the commands separately:

```powershell
idf.py set-target esp32c3
idf.py build
idf.py -p COM3 flash monitor
```

Change COM3 if the board is on another port. The BLE device name is `CyberFish`. The Android app in the sibling `android_app` folder uses the same three UUIDs and byte protocol described there.

The first Bluetooth-enabled build takes longer because ESP-IDF compiles NimBLE and controller components.
