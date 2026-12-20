# 原帧 RAW 1.2 · CinemaDNG 模式与构建

## X200s 拍摄

打开「原帧 RAW」，点红键上方的 **S-Log3 或 CinemaDNG** 一行选格式，右下角选 24 或 30 fps。轻点画面对焦和测光。一次点按红键开始，再点一次结束。长按红键会保存约 2 秒的正式试拍。切后台或锁屏会停止。拍摄完成后点左下角「素材」看帧数和实际帧率。

| 存储选项 | 选择建议 | 数据量 |
|---|---|---|
| 无损 JPEG | 首选。Camera2 主摄的 Bayer 采样直接编码为 SOF3，画面噪声和纹理影响大小。 | 本轮约 8.24 MiB/帧 |
| 紧凑 10 位 | 每帧固定大小，方便按剩余空间计划时长。4 个采样写成 5 字节。 | 15.004 MiB/帧 |
| 原始 16 位 | 保留第一版的 16 位容器，供旧解码器或对照测试使用。 | 24.004 MiB/帧 |

三种模式都保留 4096 × 3072、4:3 原始画幅、相机标定、曝光参数和连续时码，无音轨。10 位输入共有 1024 个可表示的整数值。若某个值超过 1023，或当前压缩缓冲放不下，整帧回退到原始 16 位，不截掉高位。该次回退会计入摘要和帧表，少数软件可能将混合位深帧视为不同序列。手机保留约 2 GiB 空间。无损 JPEG 的可录时间待机时按紧凑 10 位估算，开录后按已写入的平均大小更新。

**测速与正式录制分开。** 点 CinemaDNG 进入格式菜单，点「写盘测速」并确认，会以当前已选格式运行约 30 秒。每帧同步到存储后自动清理，只保留报告。若要切换格式再测速，先选择格式，然后再次进入菜单。相机预览的 640×480 YUV 不参与 RAW 保存。

## 素材与 USB 复制

素材在内部存储的 `Android/media/lab.x200s.raw/RawFrame/`，每段一个 RF 文件夹。媒体扫描已关闭，避免数千张 DNG 混入相册。**请在卸载或清除应用数据前备份。** 测速报告另存在同级的 `BenchReports`。

1. 用 USB 连好手机，并只在本人可信的电脑上使用 USB 调试。也可以直接在文件管理器中复制整个 RF 文件夹。
2. 在这台电脑上双击 `Copy-RAW.cmd`，按序号选择要复制的片段。工具读取手机，保存至脚本旁边的 RawFrame_Clips，遇到同名文件夹会停止。它只把 RF 素材列为候选，不复制测速目录。
3. 若换电脑，安装 Python 3.9 以上版本，将 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) 中的 platform-tools 目录放到脚本旁，或使用命令行参数指定 adb.exe。
4. 在剪辑软件中按图像序列导入整个目录，核对时长、帧率、方向和曝光。不同软件对紧凑 10 位和 SOF3 的支持有差异。已独立验证 LibRaw 解码，未在本机验证 DaVinci Resolve 的直接导入和调色控件。正式拍摄前建议先用 2 秒短片在目标软件确认。

## 核验

- 每段包括六位连续编号的 DNG、逐帧 frames.csv 和 take.json。真实采集时间由 sensor_ns 表示。文件名与成片时码按已写入的帧数顺排，判断有无间断应同时查看帧表。
- CSV 的 mode 取 0、1、2，分别为原始、紧凑和无损 JPEG。bytes 是实际 DNG 长度。encode_ns 和 write_ns 分别统计并行打包或压缩、文件写入及改名。两段处理重叠，不能直接相加推算帧率。
- 默认复制后验证尺寸、文件长度、时码及元数据，检查 JPEG 结构。完整解码需事先安装 rawpy 和 NumPy。下面的命令示例在脚本所在目录执行。

```powershell
python -X utf8 rawframe.py --list
python -X utf8 rawframe.py --output "D:\Footage"
python -X utf8 rawframe.py --check "D:\Footage\片段目录" --decode
python -X utf8 verify_dng.py "新格式.dng" --cinema --compare "同一曝光的参考帧.dng"
```

## 从源码构建

源码包内的 build.py 使用 Windows、JDK 17、Android SDK 35、Build Tools 35.0.0 和可交叉编译 AArch64 的 Clang 与 LLD。设置 JAVA_HOME、ANDROID_HOME 和 LLVM_BIN 指向各本机工具目录，运行 `python build.py`。动态库使用 16 KiB 对齐，安装包为 arm64-v8a，仅声明相机权限。签名私钥未打包。使用不同密钥重新构建的安装包无法直接覆盖已安装版本。

若需复测两种算法，在源码目录可用 MinGW-w64 编译独立测试库，对已有一帧第一版 4096 × 3072 DNG 做内存往返，需 NumPy 与 rawpy。脚本只输出统计。

```powershell
g++ -std=c++17 -O3 -shared -static -o pixel.dll native/encoder.cpp
python -X utf8 tools/roundtrip.py pixel.dll "原始帧.dng"
```
