# 镜头实验室 1.6.0 · X200s 主摄 RAW 转 S-Log3

这个检测版本增加了 30 秒 4K30 实时测试。它对传感器 RAW 进行去马赛克、白平衡和色域转换，按 S-Log3 公式编码后输出 P010 给 HEVC Main10 硬件编码器。测试不会保存实拍图像、视频或声音。HEVC 是有损编码。需完整保留 Bayer 采样值时，请使用 RAW 连录应用。

## 重复测量

- 在 V2458A 上打开镜头实验室，选择后置相机 0 以及「RAW → S-Log3 · 4K30 30 秒」。轻触开始实测，保持应用在前台，避免挡住镜头。完成后可导出 JSON。开机准备、合成图表、相机预热及排空时间另计。
- 单次 USB 测试限已经授权调试的本机，在前台启动并保留约三秒倒数。仅触发 S-Log3 测试。若是首次安装，请先打开一次应用并允许相机权限。调试时可依次执行下面的命令，完成后再读结果。导出报告时检查时间、应用版本与 method，避免发现上一次的结果时误用。

```powershell
adb shell run-as lab.x200s.probe touch files/slog3.test
adb shell am start -W -S -n lab.x200s.probe/.MainActivity
# 等待界面显示测试完成
adb exec-out run-as lab.x200s.probe cat files/slog3.json | Set-Content -Encoding utf8 slog3.json
python -B -X utf8 verify_slog.py slog3.json
python -B -X utf8 verify_log.py slog3.json
```

## 影像处理

