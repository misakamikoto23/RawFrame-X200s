# 原帧 RAW · 通用 Camera2、多帧 Bayer 超分与 vivo X200s 相机工程

## 文档门户（推荐入口）

项目总览、竞品与体验设计、设备兼容矩阵、系统架构与目录规范、JSON Schema、架构决策（ADR）、后续详细工作计划以及研究归档集中在 **[HTML 工程文档](docs/index.html)**（本地双击即开，零构建、零外部 CDN，支持 `/` 全站搜索）。

- 详细维护与研究文档一律维护在 `docs/`（HTML-first），随项目推进同步演进；协作与同步规则见 [AGENTS.md](AGENTS.md)。
- 历史版本的 Markdown 指南与早期实验原型已只读归档在 `archive/`，完整检索索引见 [研究资料与历史归档](docs/research/index.html)。

---

## 当前基线

- **Android 主应用**：**原帧 RAW 1.18.0**（包名 `lab.x200s.raw`，`minSdkVersion=30`，源码位于 [apps/android/](apps/android/)）。通用模式按镜头匹配 RAW、JPEG、三张 HDR、16 / 32 / 64 张多帧超分、48 张 HDR 超分及 SDR / RAW→Log（8 位）/ HLG10 录像，支持 C++ 多尺度局部配准、点按对焦与预览端 LUT 监看；vivo X200s 专用路径保留 4K 10 位 Log、LUT 导出与原有多帧超分。OnePlus Ace 2 与 Sony Xperia 5 III 仍待真机验证。
- **共享 C++ 核心**：`core/` v1.0.0（[rawframe_core.h](core/include/rawframe_core.h)），零 JNI/平台依赖，已通过 CMake + CTest 主机合成回归。
- **iOS / iPadOS**：当前**尚未实现**（[apps/ios/](apps/ios/) 仅为 Phase 2 技术验证占位）。

## 仓库目录结构

| 目录 | 职责 |
| --- | --- |
| [apps/android/](apps/android/) | Android 1.18.0 主产品应用（Java、Camera2、JNI、构建与单测） |
| [apps/ios/](apps/ios/) | Phase 2 iOS POC 占位（待 Bayer RAW 探针启动） |
| [core/](core/) | 跨平台共享 C++17 Bayer 多帧配准/融合核心、稳定 C ABI 与 CMake 测试 |
| [schemas/](schemas/) | 版本化 JSON Schema（`capture.json`、`frames.csv`、`movie.json`、设备能力报告） |
| [tools/](tools/) | 统一主机测试入口、文档校验器、离线 [LUT 预览](tools/lut-preview/looks.html)、[Resolve 还原助手](tools/resolve/README.md) 与报告生成器 |
| [docs/](docs/) | HTML 工程文档门户（单一真相源，由 `docs/assets/site-manifest.js` 驱动） |
| [research/experiments/](research/experiments/) | 受控新实验记录区（`EXP-YYYYMMDD-*.html`） |
| [archive/](archive/) | 只读冻结归档：`legacy-work/`（早期原型）与 `legacy-outputs/`（v1.2–v1.18.0 历史指南与实测） |

## 常用验证与构建命令

### 1. 主机统一回归（macOS / Linux / Windows，无需手机或 Android SDK）

```bash
python3 tools/run_host_tests.py --strict-docs
```

覆盖：`core/` CMake + `CoreAbiTest`、C++ 动态配准/融合/高光回归、14 项纯 Java 单测（含 DNG 恢复、拍前预算与陀螺仪提示）、4 份 JSON Schema 语法与元信息、Python 脚本语法与 HTML 文档全站链接/锚点/Manifest 校验。加 `--full` 可附跑全分辨率 `ShiftAlignTest` / `ShiftMergeTest`。

单独运行文档校验或 Resolve 脚本单测：

```bash
python3 tools/check_docs.py --strict-manifest
python3 tools/resolve/test_resolve.py
```

### 2. Android Debug 构建（macOS / Linux / Windows）

配置 JDK 17（`JAVA_HOME`）与 Android SDK（`ANDROID_HOME` 或根目录 `local.properties` 的 `sdk.dir`），在仓库根目录运行：

```bash
sdkmanager "platforms;android-37.0" "build-tools;36.0.0" "platform-tools" "ndk;28.2.13676358" "cmake;3.22.1"
./gradlew assembleDebug lint
```

Windows 使用 `gradlew.bat`。产物：`apps/android/build/outputs/apk/debug/android-debug.apk`。旧命令 `python3 apps/android/build.py [--portable-only]` 已转调 Wrapper，保留旧输出名与 `RAWFRAME_BUILD_DIR`。

> **覆盖安装前先恢复原签名。** 用 `RAWFRAME_KEYS_DIR` 指向含 `debug.p12` 与 `debug.pass` 的备份目录，或按[签名查找顺序](docs/architecture.html#android-build)配置。全新机器默认使用本机 Debug 证书，不可据此覆盖原签名包。

## 现行 Android 详细说明（待逐项迁入 HTML 文档）

- [通用相机使用指南](apps/android/COMPATIBILITY.md)
- [拍摄历史与摇摇乐](apps/android/SHIFT.md)
- [拍摄、回放与 LUT 导出指南](apps/android/README.md)
- [X200s 防抖控制与回读](apps/android/X200s-OIS.md)

实拍素材、手机原厂应用、签名文件、SDK、APK 与构建缓存均不入库。
