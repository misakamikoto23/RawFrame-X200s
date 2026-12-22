# 原帧 RAW 1.18.0 · 通用 Camera2 与 vivo X200s

## 首次启动与设备适配

授予相机权限后，StartActivity 通过 DeviceCatalog 枚举镜头与格式，优先匹配可读 RAW。通用相机支持系统 DNG、RAW10 / RAW12 解包、原始数据回退、JPEG、三张 HDR、16 / 32 / 64 张超分、48 张 HDR 超分及无声 SDR、Log、HLG10 录像。机型和专用链检查通过才启动 X200s 原有界面。通用拍摄、设备要求和后期还原见 [通用相机指南](COMPATIBILITY.md)。后文的 4K 10 位 Log、原生摇摇乐和 P010 编码指 X200s 专用模式。

默认用 `python build.py` 构建的 APK 包含 arm64-v8a、armeabi-v7a、x86_64、x86 四种架构的 librawshift.so，以及 X200s 专用的 ARM64 librawcodec.so。追加 `--portable-only` 可构建无原生库的通用模式 APK，最低 API 30。两种构建共用签名，输出到相邻的 rawcine_build 目录。

通用 RAW 连拍可选自动、高速和兼容。RawWindow 按请求顺序和传感器时间戳配对，限制相机及写盘线程共同持有的帧数。PortableRate 按最短帧时、停顿和电平条件对镜头输出排序。历史页显示已保存照片之间的真实采集间隔。通用超分按实测曝光与细节选取参考帧。PortableNativeShift 用 Java 广域搜索复核 C++ 金字塔与局部网格，出现冲突时对候选位置再次验证。原生与专用版共用融合核心。根据机型公开的 Bayer、黑白电平、白平衡及颜色矩阵处理，输出宽高各翻倍的 Linear DNG 和 JPEG。历史页显示实际处理路径、有效帧和多帧覆盖面积。

动态配准与融合可分别编译运行 tools/ShiftDynamicAlignTest.cpp 与 tools/ShiftDynamicMergeTest.cpp。主机 JNI 回归直接编译 native/portable_shift.cpp，生成 rawshift 共享库并在 JVM 启动时提供 java.library.path。用 javac --release 8 -sourcepath src 编译 tools/PortableNativeShiftTest.java 和 tools/NativeShiftCompareTest.java。前者接收新的暂存目录，追加 full 可运行 4096 × 3072 输入与完整 8192 × 6144 输出。后者对 10 组合成序列做位移和光度检验。建议 -Xmx1024m -XX:MaxDirectMemorySize=1024m。tools/PortableShiftJpegTest.java 单独覆盖 NV21、内存预算与条带并发。

通用取景支持点按对焦与 16 种 LUT。PortableFocus 映射镜头方向、前摄镜像和可见裁切范围。PortableMonitor 在独立 GLES 线程处理取景，Log 实录由 PortableLog 提供缩小的同曲线画面，LUT 仅在预览端应用。可用 Android 35 的 android.jar 作编译与运行类路径，执行 tools/PortableFocusTest.java 和 tools/PortableMonitorTest.java。后者的输出目录可传给 tools/PortableMonitorGpuTest.py 做 GPU 回归。

纯 Java 适配回归可在本目录下使用 JDK 17 运行。

```powershell
$scratch = New-Item -ItemType Directory -Path (Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString()))
$src = 'src/lab/x200s/raw'
javac --release 8 -encoding UTF-8 -d $scratch.FullName "$src/PackedBayer.java" "$src/VideoChoice.java" tools/PackedBayerTest.java tools/VideoChoiceTest.java "$src/PortableRate.java" "$src/RawWindow.java" tools/PortableRateTest.java tools/RawWindowTest.java
java -cp $scratch.FullName lab.x200s.raw.PackedBayerTest
java -cp $scratch.FullName lab.x200s.raw.VideoChoiceTest
java -cp $scratch.FullName lab.x200s.raw.PortableRateTest
java -cp $scratch.FullName lab.x200s.raw.RawWindowTest
```

## 历史清理

点拍摄页顶部「历史」，可按组查看、筛选和批量管理历次拍摄，查看关联报告和下载副本，回放 Log 和另存旧组合成 DNG。删除应用内文件与公开文件分开选择。相册和下载文件逐项核对应用归属、目录、名称和系统媒体标识。长按「成片 / 素材」仍然可用原有全库一键清理，默认只勾选组内有可核验合成 Linear DNG 的连拍原片。永久删除后无法撤销。范围见 [SHIFT.md](SHIFT.md)。

本机单测使用合成的稀疏 DNG 文件。以下 PowerShell 命令在本目录下运行，需要 JDK 17。测试目录使用新建的临时子目录。

```powershell
$scratch = New-Item -ItemType Directory -Path (Join-Path ([IO.Path]::GetTempPath()) ([guid]::NewGuid().ToString()))
$data = New-Item -ItemType Directory -Path (Join-Path $scratch.FullName 'data')
$src = 'src/lab/x200s/raw'
javac --release 8 -encoding UTF-8 -d $scratch.FullName "$src/ShiftDng.java" "$src/HistoryDng.java" "$src/RawHistory.java" "$src/ReportHistory.java" "$src/MediaNames.java" "$src/HistoryLibrary.java" tools/HistoryDngTest.java tools/RawHistoryTest.java tools/ReportHistoryTest.java tools/MediaNamesTest.java tools/HistoryLibraryTest.java
java -cp $scratch.FullName lab.x200s.raw.HistoryDngTest $scratch.FullName
java -cp $scratch.FullName lab.x200s.raw.RawHistoryTest $data.FullName
java -cp $scratch.FullName lab.x200s.raw.ReportHistoryTest $scratch.FullName
java -cp $scratch.FullName lab.x200s.raw.MediaNamesTest
java -cp $scratch.FullName lab.x200s.raw.HistoryLibraryTest $scratch.FullName
```

## 拍照慢快门