1. Camera2 主摄 0 同时输出 4096 × 3072 RAW_SENSOR 与 640 × 480 YUV。YUV 在取出后释放，仅用于保持采集模式。传感器曝光使用 10 ms、ISO 200，帧周期目标 33.333 ms。核对回传活动物理 ID、快门、ISO 与帧序号。裁取居中的 3840 × 2160 区域。
2. 使用每个 Bayer 位置的黑电平、白电平和相机白平衡增益。GPU 做双线性去马赛克，逐帧使用相机的 3 × 3 CCM，从传感器 RGB 近似转换到线性 sRGB。缺少 CCM 或白平衡时终止。Camera2 回传矩阵只近似反映相机处理，见 [Android 颜色校正模式说明](https://developer.android.com/reference/android/hardware/camera2/CaptureResult#COLOR_CORRECTION_MODE)。
3. 使用 D65 白点将线性 sRGB 转入 S-Gamut3.Cine。采用原始版 S-Gamut3.Cine 三原色坐标，不含 VENICE 变体。转换发生在浮点线性域，计算中不把亮部截断到 1。色域参数见 [Sony 技术摘要第 7 页](https://pro.sony/s3/cms-static-content/uploadfile/06/1237494271406.pdf#page=7) 与 [矩阵参考](https://antlerpost.com/colour-spaces/SLog3.html)。verify_slog.py 根据红、绿、蓝色度坐标独立计算转换矩阵，再与手机上使用的数值比对。
4. [Sony 技术摘要第 5–6 页](https://pro.sony/s3/cms-static-content/uploadfile/06/1237494271406.pdf#page=6) 给出 S-Log3 的分段函数及全范围码值。输入按相对反射率解释。低于 0.01125 使用直线段，高于或等于该值时使用对数段。保留超过 1 的线性值，最终 RGB 通道限制在 0 到 1023，按全范围 BT.709 系数变换至 YCbCr 4:2:0 并打包为 10 位 P010。每四字节承载两个样本。应用不会把 95、420、598 二次缩放到 64–940。
5. MediaCodec 编码时请求 BT.709 矩阵、全范围及未指定传递函数。平台没有 S-Gamut3.Cine 与 S-Log3 对应的标准枚举，保存为成片前仍须处理色域及传递函数标记。解码后需按全范围 BT.709 矩阵还原 RGB 码值，再按 S-Gamut3.Cine 与 S-Log3 解释。画面色域仍需手动指定。检查实际 SPS，避免自动误判。这个测试仅取码流计数、位深和标签，随后释放输出。

## 如何读报告

- `gpu.ramp` 在同一 GPU 路径输入含 1024 个灰阶的合成 RGGB 图。检查量化误差、低位填零及单调性。低于黑电平的采样也进入曲线测试。
- `gpu.anchors.points` 包含 16 个合成灰阶和色块。黑、18% 灰、90% 白分别应得到 95、420、598，线性 1、2、4、8、16、32 分别应得到 610、688、766、845、924、1002。这些是编码前合成测试值。未使用灰卡标定 X200s 的曝光基准，相机实际拍摄的 18% 灰未必会落在 420。数值测试无法判定实拍动态范围、色准或索尼机型之间的调色匹配。
- `processWall` 统计每帧从排空就绪编码输出，到上传 RAW、GPU 计算、回读、提交 P010 及再次排空就绪输出的工作线程时间。比较平均值、P95、P99、超出 33.33 ms 的次数、开头与结尾三分之一平均时间。该数值含等待时间，硬件编码与采集可重叠。整体实时性须结合 input 和 output 的实际时间跨度及帧间隔。
- `gpu.gpuDrawTimer` 仅在设备提供且接受 GL_EXT_disjoint_timer_query 时可用，排除时钟不连续样本，单位 ms。count 为零时不可推断纯 GPU 耗时。`uploadWall`、`codecAcquireWall`、`readbackWall` 代表 CPU 观察的纹理上传、等待编码输入缓冲、同步回读耗时，不可与 GPU 计时直接相加。进程 CPU 时间没有包含独立系统相机和编码服务，热状态编号来自 Android PowerManager。
- `realtime` 要求输入与输出逐帧匹配，传感器帧率距 30 不超过 1%，首尾墙钟吞吐至少 29.4 fps，30 秒至少 870 帧，未见超过目标周期 1.5 倍的间断，合成测试和位深核验通过。`spsTransportConfirmed` 独立核对全范围、矩阵和 HDR 标签。未测预览显示、同时写 RAW、文件系统写入、音画同步或长录热稳定性。HEVC 压缩后的实际颜色误差仍需解码色卡验证。

## 构建

使用 Windows、JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0，设置 JAVA_HOME 和 ANDROID_HOME。将 PROBE_KEYS 指向包含自行管理的 debug.p12 和 debug.pass 的目录，密钥别名为 probe。运行 `python build.py` 将生成上一级 slog_build/X200s-SLog3-1.6.0.apk。源码不包含调试密钥，更新已有应用时需要相同签名。APK 包名为 lab.x200s.probe，声明相机权限。

以下为保留的 1.5.3 模式，均独立于上面的 S-Log3 测试。


## 保留的早期对照测试（自定义曲线）

1. 打开镜头实验室，选择后置 0。「Log · 4K24/30 每组 15 秒」比较 HLG 直出与带预览流的 RAW 转换，按 HLG30、RAW30、HLG24、RAW24 的顺序运行。保持手机稳定，对准明暗层次丰富的场景。点击开始实测，完成后导出报告。
2. 「Log 双路线 · 完整测试」包含合成灰阶、两种直出 HLG 帧率、RAW 吞吐基线、三个无预览流的连续 RAW 帧率及一项 HLG 明确标记的中间码流测试。单组采集约 3 秒。相机切换、预热与编码排空另计。
3. 「RAW 流程优化 · 七项对照」单独测试不同请求与输出组合。每种组合都经过同一套 GPU 转换与 4K 编码。交替试验在 30 次/秒的请求中每隔一次发出 RAW 目标，故 RAW 目标是 15 fps。
4. 进入后台会请求停止。演示版不进行长时间录制或连续温控测试。

### 早期对照测试的处理方式

- MainActivity 负责单独打开相机、串行调度、保存 JSON 及显示结果。log.test、rawPlus.test 和 longLog.test 仅用于获授权的 USB 调试，均为应用私有目录的一次性前台任务标记。普通外部启动 Intent 不会触发采集。
- HlgStream 首选带 HLG10 动态范围设置的 P010 ImageReader。直出若不可用则尝试内存 HEVC 中转。强制离线测试单独检查中间码流的编码和解码标记。设备返回未知 DataSpace 时按 BT.2020 有限范围 HLG 计算，需结合后续色卡测量确认。
- RawStream 获取 4096×3072 RAW_SENSOR，匹配时间戳，剔除预热。LogGpu 以 3840×2160 中心裁切为输出，使用黑电平、白电平、双线性去马赛克、相机白平衡增益和颜色校正矩阵，近似转入线性 BT.2020 并缩放至四分之一预留亮部空间。未校准暗角、畸变或噪声。
- 两路的自定义曲线均为 log2(1 + 255 × clamp(x,0,1)) / 8。其数学逆变换为 (2^(8y) − 1) / 255。逆变换仅在未截断区间内恢复曲线输入，不等同于还原传感器光量。
- GLES 将 10 位有限范围 Y 与 UV 分别打包在 16 位字的高 10 位，低 6 位补零。RGBA8 每四字节承载两个样本，不经过 8 位 RGB 量化。LogEncoder 使用 P010 直接缓冲区，检查硬编后的 HEVC SPS、时间戳、帧数和色彩标记。输出自定义曲线的标准 transfer 标记应为 unspecified。没有在播放器里套用标准 HLG 或厂商 Log。

