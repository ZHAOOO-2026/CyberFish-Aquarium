# CyberFish 3D 打印外壳

`CyberFish_Housing_Fusion360.py` 是 Autodesk Fusion 360 脚本。运行后会建立可编辑的外壳模型，并在此目录输出 STEP 与 STL。

## 当前默认值

- ST7789 模块 PCB：32 × 43.72 mm；屏幕有效区按 27.72 mm 方形开窗。
- ESP32-C3 SuperMini：板宽 18 mm、含 USB-C 的方向长度按 22.5 mm，Type-C 朝后开口。
- 棱镜：直角三角截面，两直角边各 30 mm，棱镜长度暂按 30 mm；三条定位边带 0.45 mm 装配余量。
- 外壳：68 × 62 × 22 mm；底部敞开，另有单独可拆底盖；显示屏从上方装入。

这些是常见通用件的起始值。打印前先用纸卡或低填充样件试装，再按 `P` 字典里的尺寸和间隙调整。

## 在 Fusion 360 里生成

1. 打开 Fusion 360，进入 **Utilities → Add-ins → Scripts and Add-ins**。
2. 在 **Scripts** 页点 `+`，选择本目录下的 `CyberFish_Housing_Fusion360.py`。
3. 选中脚本后点 **Run**。脚本会生成模型，并导出 `CyberFish_Housing.step` 与 `CyberFish_Housing.stl`。
4. 可在 Fusion 360 里继续修改后另存为 `.f3d`。

如果你的 ST7789 PCB 是另一种方向/尺寸，只改 `lcd_pcb_x` 和 `lcd_pcb_y`。棱镜卡槽按两条直角边和装配余量调整；USB-C 开口位于外壳后侧。

