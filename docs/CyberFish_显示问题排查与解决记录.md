# CyberFish 鱼缸显示问题排查与解决记录

日期：2026-12-21  
硬件：ESP32-C3 SuperMini、1.54 英寸 ST7789 SPI 屏、三棱镜  
工程：ESP-IDF 6.1.1 + LVGL 9.6

## 1. 最初遇到的问题

开发过程中先后出现过几类不同问题，表面上都像“屏幕没反应”，但原因并不相同：

1. 在 IDF PowerShell 里执行 `idf.py build`，提示找不到 `CMakeLists.txt`，路径落在 `C:\Windows\System32`。
2. 解压工程后，`idf.py set-target` 提示 build 目录不像 CMake build，拒绝自动清理。
3. IDF Component Manager 提示 `espressif/esp_lcd_st7789` 找不到。
4. 固件成功烧录后屏幕黑屏，串口看到 ROM 和 bootloader 启动日志，最后有 `app_main()` 与 `app_main() returned`。
5. 屏幕曾出现花屏/显示不稳定。
6. 增加 Wi-Fi、时间等功能后，固件体积超过原来 1 MB 的 App 分区。
7. 三棱镜下背景显得像一整块不透明的水色画布，悬浮效果不明显。

这些问题分别属于工程目录、组件依赖、程序运行流程、SPI 信号质量、Flash 分区和屏幕能力边界，不能靠反复重刷同一个 BIN 一起解决。

## 2. 排查和解决过程

### 2.1 `CMakeLists.txt not found`

**现象：** IDF 在 `C:\Windows\System32` 搜索项目文件。  
**原因：** `idf.py` 默认把当前目录当作工程根目录；IDF PowerShell 启动时所在目录不是 CyberFish 工程目录。提示符中的 `>>` 是 PowerShell 的续行提示，不是应复制进去的命令。  
**处理：** 先切到真正包含 `CMakeLists.txt` 的 `idf_project` 目录，再运行 IDF 命令：

```powershell
cd "C:\Users\15591\Documents\Codex\2026-12-21\esp32-c3-supermini-1-54-st7789\idf_project"
idf.py build
```

`idf.py set-target esp32c3`、`idf.py build` 和 `idf.py flash` 都要在这个目录执行。先用 `Get-Item CMakeLists.txt` 确认目录，比直接重跑构建更快。

### 2.2 build 目录不能被 `fullclean` 自动清理

**现象：** IDF 说 build 目录不像 CMake build，拒绝删除。  
**原因：** build 里有解压包或旧工程留下的内容，但没有当前 CMake 生成的标记文件。IDF 为避免误删任意文件，会停止自动清理。  
**处理：** 确认工程根目录、确认 `build` 是生成产物目录后，才手动清除旧 build，再从工程根目录重新 `idf.py build`。不要在 `C:\Windows\System32` 或工程父目录对错目标清理。

### 2.3 ST7789 组件依赖找不到

**现象：** Component Manager 找不到 `espressif/esp_lcd_st7789`。  
**原因：** 组件名称必须和实际发布的组件注册名一致；同名驱动或旧示例里的组件名不一定是当前 IDF Component Manager 可解析的依赖。  
**处理：** 工程使用锁定的依赖清单和 `managed_components` 内已解析的 ST7789 驱动，并在 `main/CMakeLists.txt` 声明组件依赖。构建阶段确认 CMake 能列出 `jbrilha/esp_lcd_st7789`、LVGL port 和 LVGL 组件后，再继续处理编译错误。

### 2.4 烧录成功但屏幕黑

**现象：** 串口已经显示芯片启动、加载 app、进入 `app_main()`，但屏幕没有图像；日志末尾还有 `app_main() returned`。  
**判断方式：** `ESP-ROM`、bootloader 和 app load 成功，说明串口下载链路与基础启动过程已工作；但这不等于屏幕初始化成功。应继续检查 `app_main()` 中 framebuffer 分配、GPIO 背光、SPI 总线、面板 reset/init、LVGL 显示注册和主循环是否持续运行。`app_main()` 如果返回，应用主任务就结束，不会继续刷新动画。  
**处理：** 保证显示初始化成功后进入持续渲染循环；逐项看串口日志，不把 `No ELF files found` 当成黑屏根因。它只表示 monitor 没有 ELF 来解码地址日志，和屏幕数据线本身无直接关系。

### 2.5 花屏/不稳定

**现象：** 画面有错色、异常块或显示不稳。  
**排查：** 先核对屏幕电源和 SPI 线，再降低 SPI 时钟，观察现象是否随时钟变化。  
**处理：** ST7789 的 SPI 时钟从 40 MHz 降到了 20 MHz 后，用户确认不再花屏。较低速率降低了边沿时序和线材/接触带来的信号完整性压力。杜邦线较长、地线接触差、面包板接触不稳、供电噪声都可能让高速 SPI 更容易出错。

### 2.6 增加 Wi-Fi 后固件超过 App 分区

