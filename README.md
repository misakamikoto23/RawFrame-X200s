<div align="center">

<h1>原帧 RAW · RawFrame</h1>

<p><strong>手持连拍，保留 RAW 原片，在手机上合成 Linear DNG 与 JPEG。</strong></p>
<p>Android 11+ · Camera2 · 多帧超分与 HDR · Log 录像</p>

<p>
  <a href="docs/index.html">工程文档</a> ·
  <a href="#功能亮点">功能亮点</a> ·
  <a href="#界面展示">界面展示</a> ·
  <a href="#第一次拍摄">第一次拍摄</a> ·
  <a href="#从源码构建">源码构建</a> ·
  <a href="docs/roadmap.html#phase1-next">下一步计划</a>
</p>

</div>

## 项目概览

原帧 RAW 是一款面向静物摄影的 Android 相机。它利用自然手持产生的微小位移，对齐并融合多张 Bayer RAW。原片存完就能拍下一组，后台按顺序合成。若可用帧或位移不足，通用模式会保留原片并提示如何重拍。

**[下载 1.18.0 预发布版](https://github.com/misakamikoto23/RawFrame-X200s/releases/tag/rawframe-v1.18.0)**（`ab204da`）｜下方截图来自 `main` 开发版。要使用场景预设、后台融合和新版设备检测，请[从源码构建](#从源码构建)。

## 功能亮点

| 场景 | 可以做什么 |
| --- | --- |
| 检查镜头 | 逐镜头查看 RAW 格式、尺寸、可选模式和禁用原因，导出脱敏 JSON。 |
| 手持拍静物 | 选择 16 / 32 / 64 张超分；大光比场景可选三张 HDR 或 48 张 HDR 超分。 |
| 取景与曝光 | 点按对焦、滑动调节 EV，按需打开九宫格、双轴水平仪、直方图和高光斑马纹。 |
| 录像与监看 | 通用模式按设备能力提供 SDR、RAW 转 8 位 Log 或 HLG10，录像无声。预览 LUT 不写入原片。 |
| 回看与恢复 | 在历史中查看配准帧数、排队和处理时间，另存 Linear DNG，或在中断后重试。 |

**设备差异：** 通用模式取决于每颗镜头实际开放的 Camera2 能力。vivo X200s 另有 1× / 3× 专用路径、CinemaDNG 与 4K 10 位 Log。旧版实测不能替代当前构建复测，详见[设备兼容矩阵](docs/compatibility.html#oem-qa)。

## 界面展示

<p align="center">
  <a href="docs/assets/screenshots/lenses.png"><img src="docs/assets/screenshots/lenses.png" width="23%" alt="设备检测：分镜头查看 Bayer RAW 声明和待验证模式" /></a>
  <a href="docs/assets/screenshots/scenes.png"><img src="docs/assets/screenshots/scenes.png" width="23%" alt="取景器下方的四个场景预设与实时直方图" /></a>
  <a href="docs/assets/screenshots/handheld.png"><img src="docs/assets/screenshots/handheld.png" width="23%" alt="16 张超分采集中，显示手持提示环、帧序和空间预算" /></a>
  <a href="docs/assets/screenshots/history.png"><img src="docs/assets/screenshots/history.png" width="23%" alt="历史详情：合成测试组的配准统计、处理耗时和 DNG 导出入口" /></a>
</p>

<p align="center"><strong>设备检测 → 场景选择 → 手持连拍 → 历史详情</strong> · 点击图片查看原图</p>

截图取自 Android 17 模拟器。取景画面来自模拟器内置场景，历史详情来自另一组合成测试数据，不代表真机画质或耗时。

## 第一次拍摄

1. 授予相机权限，在通用模式点 **设备检测** 查看哪些镜头开放 Bayer RAW。返回取景页，点快门上方的镜头名称切换镜头。
2. 点 **场景 → 手持细节**，确认显示 **超分 16**。普通的「连拍 16 张」只保存原片。
3. 对准光线充足、有细节的静物，点按对焦后按一次快门。保持取景页在前台，自然握稳，不必刻意晃动。环形进度表示已保存的原片数量。
4. 看到「可继续拍摄」后即可拍下一组。到 **历史 → 照片** 查看结果。合成成功后可另存 Linear DNG；相册 JPEG 位于 `Pictures/RawFrame/`。

超分输出的宽和高各为原来的 2 倍，不等于光学解析力翻倍。不同显影器的默认亮度可能不同，见[三款显影器的合成样本对照](research/experiments/EXP-20261223-linear-dng.html#results)。

## 架构与目录

[Android 应用](apps/android/) 负责 Camera2 采集、后台任务和文件保存；[共享核心](core/) 只处理 Bayer 配准与融合，提供 [C ABI 1.0.0](core/include/rawframe_core.h)。Android JNI 尚未统一切换到 C ABI。[iOS](apps/ios/) 目前仅为占位目录。

[数据契约](schemas/) · [主机工具](tools/) · [LUT 预览](tools/lut-preview/looks.html) · [Resolve 还原助手](tools/resolve/README.md) · [实验记录](research/experiments/) · [只读归档](archive/)

## 从源码构建

准备 JDK 17 和 Android SDK 命令行工具，设置 `JAVA_HOME`、`ANDROID_HOME`，将 `sdkmanager` 加入 `PATH`。在仓库根目录运行：

```bash
sdkmanager "platforms;android-37.0" "build-tools;36.0.0" "platform-tools"
sdkmanager "ndk;28.2.13676358" "cmake;3.22.1"
./gradlew assembleDebug lint
```

Windows 使用 `gradlew.bat`。调试包：`apps/android/build/outputs/apk/debug/android-debug.apk`，包名 `lab.x200s.raw`。

**覆盖安装须使用相同签名。** 通过 `RAWFRAME_KEYS_DIR` 指定原签名目录；新机器的默认 Debug 证书不能替代原证书。详见[签名恢复与旧版构建入口](docs/architecture.html#android-build)。

## 验证与文档

```bash
python3 tools/run_host_tests.py --strict-docs
python3 tools/resolve/test_resolve.py
```

主机回归不需要 Android SDK。第一条命令加 `--full` 可运行全分辨率测试。仅改文档可运行 `python3 tools/check_docs.py --strict-manifest`。[CI](.github/workflows/ci.yml) 另做 Android 构建、Lint 和 APK 检查，不代替真机实拍。

克隆后直接打开 [docs/index.html](docs/index.html)，按 `/` 搜索离线文档。[系统架构](docs/architecture.html) · [实机协议](docs/schemas.html#device-protocol) · [路线图](docs/roadmap.html) · [变更日志](docs/changelog.html) · [协作规则](AGENTS.md)

<details>
<summary>1.18.0 旧版操作指南（界面与开发版有差异）</summary>

[通用相机](apps/android/COMPATIBILITY.md) · [拍摄历史与摇摇乐](apps/android/SHIFT.md) · [拍摄、回放与 LUT 导出](apps/android/README.md) · [X200s 防抖控制](apps/android/X200s-OIS.md)

</details>

## 数据与隐私

拍摄和融合在本机完成。设备检测导出的报告不含照片、定位或设备唯一标识。反馈兼容性问题时，请附脱敏报告和复现步骤，不要提交原片、视频或签名密钥。
