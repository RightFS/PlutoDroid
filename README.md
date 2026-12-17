# PlutoDroid

Android 原生 PlutoSDR 接收工具箱 · 0.3.0 · GPL-2.0-or-later

[首页](docs/home.png) · [设备树](docs/device.png) · [硬件测试](docs/test.png) · [实时接收](docs/live.png) · [样本回放](docs/replay.png)

## 使用

使用 Android 8.0 或以上 arm64 设备。通过 OTG 连接 Pluto 数据口，点击「读取设备信息」后允许 USB 访问。仅申请 IIO 接口。进入设备信息，点击某个 IIO 设备读取其常规属性，支持搜索和长按复制。硬件测试在原有参数下采集 10 秒。吞吐低于配置值表示主机收到的速率较低，不能据此判定硬件故障。

rtl_433 默认监听 433.92 MHz，接收设置中可改频率、增益和单个协议编号。文件回放支持交织 CS16 小端和 CU8，采样率固定为 250 kS/s。点击设备卡查看完整 JSON，切到报文页查看重复帧。导出只包含最新 5000 条，原始内容可能含设备标识。切到后台会结束接收，建议停止完成后再拔线。仅正常停止且设备在线时能恢复参数。

## rtl_433 实时带宽

[接收设置](docs/bandwidth.png) 可选 ±100、±200（默认）、±400、±800 kHz，分别送入 250、500、1000、2000 kS/s。以 433.920 MHz 为中心时，默认档约覆盖 433.720–434.120 MHz。范围按复数采样率的 80% 估算，滤波器边缘、强干扰、调制方式和传输丢样都会影响解码。宽档使用单个解码器，不会分开处理相互重叠的报文。出现吞吐不足提示时调低一档。文件回放仍为 250 kS/s。

构建后使用 `tools/check-offsets.sh emulator-5554` 做八组频偏回归。脚本下载固定版本的公开 Generic Remote 样本，估计并校正其载波，频移后通过实际 Kotlin 滤波器及 Android 版 rtl_433 检查 ID 和按键。真实硬件通过调试桥验证了四档采集，未用实体遥控器验证解码距离。

## 通用遥控器兼容性

0.2.2 的 [脉宽兼容补丁](tools/generic-remote-timing.patch) 仅对 Generic-Remote 放宽长脉冲下界，从 1204 μs 调至 1100 μs，保留原来的上界、短脉冲范围及帧校验。实测约 379/1179 μs 的 OOK PWM 信号在同一段 IQ 上从 0 帧提升到 130 帧。识别结果表示时序和帧结构匹配，不能据此确定芯片型号。放宽脉宽可能增加误识别，建议核对多次按键的结果。

## 通用扫频

点击顶部频段按钮。连接 Pluto 后从 RX_LO 的 frequency_available 读取实际可调范围，可选常用频段、连续分段、全频或自定义起止频率（MHz）。常用预设只是快捷入口，不限制其他频点。v0.3.0 支持当前设备返回的连续范围格式。当前板报告 70–6000 MHz，不代表全频范围内的接收灵敏度相同。

- 找遥控器时先选「433 快速」或「315 快速」和「仅新增」。等提示可以按键后再按几次。仅新增模式在单窗口使用约 0.66 秒的样本学习背景，多窗口用第一轮学习背景。背景中的常驻信号可能被抑制。
- 未知频段可选「全部信号」，从较宽的分段开始。上方数字是最近峰值，列表按相对噪声强度保留最多 100 个频点，时间从本次开始计算。停止后点「细扫」把范围缩小到峰值附近 800 kHz，或点 rtl_433 带入解码。检测到峰值不能确定设备身份或调制协议。
- 小于等于 900 kHz 的范围采用偏置调谐持续监听。更宽时按重叠窗口逐段循环，绕开本振中心附近的直流干扰。FFT 为 2048 点，跨度超过 24 MHz 时用 10 MS/s 采样，否则用 2.5 MS/s。每次调谐后重新开启接收缓冲区，跳过前两帧。仅测量接收信号，不发射。
- [真实全频扫描截图](docs/full-sweep.png)。Mac USB 桥接 ARM64 模拟器实测 1647 个窗口一轮约 43.7 秒。全频扫描会漏掉短时发射，持续监听也可能受吞吐限制。请优先选择较窄范围，重复按键。手机直连耗时需单独测量。
- 构建后用下方 Java 命令运行 CheckFinder.java 和 CheckSweep.java，分别验证信号检测和扫描窗口覆盖。

## 构建

使用 JDK 21、Android SDK 36、NDK 28.2.13676358、SDK CMake 3.22.1、Git 和 Bash。设置 ANDROID_HOME 或 local.properties 的 sdk.dir。首次构建需要访问 GitHub、Google Maven 和 Maven Central。

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

[构建脚本](tools/build-decoder.sh) 固定 [rtl_433 源码版本](https://github.com/merbanan/rtl_433/tree/046baf1ec4e813fe77761664c2b4b51eb9d774c8)，应用 [Android 补丁](tools/disable-rtltcp-output.patch) 禁用不兼容的 rtl_tcp 输出。原生程序通过 APK 原生库目录安装，由独立进程处理 IQ 和 JSON。完整源码和构建产物在 app/build/decoder。许可证见 [LICENSE](LICENSE) 和上游各源文件。

## 模拟器连接物理 Pluto

Mac 上需安装 libusb，启动 ARM64 Android Studio AVD，安装 debug APK。用实际模拟器序列号运行以下命令，保持终端开启。模拟器使用 10.0.2.2 访问 Mac 回环地址，真机 USB 路径不依赖调试桥。仅调试包申请网络权限。不要同时用其他应用控制此板。

```sh
python3 -m venv /tmp/plutodroid-venv
/tmp/plutodroid-venv/bin/pip install pyusb==1.3.1
/tmp/plutodroid-venv/bin/python tools/bridge.py emulator-5554
```

启动桥后重新进入首页。结束时先在 App 中停止采样，再用 Ctrl+C 结束桥，并运行 `adb -s emulator-5554 shell run-as org.plutodroid rm -f bridge.key` 清理临时密钥。

## 验证

- 在 Mac + API 31 arm64 模拟器上通过调试桥读取真实 Rev.C 板的 4 个 IIO 设备。默认档使用 4 MS/s 经 FPGA 八倍抽取到 500 kS/s。窄档再经软件二倍抽取。正常停止后复核原 RX LO、采样率、带宽和增益模式。该结果不证明无丢样。
- 真实 433.92 MHz 短测没有解出有效广播。独立回放 [Acurite 样本](https://github.com/merbanan/rtl_433_tests/tree/38fe4dabbe6e7646941f0e0802bf886796e3fc74/tests/acurite/Acurite_3-in-1/02) 转换的 CS16，App 显示 1 台设备、2 条报文，ID 7992。通过 `tools/check-decoder.sh emulator-5554` 可复测命令行解码。
- 在工程根目录构建后运行以下检查，验证两种采样率的滤波、I/Q 顺序和跨块连续性。
```sh
java -cp "app/build/tmp/kotlin-classes/debug:$(find ~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/2.1.20 -name '*.jar' | head -1)" tools/CheckDecimator.java
```
- 尚待 Android 实机验证 USB 授权、直接 bulk 传输、供电与热拔插。当前仅适配 0456:b673、AD9361 IIO 设备命名和 le:S12/16>>0 双通道 IQ。计划与已实现范围见 [设计文档](DESIGN.md)。