**现象：** 编译和链接成功，但 IDF 的分区检查报错：固件约 1.5 MB，而原 `factory` App 分区只有 1 MB。  
**原因：** 芯片检测到 4 MB Flash，不代表工程分区已经自动给 App 4 MB。原来 sdkconfig 使用 2 MB 镜像头和单 App 1 MB 分区；Wi-Fi/TCP/IP 等组件加入后代码和只读数据增加，镜像无法塞进旧分区。  
**处理：** 将 Flash 镜像配置改为 4 MB，加入自定义 `partitions.csv`：NVS 和 PHY 分区仍在原偏移，factory App 从 `0x10000` 开始，大小为 `0x3F0000`。之后完整 build 检查通过。升级时必须让 `idf.py flash` 同时写入新的 partition table；仅写 app BIN 不会改变旧分区布局。

### 2.7 三棱镜下的“透明背景”

**现象：** 鱼缸动画的渐变铺满整块屏幕，在棱镜里看起来像一整片不透明背景。  
**硬件边界：** 这块 ST7789 是普通 RGB565 LCD，没有 alpha 通道，也不是透明显示屏，固件不能让某个像素真正透出屏幕后方。  
**处理：** 鱼缸场景 framebuffer 改为全黑底，只绘制发光鱼、气泡、水草和交互粒子；去掉大面积水色渐变和完整水面线。黑色在棱镜反射画面中视觉上更容易隐去，从而接近悬浮鱼缸效果。时间字也使用透明 LVGL 背景，不再带实心底框。

## 3. 背后的关键知识

### 工程目录决定 IDF 在哪里工作

`idf.py` 是工程管理工具，不会自动猜项目位置。当前目录必须有工程的 `CMakeLists.txt`。在 IDF PowerShell 里先 `cd` 到工程根目录，是解决“找不到项目”的关键步骤。

### “构建完成”与“屏幕工作”是不同层次

一般排查顺序可以按这条链路走：

`构建系统 → 编译链接 → Flash 下载 → Bootloader 启动 → app_main 运行 → GPIO/供电 → SPI 面板初始化 → LVGL 刷新`

每一层成功只证明前一段链路正常。比如 `Successfully created ...bin` 证明生成了镜像；串口打印 `Loaded app` 证明 bootloader 找到了 app；这些都不能证明屏幕接线、背光或 SPI 参数正确。

### ST7789 使用 SPI 命令和像素数据

屏幕驱动通过 SCLK/MOSI 发送初始化命令和 RGB565 像素。SCLK 过高、线太长或接触不稳会造成采样错误；降低频率常常能提升真实接线条件下的稳定性，但刷新会稍慢。当前项目还采用 160×160 软件画布放大到 240×240 显示，避免直接用全尺寸软件绘图带来过多绘制开销。

### Flash 容量和分区大小不是一回事

芯片上的 Flash 总容量由硬件决定；分区表决定 bootloader、NVS、App 等各自可用多少。App 超出 factory 分区时，即使 linker 已生成 ELF 和 BIN，最终分区检查仍会失败。分区表是烧录内容的一部分，改了分区就要一并刷入新表。

### LCD 的黑色不是物理透明

RGB565 每个像素都必须有颜色值。把像素设为黑色只是让反射式/棱镜视觉中的背景更暗，并不能让光线穿透 LCD。若要求真实看到 LCD 后方物体，需要透明显示硬件或采用其他光学结构。

## 4. 当前接线和烧录方式

| ST7789 | ESP32-C3 SuperMini |
|---|---|
| VCC | 3V3 |
| GND | GND |
| SCL / SCK / CLK | GPIO4 |
| SDA / MOSI / DIN | GPIO6 |
| CS | GPIO7 |
| DC / A0 | GPIO5 |
| RES / RST | GPIO3 |
| BL / BLK | GPIO10 |

MISO/SDO 不接。上电前检查 3.3 V 和 GND，没有外接 IMU、SD 卡、按钮或额外 LED。

在 ESP-IDF PowerShell 中：

```powershell
cd "C:\Users\15591\Documents\Codex\2026-12-21\esp32-c3-supermini-1-54-st7789\idf_project"
idf.py -p COM3 flash monitor
```

如果串口不是 COM3，替换成设备管理器里 ESP32 对应的 COM 端口。修改代码后，在同一目录运行 `idf.py build`，然后再 `idf.py -p COM3 flash monitor`。

## 5. 当前状态与下一步观察

- 黑底棱镜鱼缸效果已编译进 `build/cyber_fish.bin`。
- 最新修改把鱼的尺寸设成明显不同的 2、3、4、8 级，速度也按体型区分；屏幕中心时间改为较大的 28 号字体，并设为约 80% 不透明度。
- 三棱镜效果会受棱镜角度、屏幕亮度、环境光和房间反光影响。安装后可以小幅调整棱镜角度；若黑色仍明显发灰，优先减弱环境光并确认背光亮度合适。
- 真正接线和棱镜观感只能在实体设备上确认；编译通过不能代替实体屏幕观察。