摇摇乐的 1× 和 3× 手动基准快门支持到 1 秒。48 张 HDR 模式的 +1 EV 档可请求 2 秒。取景、连拍和录像分别处理曝光时长。连拍逐帧核对实测曝光，按拍摄计划设置重试与超时。用法和数据字段见 [SHIFT.md](SHIFT.md)。

## 高光修复与同组对比

1.10.1 对合成 DNG 和 JPEG 在传感器线性空间进行高光处理。代码和合成测试分别见 native/shift_merge.h 与 tools/ShiftHighlightTest.cpp。可用 g++ -O3 -std=c++17 编译该测试，运行时无需参数。

电脑端对比工具使用 Python、NumPy、SciPy、OpenCV、tifffile 和 g++。运行 `python -B tools/shift_compare.py "本组目录" --out metrics.json`，输入为本应用的 48 张 HDR 超分组。工具只打开清单和其中三份 DNG，编译本地 ShiftReference.cpp 以复用手机端参考帧插值和位移估计。输出为同视野的局部 MTF50、实际高光、暗部及中性高光偏色统计。只比较一个静态场景，不从输出像素数换算光学解析力。运行 tools/shift_resolution.py、tools/shift_range.py 可独立完成数值回归测试。

## 摇摇乐照片

点快门上方的格式栏，在列表底部选择「摇摇乐」。选 1× 或 3×，自然握持，轻点一次白色快门。右下角选择 16、32、64 张普通超分，或 48 张 HDR 超分（0、−1、+1 EV 各 16 张）。拍满后由手机输出 8192 × 6144 Linear DNG 和 JPEG。保留每张单帧 DNG。点「成片」查看上一组的配准、覆盖与陀螺仪、OIS 采样统计。试拍方法、原片位置和输出限制见 [SHIFT.md](SHIFT.md)。

桌面合成测试覆盖四种 Bayer 排列、相机运动、局部遮挡、曝光差异、无纹理回退、JPEG 方向和分块一致性。下列测试不需要手机或用户素材。全模式测试需要约 1.7 GiB 内存。DNG 解码交叉检查需要 Python 3、NumPy、tifffile、rawpy。独立 JNI 检查依赖 64 位 JDK 17 和 g++，只编译 tools/host 中的桌面入口。Android 应用仅编译 src 目录的 Java 源码。

```powershell
python -B tools/host/check_shift_jni.py
python -B tools/host/check_shift_dng.py
g++ -std=c++17 -O3 tools/ShiftAlignTest.cpp -o ShiftAlignTest.exe
.\ShiftAlignTest.exe
g++ -std=c++17 -O3 tools/ShiftMergeTest.cpp -o ShiftMergeTest.exe
.\ShiftMergeTest.exe --all-full
javac --release 8 -encoding UTF-8 -d ..\rawcine_build\shiftcheck src\lab\x200s\raw\ShiftPlan.java src\lab\x200s\raw\ShiftMotionTime.java src\lab\x200s\raw\ShiftBracket.java tools\ShiftPlanTest.java tools\ShiftMotionTest.java tools\ShiftBracketTest.java src\lab\x200s\raw\ShiftTiming.java tools\ShiftTimingTest.java
java -cp ..\rawcine_build\shiftcheck lab.x200s.raw.ShiftTimingTest
java -cp ..\rawcine_build\shiftcheck lab.x200s.raw.ShiftBracketTest
java -cp ..\rawcine_build\shiftcheck lab.x200s.raw.ShiftPlanTest
java -cp ..\rawcine_build\shiftcheck lab.x200s.raw.ShiftMotionTest
```

## 先选好要调哪一步

| 入口 | 调整内容 | 写进哪份文件 |
|---|---|---|
| 拍摄页 → 取景右下角 EV → 系统自动 | 请求系统改变传感器曝光 | 新录 Log 原片 |
| 拍摄页 → EV → 速度 → 慢、中、快 | 根据 RAW 画面测光，控制快门和 ISO 的过渡 | 新录 Log 原片 |
| 手动快门和 ISO → EV | 固定传感器曝光，给线性 RGB 加增益 | 新录 Log 原片 |
| 顶部 AWB → 18% 灰卡 | 锁定白平衡，以灰卡校正录制亮度 | 新录 Log 原片 |
| 拍摄页 → Standard 709 等风格 | 只改监看，波形仍读 LUT 前的 Log 信号 | 无 |
| 素材 → 回放 EV 与 LUT | 每段独立记住，切「灰片」临时旁路二者 | 仅在点导出后写入新副本 |

现有 1.10.1 用户可直接覆盖安装，保持相同的应用包名和签名。首次录制 Log 建议先用默认系统自动曝光和 Standard 709 监看。录制前看一眼 EV、灰卡和快门状态。所有实时 EV 功能限定为 Log MP4，CinemaDNG 保存原始采样。

## 18% 灰卡标定实操

1. 选择要拍的镜头、帧率和 Log 曲线。先在主体位置确定正常取景和快门，室内注意灯光条纹。需要固定运动模糊时，先锁快门与 ISO。若用自动模式开始，尽量在放入灰卡前点「自动」锁定当前曝光，避免整张灰卡改变相机测光。
2. 将**哑光、中性的 18% 反射灰卡**放在主体所在位置，例如靠近面部，接受同一束主光。朝向与主体受光面接近，略调角度避开反光，注意不要让手机或手遮住光线。让灰卡填满中心金框并多留一圈。屏幕显示的灰色、白纸和灰墙没有可靠的 18% 反射率。
3. 顶部点 **AWB → 18% 灰卡 · 白平衡与曝光 → 锁定并取样**，持稳约两秒。软件使用当前手动参数，若仍为自动则按当前读数锁定快门和 ISO，并把拍摄 EV 立即归零。它测量中央 192 × 108 的 RAW 采样，按分块统计排除过亮、过暗、色偏过大及不均匀的区域。校正量按 log₂(0.18 / 白平衡后绿色中位数) 计算，超过 ±2 EV 会拒绝本次更新，保留旧标定并恢复原曝光设置。
4. 成功后顶部显示灰卡修正量，例如「灰 +0.65」。这时**不必再手动加同样的 EV**。灰卡尚未拿开时，看 Log 波形，RF-Log 约 39%，S-Log3 约 41%。有纹理的亮部再用 RAW RGB 斑马判断。灰卡校正发生在传感器曝光之后，不能修复已饱和的通道，增益过大也会显出噪声。
5. 移走灰卡，保持手动拍摄。修正量固定，换光线后重测。切换镜头会清除灰卡锁。返回自动曝光会移除灰卡亮度修正并保留白平衡。要全部解除，点顶部灰卡或 WB 按钮，选「清除灰卡 · 恢复自动白平衡」，需要自动曝光时再把手动改回自动。单选「中性灰卡 · 仅白平衡」适合只想消除偏色的情况。

