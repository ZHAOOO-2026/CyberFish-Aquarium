# CyberFish Aquarium

ESP32-C3 + 240×240 ST7789 cyber aquarium firmware and Android companion app.

## Repository layout

- `firmware/idf_project/` — ESP-IDF firmware (ESP-IDF 6.x, ESP32-C3)
- `android_app/` — Android Studio project
- `docs/` — product and display troubleshooting notes

## Firmware wiring

| ST7789 | ESP32-C3 SuperMini |
|---|---|
| VCC | 3V3 |
| GND | GND |
| SCL / SCK | GPIO4 |
| SDA / MOSI | GPIO6 |
| CS | GPIO7 |
| DC / A0 | GPIO5 |
| RES / RST | GPIO3 |
| BL / LED | GPIO10 |

The panel is configured for 240×240 pixels. `SDA` on this display is SPI MOSI, not I²C.

## Build and flash

Open an ESP-IDF PowerShell, then run:

```powershell
cd firmware\idf_project
idf.py set-target esp32c3
idf.py build
idf.py -p COM3 flash monitor
```

The ESP32-C3 module used here has 4 MB flash. The project partition table is configured for 4 MB.

## Android

Open `android_app/` in Android Studio and run the `app` configuration on an Android device. The app syncs aquarium species and controls over BLE.

## Aquarium species artwork

The same transparent kawaii anime sprite set is used by the firmware and the fish market previews. Species IDs 0–14 map to copperband butterflyfish, royal gramma, foxface rabbitfish, emperor angelfish, red sea butterflyfish, lionfish, pufferfish, blacktip reef shark, blue-green damselfish, moray eel, moon jellyfish, seahorse, cleaner shrimp, clownfish, and blue tang. Each species keeps its own silhouette and colors; the firmware mirrors the sprite for left-facing swims and pulses the jellyfish sprite.

The generated RGBA source atlas is in `firmware/assets/fish_sprite_atlas.png`. To rebuild the compact RGB565+alpha firmware header and Android preview PNGs, run `python tools/build_fish_assets.py` from the repository root.
