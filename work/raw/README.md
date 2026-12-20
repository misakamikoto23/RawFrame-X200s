# 原帧 RAW 1.0 · vivo X200s

这是为 X200s 主摄做的无声 RAW 连录相机。它把一次录制保存为一组带 CinemaDNG 时码的 DNG 文件。剪辑时选择整组序列，单张照片软件只能打开其中一帧。

## 拍摄

1. 打开「原帧 RAW」，允许相机权限。画面来自主摄，轻触画面对焦和测光，右上角开关九宫格。程序自动选择曝光和白平衡。
2. 右下角切换 24 或 30 fps。**按一下红键开始，再按一下停止。长按红键会试录约 2 秒后自动停止。** 录制中可见时长、已写入帧数、实际帧率和体积。取景器使用 640×480 辅助流，独立的 RAW 流保存完整 4096×3072 像素。
3. 等到显示已保存的帧数，再点左下角「素材」查看统计或复制路径。保持前台录制，锁屏或切到后台会停止。屏幕保持竖向布局，DNG 方向按开始时的手机朝向记录，部分剪辑软件需手动旋转。
4. 建议先短录，保留充足空间。单帧 25,169,920 字节，24 fps 约 33.8 GiB/分钟，30 fps 约 42.2 GiB/分钟。可录时长是估值，应用预留约 2 GiB。遇到存储或相机中断，以已写完的 DNG 和帧表为准。若出现帧间隔警告，检查时间表并降低目标帧率。

## 找到素材

内部存储下的 `Android/media/lab.x200s.raw/RawFrame/`，每个 `RF_日期_时间_毫秒` 目录对应一段。为避免数百张单帧出现在相册，目录带有 `.nomedia`。**卸载或清除应用数据前先整段备份。**

- `RF_…_000000.dng` 起按六位序号连续编号。单条未压缩 Bayer 数据，RGGB，每个采样使用 16 位存储。本机样片黑电平 64、白电平 1023，像素数值范围约 10 位。没有把 Log、滤镜或监看画面烧录到 RAW。
- `frames.csv` 逐帧记录传感器纳秒时间戳、相对时间、相邻间隔、曝光、ISO、焦距、对焦距离、活动物理镜头和 Camera2 帧号。
- `take.json` 汇总帧率、画面方向、长间隔、跳过计数和停止原因。时码从零开始，按目标帧率随已保存帧递增。真实时间以 CSV 为准，存在跳帧时，剪辑软件按连续帧播放会缩短时长。

## Windows 复制

可直接通过 USB 文件传输把整段复制到 SSD。若手机文件管理器或电脑不显示该目录，用随附的 USB 工具。

- 这台电脑可双击 `RawFrame-USB/Copy-RAW.cmd`，输入序号再回车。工具只读取你选中片段的 DNG 和两份文字报告，默认保存到脚本旁边的 `RawFrame_Clips`。已有同名目录时会停止。请给电脑留足空间，复制完成后会核验文件、时码和曝光。
- 脚本需要 Python 3.9 以上和已获手机信任的 ADB。换电脑时把 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools) 解压出的 `platform-tools` 文件夹放到脚本旁，或在命令行用 `--adb` 指定 adb.exe。无需其他 Python 包。
- 若源文件已复制，可直接运行下面的本地核验命令。把路径替换为实际的单段目录。

```powershell
python -X utf8 rawframe.py --list
python -X utf8 rawframe.py --output "D:\Footage"
python -X utf8 rawframe.py --check "D:\Footage\RF_20261221_022040_448"
python -X utf8 verify_dng.py "D:\Footage\RF_20261221_022040_448" --size 4096x3072 --sequence
```

## 在 DaVinci Resolve 中导入

1. 先复制到本地 SSD，保持每段一个目录、原文件名和连续帧号。
2. 在媒体页的 Media Storage 中进入片段目录。若显示很多散图，在该面板的菜单中把 Frame Display Mode 设成 Sequence 或 Image Sequence。不同版本的名称可能略有差异。
3. 将合并显示的一条 DNG 序列加入媒体池。核对片段属性的帧率，必要时手动设为拍摄时选定的 24 或 30 fps。可先检查起止画面、时长和方向，再开始剪辑。原始画幅为 4:3，横屏剪成 16:9 时可在后期选择裁切位置。
4. 如需音频，另行录音并用可见打板同步。当前版本没有麦克风权限、音轨或外部时码同步。

Blackmagic 的 [Resolve 20 格式表](https://documents.blackmagicdesign.com/SupportNotes/DaVinci_Resolve_20_Supported_Codec_List.pdf#page=9) 列出 DNG 解码支持。[Resolve 手册中的序列显示说明](https://ltbits.github.io/davinci-resolve-manuals/DR18/DR18-RM03-IngestAndOrganizeMedia.pdf#page=27) 可用于排查散图。这里只做了实际文件和独立解码验证，尚未在 Resolve 内测试自动合并、Camera RAW 控件或色彩还原。

## 本机实测

设备 V2458A，后置逻辑摄像头 0、物理主摄 2。核对三段文件列表与逐帧 CSV，合计 257 帧。全部文件长度符合预期，编号和相机帧号均连续。传感器时间戳未出现超过目标帧周期 1.5 倍的间隔。

| 片段末尾 | 目标 | 帧数 | 实测 fps | 最大间隔 | 体积 |
|---|---:|---:|---:|---:|---:|
| 021915_057 | 24 | 149 | 24.001 | 41.666 ms | 3.49 GiB |
| 021951_670 | 24 | 48 | 24.001 | 41.666 ms | 1.13 GiB |
| 022040_448 | 30 | 60 | 30.001 | 33.333 ms | 1.41 GiB |

仅取 30 fps 试录的编号 000047 到电脑，核对 DNG 1.4、帧率 30/1、卷名、时码 00:00:01:17、ISO 248、10 ms 曝光和 RGGB 排列。LibRaw 0.22.2 能全尺寸解码，FFmpeg 识别为 bayer_rggb16le。其他帧核对了索引和大小。最长一段约 6.2 秒，持续写入、发热、长时间稳定性和标定精度仍需另测。USB 工具已测试列出实际片段、批量传输文字报告、合成序列检查和异常时码拒绝，未整段拉取私人画面。

## 开发

包名 `lab.x200s.raw`，只声明 CAMERA 权限。为此机型的输出布局和主摄编号设计。Java 8 源码，用 JDK 17、Android SDK 平台 35 和 Build Tools 35.0.0 在 Windows 上构建。设置 JAVA_HOME 与 ANDROID_HOME，在源码目录运行 `python build.py`。构建用的本地密钥不在压缩包内，新密钥签名的构建无法直接升级已有安装。若需更换签名，请先备份全部素材。