## 拍摄时调 EV 和速度

点取景画面右下角的 **EV 0.0**，原来的下方控制条变为「归零 / 滑杆 / 速度 / 完成」，红色录制键始终可用。录制前和录制中均能调节，数值以 0.1 EV 为单位。速度偏好会保留。切换自动与手动模式或切换镜头会重置拍摄 EV，避免把已经测到的偏移重复叠加。

- **系统** 是自动曝光默认值。应用在 ±3 EV 内按相机公布的步长和范围下发补偿，系统决定响应时间。X200s 旧固件的其他会话曾报告 ±4 EV、0.1 EV 步进，当前会话以运行时读取为准。上报补偿值并不代表画面已稳定。参见 [Android 自动曝光补偿](https://developer.android.com/reference/android/hardware/camera2/CaptureRequest#CONTROL_AE_EXPOSURE_COMPENSATION)。
- **自定义慢、中、快** 分别以 0.5、1、2 EV/秒为目标上限。应用在 4K 裁切区取 32 × 18 组绿色样本，去除亮暗两端各约 10%，估算画面亮度。结合这帧实际快门和 ISO 计算下一次请求，优先保留进入模式时的快门，ISO 达到边界后再调快门。为留出高光，测光目标限制在 −3 至 +2.3 EV，ISO 不超过镜头上限和 6400 二者较小值。遇到连续请求失败或硬件长期明显偏离目标时，退回系统自动。传感器量化、灯光频闪和固件响应会影响实际速度。自定义测光适合稳定照明，室内频闪时优先手动或系统。
- **手动** 固定快门和 ISO。拍摄 EV 在高光保护后、写入 Log 之前，在线性 RGB 上乘 2 的 EV 次方，范围 ±3 EV。可选择即时，或用同样的三个速度渐变。若已有灰卡，倍率与灰卡修正相乘。该增益改变编码的亮度，不增加进光量。观察 RAW RGB 斑马时也要检查编码波形，较高增益可能令个别通道在 Log 编码端触顶。

## 回放和另存

在 **素材** 中打开原片，确认输入曲线，选择 **Standard 709** 或其他风格，拖动曝光滑杆，范围 −3.0 至 +3.0 EV，步进 0.1 EV。按「归零」只重置本片的后期补偿。点「灰片」查看原始 Log，点「还原」恢复之前的 EV 和 LUT。对已经拍暗的片段，先试 Standard 709 和 0 EV，再从 +0.3 EV 开始比较肤色、高光和噪声。

导出时核对弹窗中的曲线、LUT、EV，点 **另存到相册**。整段使用一个后期 EV 值。程序以只读方式打开灰片，将 Log 反解到线性光，用 2 的 EV 次方调整亮度，再应用还原或风格，最后写入全范围 BT.709 SDR 的 4K HEVC Main10 副本。例子为 `RFLOOK_…_RFLOG_Standard709_EV+0.7.mp4`。正片与原始灰片分别保存在 `Movies/RawFrame/`。已拍原片不受回放补偿影响。不要对调色副本重复套用 LUT。

### Standard 709 和 Soft 709

| 线性中性输入 | Soft 709 | Standard 709 |
|---|---:|---:|
| 9% | 27.3% | 33.6% |
| 18% | 40.9% | 48.0% |
| 90% | 85.0% | 90.7% |

以上为公式输出的归一化信号。Standard 709 是原帧自制的明亮风格，抬升中低亮度，在 0.75 处平滑过渡到高光压缩。两者均无锐化，已有 Soft 709 和其他创意风格对应的原编号不变。新桌面配套包包含全部五条曲线各 16 款零后期补偿 LUT，文件名中带录制曲线代号。每份都包含完整还原，一次选一份。需要与手机相同的非零曝光补偿时，先在线性光中增益，再回到对应 Log 编码套 LUT，或直接用原帧导出。1.7 的 Resolve 脚本仍固定使用 Soft 709。

### 1.8.0 验证及边界

电脑离线测试涵盖了 4 种 Bayer 排列、135 组含传感器延迟的测光序列、160 组着色器曝光测试，以及 5 条 Log × 16 种风格在零与非零 EV 下共 5,749,920 个节点。回放调度测试覆盖快速滑动、归零、切回灰片、失效结果和退出。用应用的 Java 导出 LUT 和 FFmpeg 处理合成 4K30 RF-Log 信号，−1、0、+0.7 EV 三份 Main10 副本都保留 30 帧。12 个中性块与理想映射的最大偏差不到 5 个 10 位码值，原始测试文件逐字节不变。桌面试验不代表 Android 实机已通过。手感、实际测光速度、不同灯光下的闪烁、硬件解码、相册导出和长录温控尚待真机验证。

`frames.csv` 的 `exposure_mode` 取 0、1、2，分别为系统 AE、RAW 测光、手动曝光。`ev_target_tenths` 单位为 0.1 EV，`manual_log_milliev` 和 `card_milliev` 单位为 0.001 EV。`transition_index` 按 0、1、2、3 依次为系统或即时、慢、中、快。`ae_reported_steps` 乘 movie.json 的 `aeStepEv` 得到相机回报补偿。帧表还保存 RAW 后增益及 OIS、EIS 回报模式，字段为 null 表示设备没有返回。防抖控制详情见 X200s-OIS.md。

## RF-Log v1 快速开始

1. 点红键上方的 **录制格式 → RF-Log · BT.2020 v1**。旧版的曲线偏好不变。建议从 1×、30 fps、1/60 秒开始试，室内按灯光频率调整。长按红键试录两秒，或点按开始和停止。原片是 3840 × 2160、HEVC Main10、10 位 4:2:0、全范围、无声 MP4。
2. 用 **Soft 709** 监看。长按风格按钮可切回灰片。监看、斑马和波形不会写进原片。用 LUT 另存的视频已经转为 BT.709 SDR，保留原片，调色副本不带 RF-Log 标记。
3. 测光时让灰卡均匀受光。18% 中灰在 LUT 前波形约 **39%**，90% 反射白约 **64%**。白卡位置不是传感器饱和线。拍天空、灯管或霓虹时切到 **斑马 → RAW RGB**，检查高光是否有通道提前剪切。
4. 达芬奇中选普通 **DaVinci YRGB** 工程，检查片段属性里的数据级别为 **Full**。在没有其他输入变换的节点上套用一次 `RawFrame_RFLOG_Soft709.cube`。这份 LUT 含曲线反解、色域转换和高光柔化，输出给 Rec.709 监看。调曝光或白平衡可在它前面加节点。避免叠加另一个输入 LUT、CST 或自动转换。
5. 1.7 的 Resolve 配套包内有合成测试片、Soft 709、14 份独立风格和可选的 Windows 识别脚本。每份风格都直接吃 RF-Log 原片。安装和手动触发脚本的步骤见配套包 README.md。若脚本不支持你的版本，手动套 LUT 即可。

## 曲线设计

原帧先将 RAW 去黑电平、白平衡、去马赛克并做颜色校正，再转到 BT.2020 原色和 D65 白点，逐通道编码。令 x 为进入曲线的线性通道值，c 为量化前的 10 位码值。

```text
x ≥ 0    c = 64 + 120 × log2(1 + x / 0.03)
x < 0    c = 64 + 120 × x / (0.03 × ln 2)
c ≥ 64   x = 0.03 × (2^((c − 64) / 120) − 1)
c < 64   x = 0.03 × ln 2 × (c − 64) / 120
```

码值限制在 0 到 1023。黑位 64 为色彩矩阵产生的小负数留出空间。这里的 64 是设计的输出黑位，RAW 黑电平另按传感器数据扣除。0.03 控制暗部过渡，较亮处每档渐近 120 码。18% 到 36% 线性灰约从 401 到 508，跨度约 107 码。应用中的 S-Log3 在同一区间约为 76 码。该分配提高了中间调的编码密度，同时减少了高端可表示的最大线性值。它不会增加感光器动态范围，无法恢复已剪切高光。实际噪声、曝光和压缩也会影响可见层次。

这是为 X200s 现有 RAW 流程设计的实验版，尚未用实拍灰阶和色卡标定。继续沿用 1.6 的高光保护和方向自适应去马赛克，曲线与还原 LUT 均未添加锐化。

## MP4 标记与达芬奇识别

- 应用核对编码器实际输出的 HEVC SPS。RF-Log 使用原色 9、传递特性 2、矩阵 9 及全范围，分别对应 BT.2020、未指定传递函数、BT.2020 非恒定亮度矩阵及 Full。编码器的色彩标记不匹配时，保留已封装原片并提示，跳过写入自动识别标记。
- 对本应用刚录完的单轨 RF-Log 原片，若 MP4 里有标准 `colr/nclx`，停录时按已核验的码流检查并校正。没有这个字段时保留码流信息，报告的 `containerNclxVerified` 为 false。应用不会重写既有私人素材。
- 核验通过的 Log 原片另加顶层 `uuid` 盒，标识为 `ba425211-b1b1-47bf-826c-f60704e800f2`。内容是 UTF-8 JSON，架构为 `org.rawframe.log/1`。RF-Log 包含版本、色域、全范围、公式、矩阵、中性参考和推荐 LUT 名称。文件不内嵌整份 LUT。可在 movie.json 查看 `embeddedLogVerified`。转码、重封装或社交平台转发可能移除标记。
- [ITU-T H.273 第 8.2 节](https://www.itu.int/rec/dologin_pub.asp?id=T-REC-H.273-202407-I%21%21PDF-E&lang=e&type=items#page=14) 的标准传递函数没有 RF-Log v1 编号。[Blackmagic 的输入色彩空间说明](https://documents.blackmagicdesign.com/UserManuals/DaVinci-Resolve-18-Beginners-Guide.pdf?_v=1678777212000#page=186) 介绍了受支持的素材元数据。自定义 UUID 无法据此注册达芬奇原生输入曲线。即便软件读出 BT.2020，也不能据此确定 Log 曲线。不要选 HLG、PQ 或 S-Log3。
- 可选脚本需在调色页由用户运行，核对信息后创建新的本地调色版本并套用已安装的 Soft 709。它只读取固定的标记并选用本地 LUT，绝不执行片内公式。脚本不做导入监听，也不更改项目色彩管理。

## 1.7.0 离线验证

- 对 1024 个码值逐一反解再正算，通过浮点往返检查。桌面 WebGL2 编译 41 组着色器，5 条曲线、4 种 Bayer 排列覆盖录制和监看。5 × 15 组手机 LUT 的节点与 Python 公式交叉核验。
- 配套测试片由程序直接构造。上排从左到右为线性灰 0、0.005、0.01、0.02、0.045、0.09、0.18、0.36、0.72、0.90、1、2.5。中排为 12 个色块，下排为平滑灰阶。上排第 7 和第 10 块分别为 18% 灰及 90% 白。
- 用桌面 FFmpeg 生成 1 秒 4K30 无损 HEVC 测试信号，复用应用 Java 元数据写入代码。标记写入前后 30 帧的逐帧解码校验值一致，解码 YUV 与源图一致。FFprobe 读出 BT.2020、BT.2020 NCL、全范围和 Main10。另测外层原色标为未知的封装副本，修正后仅有一个字节变化，样本保持一致。
- RF-Log 桌面 Soft 709 使用 65³ 网格。测试片经 FFmpeg 四面体插值还原，12 级灰和 12 色块中心对照理想显示值，单通道最大误差分别为 1.37 和 13.58 个 10 位码值。误差包含 10 位量化、YUV 转换和 LUT 插值。手机和其他风格用 33³ 网格，可能略有差异。
- 以上测试未连接手机。真机硬编的标记、回放、导出、长录温控以及达芬奇实际导入仍需验证。测试片的无损参数仅用于核对流程。正式手机 MP4 采用有损 HEVC。

## 拍摄设置

1. 用 Log 模式拍摄。默认开启高光保护和方向自适应去马赛克。新算法只处理新录的 Log，保留原有 CinemaDNG 数据和旧片的颜色解释。无需套用额外的修复 LUT。
2. 点底部 **斑马 → RAW RGB**。右上角显示 R、G、B，超过归一化白电平 98% 的通道亮起，取景中相应区域出现彩色斜纹。两个绿色位置分别检测。每个取景像素覆盖 6 × 6 个 RAW 样本，任一采样接近白电平就会提示。偶发亮点也可能触发提示，优先观察主体上连续的区域。警示不会写入录像。切回百分比斑马可查看编码前的 Log 亮度。
3. 在拍摄光线下将中性灰卡放到画面中央，点顶部 **AWB → 中性灰卡 · 仅白平衡**。让灰卡均匀覆盖中心的金色小框，保持约两秒。成功后显示 **WB 锁**，锁定校正后的四个 Bayer 增益和当时的相机颜色矩阵。换光源请重测，换镜头自动解除锁定。点 **WB 锁 → 清除灰卡 · 恢复自动白平衡** 可手动解除。过亮、过暗或不均匀的取样会被拒绝，并保留之前的有效结果。均匀的有色墙面也可能被当成灰卡，请使用已知中性参考。
4. 点红键上方的 **录制格式 → 码率**。第一次建议选自动或 100 Mbps，再试 150 和 200 Mbps。自动在 4K30 的目标约 59.72 Mbps。固定档超过硬编能力或无法启动会提示。实际平均码率受机型、编码器与画面影响，停录后可查看结果。选项只影响 Log 录像，LUT 导出仍采用原来的码率策略。
5. 首次使用建议点按主体对焦，长按红键试拍两秒。细节优先观察发丝、斜线和暗色物体边缘。亮度比较请在同一焦距、同一机位、相同曝光下进行。用灰卡锁定白平衡，将有纹理的白纸放在灯旁，观察重要亮部的 RAW 通道提示。

| 4K30 目标 | 每分钟视频数据量估算 |
| --- | ---: |
| 自动 | 约 448 MB |
| 100 Mbps | 约 750 MB |
| 150 Mbps | 约 1.13 GB |
| 200 Mbps | 约 1.50 GB |

## 自然细节和高光处理

- 录制时优先沿变化较小的方向估算绿色，再用相邻绿色采样引导红蓝插值。保留实测位置上的分量，插值使用非负权重，结果限制在相邻候选值之间。没有锐化卷积、边缘增强、清晰度滤镜或额外颗粒。待机取景仍为低分辨率抽样，细节要看正式录制文件。
- 高光保护使用各通道的白电平和白平衡增益判断接近饱和的程度。对接近中性的强光，在约 96.5% 到 99.9% 的区间逐渐用仍保有层次的通道补偿接近截断的通道。全通道饱和时输出中性亮面。带色的灯光由其余通道的一致性约束，极强有色光仍可能变淡。全通道已饱和的纹理无法还原，传感器动态范围也不随算法增加。
- Camera2 颜色矩阵增加有效性检查和中性轴归一化。默认没有套用推测的 X200s 专属色卡矩阵。1× 与 3× 可分别导入实测校正。未测色卡时请保留默认设置。

## 专业色卡校正

先在当前镜头的 **AWB → 色卡矩阵** 中清除旧校正，锁好灰卡，在均匀照明下拍摄有可靠参考值的色卡。测量值和目标值都要转换到线性 Rec.709、D65，白为 1，按中性块对齐曝光，避开反光和剪切。请勿直接填写 Log 或 sRGB 编码数值。CSV 每行对应一块，表头如下。

```csv
measured_r,measured_g,measured_b,target_r,target_g,target_b
```

在源码目录运行以下命令。保留几块未参与拟合的色块供验证，优先检查肤色和高饱和颜色。数据不足时可以省略验证文件，但不应据此判断标定精度。

```powershell
python tools/fit_ccm.py patches.csv --validation held_out.csv -o matrix.txt
```

确认留出样本的误差有改善后，将 matrix.txt 里的三行数字粘贴到 **色卡矩阵** 并应用。顶部 WB 旁的圆点表示有自定义校正。矩阵在当前镜头下跨重启保存，恢复自动白平衡不会删除它。更换光源后重新验证，或点 **清除校正**。导入的矩阵作用于相机白平衡和相机矩阵之后的线性 Rec.709，在转换至目标 Log 色域之前生效。

## 1.6.0 电脑验证

测试使用桌面 WebGL2 运行应用实际生成的 GLSL，覆盖四种 Log、四种 Bayer 排列、待机及录制。没有连接手机。数据是在 HEVC 编码前测量的，不能推断手机的持续帧率、功耗或机内编码后的细节。

- 合成白光逐渐提高曝光，1.5.1 的 S-Log3 色度最大偏离中性 29 个码值，1.6.0 为 0。额外测试了 Gr 与 Gb 增益不同的饱和亮面。纯红、纯绿和纯蓝亮光用例仍保留颜色。
- 使用此前已保存在电脑的一帧 X200s 主摄 DNG，按该帧黑白电平和 AsShotNeutral 白平衡，对两版使用相同的单位相机矩阵以隔离算法。4K 裁切中有 30,070 个色度取样点的整个 4 × 4 邻域均达到白电平。旧版这些点的平均 Cb、Cr 为 533、524，新版全部为 512、512。该帧与后来比较的两段 MP4 分属不同拍摄。此项只验证全饱和区域回到中性，未测量相机色彩准确性。
- 四组黑白阶跃使用不同方向和像素相位。表中为边缘附近对理想 S-Log3 亮度的平均绝对误差，单位为 10 位码值，越低越好。两版都未出现超出两侧平台的亮度过冲。合成边缘结果无法保证实际场景没有彩边、锯齿或细密纹理伪影。

| 边缘斜率 | 1.5.1 | 1.6.0 |
| --- | ---: | ---: |
| 0 | 27.30 | 5.40 |
| 0.18 | 37.53 | 14.36 |
| 0.45 | 42.78 | 25.98 |
| 1 | 43.55 | 32.45 |

灰卡拒绝与重测、矩阵导入、四种排列的 RAW 斑马检测、码率上限与容量估算、18 fps 时间轴和 60 组 LUT 均通过相应离线测试。源码里的 tools/check_sensor.py 可生成独立 WebGL2 检查页。实际拍摄仍需核对曝光、颜色、三通道警示和手机热稳定性。1.6.0 未做实机色卡拟合，也未测手机的 100、150、200 Mbps 档位。

## 把当前 LUT 另存为相册副本

1. 进入任意 Log 录像模式，点左下角 **素材**，打开原帧录制的视频。可暂停，也可以拖到有代表性的画面。
2. 点顶部曲线名确认输入。选底部的 **Standard 709、50D、500T、K64** 或其他风格，并调整 EV。点「灰片」和「还原」做前后对比。
3. 点 **右上角「导出」→「另存到相册」**，在前台等到提示完成。应用按当前输入曲线、曝光补偿和 LUT 处理整段视频，暂停位置不影响导出范围。只选灰片时先提示选择 LUT。取消、锁屏或离开页面会中止任务。
4. 系统相册的 `Movies/RawFrame/` 里，`RFLOG_` 开头的是原始灰片，`RFLOOK_` 开头的是带风格的副本。应用的素材列表保留原始 Log，避免将已经调色的成片再次当作 Log 处理。顶部「原片」通过系统播放器打开所选的灰片。

**成片规格**为 3840 × 2160、HEVC Main10、10 位 4:2:0、全范围、BT.709 SDR、无音轨的 MP4。保留原片帧率、时间轴和方向。导出是一次有损重编码。副本已经包含 LUT，无需再次套用。曝光和色彩需要重新调整时，请回到原灰片。

仅支持本应用录制的单轨 4K 10 位 Log MP4。原片以只读方式打开。应用先创建新的未发布文件，导出后核验帧数、时间、尺寸、方向、10 位码流和首尾可解码性，再发布到相册。失败或取消时只清理这次的临时副本。保留充足可用空间，长视频请注意设备温度。

## 录像和监看

**首次试拍 RF-Log 可用 1×、30 fps。** 点取景下方的「灰片 ▾」或当前风格按钮，左右滑动浏览 LUT。点选即刻预览，点「完成」回到曝光控制。长按刚才的风格按钮，在灰片与上次使用的 LUT 之间快速切换。灰片保留彩色，画面看起来偏灰、对比度低。

## 拍摄顺序

1. 录制前，点取景下沿的 **1× / 3×**。选中的镜头高亮。3× 指定 13.3 mm 物理长焦，以传感器 ID 和 RAW 时间戳配对。长焦未确认时会提示错误，可切回 1×。两颗镜头不能在一段录像中切换。
2. 点红键上方的格式栏选曲线。也可以选 CinemaDNG 的 16 位、紧凑 10 位或无损 JPEG。右下角选择 18、24 或 30 fps。18 fps 仅在 Log MP4 模式提供。**Log MP4 仅有视频轨，不录音。**
3. 点取景画面对焦。点「自动」锁定当前快门和 ISO，再分别调整。也可直接点其中一项，另一项随之锁定。点「手动」恢复自动曝光。30 fps 可从 1/60 秒开始，24 fps 可从 1/48 秒开始。室内灯光闪烁时可对比 1/50、1/100 秒。控件显示设定值，左下角显示相机回报值。
4. **点红键开始，再点停止。** 长按红键会保存 2 秒短片。开拍时的手机姿态决定 MP4 的旋转标记。切到后台或锁屏会停录，请等封装结束。相册里的正式录像在 `Movies/RawFrame/`，也可以从应用左下角的「素材」进入。
5. 录制中可以切换 LUT、波形和斑马纹。**原片始终是选定曲线的彩色 Log，并包含录制时的曝光设置**，不会写入风格、网格、波形或斑马纹。选黑白时，后期仍有彩色原片。DNG 保存原始数据，3× 的 DNG 取景是从 RAW 抽样的近似色彩。

## 从「素材」回放带 LUT 的灰片

打开任一种 Log 录制模式，点左下角 **素材**，选择已拍好的 MP4。应用会在手机上解码并实时套用监看 LUT。回放时会释放相机。回到拍摄页后重新取景。

- 底部可以左右滑动切换风格。暂停后依然可以换 LUT。拖动进度条定位，点右侧「灰片 / 还原」直接对比。轻点画面隐藏或显示控制栏。
- 从 1.4 开始，新片优先使用停录时的风格。停录时若为灰片，1.8 起首次回放默认使用 Standard 709。选择别的 LUT 后，应用会记住这条片子上次使用的非灰片风格。旧片若没有对应记录，会使用当前监看风格或 Standard 709。
- 1.7 起优先读取片内曲线标记，缺失时按文件名识别。手动选择优先。早期未写曲线名称的片子默认用 S-Log3。若颜色明显异常，点顶部曲线名称核对输入设置，或点「原片」查看原始 MP4。
- 回放时换 LUT 只影响预览。需要带风格的视频时请单独点「导出」。显示器、硬件解码、插值方式和二次编码可能使手机与电脑观感略有差异。

## 18 fps 复古模式

点右下角 **FPS → 18 fps · 复古**，可同时试「Amber」或「Chrome」。若要接近 180° 快门，手动选择 1/36 秒，再根据实际亮度调 ISO。调快门和帧率不会自动切换色彩风格。文件名以 `_18p.mp4` 结尾。

X200s 的 Camera2 帧率列表没有固定 18 档。自动曝光以 30 fps 为采集目标，手动模式申请约 55.56 ms 的帧周期。两者都依据实际传感器时间戳选取画面，把选中帧安排到每秒 18 格的时间轴上，按原速播放。源帧率较高时会有规律地跳过多余帧，运动节奏可能比原生 18 帧更不均匀。真有采集停顿时保留时间间隔。日志里的 playback_us 是相对于首帧的播放时间，planned_skips 是本帧前主动略过的源帧数。

## 16 种风格从哪里来

风格由本项目的公式生成。先按录制曲线解码，转入线性 Rec.709 色域，再进行明暗和色相处理。机内预览使用量化的 33³ RGB 网格。实际导出由同一组公式生成浮点网格，经半精度浮点 3D 纹理插值后直接写入 P010。此前使用的风格编号保持不变，新名字在机内和桌面保持对应。

| 编号 | 名称 | 建议比较的画面 | 桌面后缀 |
|---|---|---|---|
| 13 | 50D | 日间自然光，浅色墙面、树叶与肤色 | 50D |
| 14 | 500T | 混合夜景，暖灯区域和蓝色暗部 | 500T |
| 15 | K64 | 强烈日照下的红色、蓝天和暗部层次 | K64 |
| 10 | Neg D | 柔和肤色，阴影略偏青绿 | NegD |
| 11 | Neg T | 灯光场景的蓝影和偏黄高光 | NegT |
| 12 | Print | 银幕印片风格，深黑与冷暖分离 | Print |
| 16 | Standard 709 | 明亮中灰、保留亮部层次 | Standard709 |
| 1 | Soft 709 | 基准还原，柔和高光 | Soft709 |
| 2 | Amber | 冷影暖光，轻微抬黑 | Amber |
| 3 | Mono | 建筑与人像的黑白光影 | Mono |
| 4 | Air | 明亮蓝天和轻盈绿植 | Air |
| 5 | Teal | 冷背景与暖肤色 | Teal |
| 6 | Neon | 蓝紫灯光和霓虹反光 | Neon |
| 7 | Bleach | 低饱和、钢灰和高对比 | Bleach |
| 8 | Portrait | 粉杏肤色和柔和高光 | Portrait |
| 9 | Chrome | 深黑和饱和的红绿 | Chrome |

### 胶片模拟的边界

- 50D 参考 [Kodak VISION3 50D 5203 / 7203 技术资料](https://www.kodak.com/content/products-brochures/motion-picture/KODAK-VISION3-50D-5203-7203-technical-information.pdf)。原胶片以 5500 K 日光为基准。模拟采用两层随曝光上升的密度响应，保留清晰的中间调。
- 500T 参考 [Kodak VISION3 500T 5219 / 7219 技术资料](https://www.kodak.com/content/products-brochures/motion-picture/KODAK-VISION3-5219-7219-technical-information.pdf)。原胶片以 3200 K 钨丝灯为基准。模拟调整高光响应与色彩分离，保留灯光颜色。
- K64 参考 [Kodak E-88，Kodachrome 64 反转片资料存档](https://125px.com/docs/film/kodak/e88-2005_09.pdf#page=4)，采用随曝光下降的密度曲线，再按相对透射率计算投影观感。
- Neg D、Neg T 和 Print 是三种通用色彩模拟。有关印片的感光层响应，可以参考 [Kodak 2383 / 3383 技术资料](https://www.kodak.com/content/products-brochures/motion-picture/KODAK-VISION-Color-Print-Film-2383-3383-technical-information.pdf#page=5)。

以上都是原创近似。色调、通道权重、明暗响应和模拟扫描条件由本项目设定，没有对原胶卷做逐色测量，也没有使用 Kodak 或商业调色软件的 LUT 文件。没有加入颗粒、光晕、漏光和门片抖动。名字里的速度或光源只表达参考方向，不会自动更改 ISO 或白平衡。

## 录制曲线与曝光

点红键上方的格式栏切换录制曲线。这里的选择会写进像素，风格栏只改预览。手机的斑马纹和波形都按 LUT 前的 10 位全范围亮度计算。下面是公式参考值，实际灰卡读数还受光照、曝光和手机的颜色处理影响。

| 格式 | 后期输入色域 | 黑 / 18% 灰 / 90% 白，10 位码值 | 中灰 / 白，波形约值 |
|---|---|---|---|
| RF-Log v1 | BT.2020 D65 | 64 / 401 / 659 | 39% / 64% |
| [S-Log3](https://pro.sony/s3/cms-static-content/uploadfile/06/1237494271406.pdf#page=6) | S-Gamut3.Cine | 95 / 420 / 598 | 41% / 58% |
| [S-Log2](https://colour.readthedocs.io/en/v0.4.7/_modules/colour/models/rgb/transfer_functions/sony.html#log_encoding_SLog2) | S-Gamut | 90 / 347 / 582 | 34% / 57% |
| [V-Log](https://pro-av.panasonic.net/jp/cinema_camera_varicam_eva/support/pdf/VARICAM_V-Log_V-Gamut.pdf#page=4) | V-Gamut | 128 / 433 / 602 | 42% / 59% |
| [LogC3](https://www.arri.com/resource/blob/31918/66f56e6abb6e5b6553929edf9aa7483e/2017-03-alexa-logc-curve-in-vfx-data.pdf#page=9) | ARRI Wide Gamut 3 | 95 / 400 / 572 | 39% / 56% |

LogC3 用 SUP 3.x 的 EI 800 场景曝光公式，手机 ISO 仍可自由选。波形横轴对应取景画面从左到右的位置。斑马纹提示超过阈值的像素，不能单独判断某一感光通道是否已饱和。取景约 640 × 360，30 fps 录制时监看目标约 15 fps，24 fps 时约 12 fps。

## 在电脑上还原监看

1. 原片共用 RFLOG_ 前缀。请看日期和时间之后的曲线代号。例如 `RFLOG_…_SLOG3_3x.mp4` 是 S-Log3 长焦片，`RFLOG_…_RFLOG_1x.mp4` 是 RF-Log 主摄片。源码可生成 5 条曲线各 16 种风格。1.8 的桌面包提供全部 80 份 LUT。
2. 确认素材使用 **Full / 全范围**。手动套 LUT 时，在未经其他色彩空间转换的 Log RGB 上应用**一份**匹配的 .cube。这些文件都包含从 Log 到显示的完整变换，不需要先套 709。调色软件已经自动将输入转成 Rec.709 时，请先关闭该转换，避免重复还原。
3. 若软件原生支持录制曲线，可按上表指定输入曲线和色域。RF-Log 请遵照文首方法。RF-Log 用 BT.2020 非恒定亮度 YCbCr 矩阵，其余四种采用 BT.709 矩阵。手机 LUT 使用 33³ 网格，显示量化、插值和屏幕会影响电脑与手机的观感。

## 画质与实测边界

应用将 4096 × 3072 Bayer RAW 居中裁为 3840 × 2160，结合黑白电平、白平衡、去马赛克和 Camera2 颜色矩阵，编码为 HEVC Main10、4:2:0 全范围视频。长焦采用 GRBG 排列，若缺少白平衡或颜色矩阵，会尝试读取同一帧的逻辑相机结果并记录次数。Log MP4 是有损视频。各曲线只改变信号映射，传感器的原生动态范围不变。颜色未经 X200s 实拍色卡标定，不能等同于对应品牌相机的成像。

主摄在 1.2 版通过 USB 连接测试，S-Log3 4K30 录至 9 分 40 秒左右因系统温控停止，未达到连续 10 分钟目标。1.6.0 延续临界热状态自动释放相机的处理。长焦已在此前单帧测试中确认能输出 RAW。新版长焦的连续录像、曝光响应和稳定帧率仍待实拍确认。已在电脑上用合成数据验证 18 fps 时间轴、LUT 节点和回放着色器。没有在手机上试录 18 fps、播放私人素材或复测新版长录。

## 1.5.1 的 X200s 实机核验

1.5.1 版在手机上对四段合成图像做了实际编解码及 LUT 处理。每段约一秒，输入和输出时长一致。颜色误差是对解码后 10 个中性阶梯的 RGB8 读数，与 LUT 理论值比较得到的最大单通道差值。输出位深另从 HEVC SPS 验证。

| 输入与风格 | 帧率 | 方向 | 输入 / 输出帧数 | 最大差值 |
|---|---:|---:|---:|---:|
| S-Log3 → 50D | 18 | 90° | 21 / 21 | 1 / 255 |
| S-Log2 → 500T | 24 | 270° | 27 / 27 | 2 / 255 |
| V-Log → K64 | 30 | 0° | 33 / 33 | 3 / 255 |
| LogC3 → Soft 709 | 30 | 180° | 33 / 33 | 1 / 255 |

四组均走 P010 硬解、浮点 LUT 和 P010 硬编，输出为 HEVC Main10，亮度和色度均为 10 位。备用的系统纹理解码路径没有在本轮触发，使用时会注明其中间精度由系统决定。测试未访问个人素材，输出保留在未发布状态完成校验后即删除。正式副本在相册发布后的显示和长片导出仍待验证。

回放页在 1260 × 2800 竖屏及双向横屏均通过系统栏边界检查。顶部控件在系统安全区内额外留出 21 像素，底部留出 28 像素。

## 统计与自测

正常视频和临时测试的报告都在 `Android/media/lab.x200s.raw/MovieReports/`。frames.csv 包含传感器时间戳、帧号、ISO、曝光、镜头编号和监看状态。movie.json 记录录制曲线、色域、码率、编码、白平衡和温控信息。zebra 为 101 表示 RAW RGB 警示模式，其他非零值是亮度百分比。view_mode 里的 0 为灰片，其余 1 至 16 按上表编号对应风格。

若自行使用格式栏中的「10 分钟长测」，请先选 30 fps。测试临时设为 ISO 400 和 1/60 秒，启用波形与 70% 斑马。它会检查 MP4 采样表并解码首尾，然后删除本次临时录像。**要保留正式视频，请使用红色录制键。**

源码包内可运行以下命令核查统计、重新生成 80 份桌面 LUT。构建方法与早期 DNG、USB 工具见 USAGE.md。源码不含签名密钥。

```powershell
python -B -X utf8 tools/check_video.py "测试报告目录" --save
python -B -X utf8 tools/monitor_lut.py --all luts
python -B -X utf8 tools/looks.py luts
python -B -X utf8 tools/check_looks.py
javac -encoding UTF-8 -d ..\rawcine_build\clocktest src\lab\x200s\raw\RetroClock.java tools\RetroClockTest.java
java -cp ..\rawcine_build\clocktest lab.x200s.raw.RetroClockTest
```

复核 RF-Log 合成片需 JDK 17、Python 3 和包含 libx265 的 FFmpeg、ffprobe。将 JAVA_HOME 指向 JDK 目录。为避免覆盖已有结果，请使用新的输出目录。

```powershell
python -B -X utf8 tools/rflog_chart.py ../RFLog-check
python -B -X utf8 tools/resolve/test_resolve.py
```
