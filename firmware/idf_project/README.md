# ESP-IDF firmware

ESP-IDF 6.1.1 firmware for ESP32-C3 SuperMini with a 240×240 ST7789 display. It renders a small aquarium population, bubbles, clock and BLE controls. The display transfer waits for each DMA completion before reusing its staging buffer.

## Build and flash

```powershell
idf.py set-target esp32c3
idf.py build
idf.py -p COM3 flash monitor
```

The board has 4 MB flash. Keep the project partition table and image flash size at 4 MB.

Display wiring and BLE protocol notes are documented in the top-level README and Android README.
