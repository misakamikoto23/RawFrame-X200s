# 原帧 RAW · 通用 Camera2 与 vivo X200s 相机实验

当前开发版本为 **原帧 RAW 1.18.0**，应用包名为 `lab.x200s.raw`，最低支持 Android 11。通用模式按镜头匹配 RAW、JPEG、三张 HDR、16 / 32 / 64 张超分、48 张 HDR 超分，以及 SDR、RAW 转 Log 和 HLG10 录像。RAW 转 Log 可使用 H.264 或 HEVC，编码输入为 8 位。X200s 专用模式保留 10 位 Log、LUT 监看和原有多帧超分。通用模式使用 C++ 多尺度配准、局部运动网格和全分辨率线性 DNG / JPEG，保留点按对焦及 LUT 监看。已通过桌面合成 RAW 与 JNI 测试。OnePlus Ace 2 与 Xperia 5 III 仍待真机验证。

## 从这里开始

- [通用相机使用指南](work/rawcine/COMPATIBILITY.md) 介绍首次检测、RAW 格式匹配、连拍速度与间隔测量、HDR 与超分拍摄、Log 和 HLG10 录像。
- [拍摄历史与摇摇乐](work/rawcine/SHIFT.md) 介绍分组管理、原片备份、清理范围和 X200s 多帧拍摄。
- [拍摄、回放与 LUT 导出指南](work/rawcine/README.md) 介绍如何保留 Log 原片并导出调色副本。
- [RF-Log v1 达芬奇还原助手](work/rawcine/tools/resolve/README.md) 可在调色页读取 MP4 内嵌标记，经确认套用 Soft 709。
- [X200s 防抖控制与回读](work/rawcine/X200s-OIS.md) 整理光学和电子防抖的控制边界。
- [主应用源码](work/rawcine/) 包含 Camera2 采集、RAW 写入、Log 录制、实时监看与 4K 10 位导出。
- [离线 LUT 预览](work/rawcine_build/film_web/looks.html) 可在本地浏览器打开。50D、500T、K64 是自制风格近似。
- [合成素材导出测试](outputs/RawFrame-1.5.1-Export-Test.json)、[长录测试](outputs/RawFrame-4K30-report.html) 和 [4K60 分析](outputs/X200s-4K60分析.md) 记录了各自测试条件下的结果。历史报告对应当时的应用版本。

## Windows 构建与验证

在仓库根目录使用 Python 3 运行 `python work/rawcine/build.py`。设置 `JAVA_HOME` 指向 JDK 17，`ANDROID_HOME` 指向装有 Android 35 平台和 Build Tools 35.0.0 的 SDK，`LLVM_BIN` 指向包含 `clang++.exe` 和 `ld.lld.exe` 的目录。追加 `--portable-only` 可跳过所有原生库，构建 Java 兼容测试包。具体依赖和输出路径见 [构建脚本](work/rawcine/build.py)。

**覆盖安装需要原签名。** 仓库不含签名密钥。换电脑时先从自己的安全备份恢复原有的 `work/raw_keys/`。缺少原密钥时，构建脚本生成的新签名无法覆盖手机上的旧版。

可运行 `python work/rawcine/tools/check_looks.py` 在电脑上核对 LUT 预览与导出算法。帧率测试见 [RetroClockTest.java](work/rawcine/tools/RetroClockTest.java)。

## 实验项目

| 目录 | 内容 |
| --- | --- |
| `work/x200-pro`、`work/probe` | HDR 原型与 Camera2 能力检测 |
| `work/duet`、`work/duet2`、`work/ev` | 双摄录制、融合与独立曝光实验 |
| `work/log`、`work/slog` | Log 处理与编码测试 |
| `work/raw`、`work/rawnext` | 早期 RAW 录制与存储实验 |
| `work/align_qa`、`work/sof3test`、`work/verifytest` | 对齐、无损压缩与文件校验测试 |
| `outputs` | 各阶段使用说明和测试报告 |

实拍素材、手机原厂应用、签名文件、SDK、APK 和构建缓存均未归档。部分历史分析脚本需要另备本机测试数据。
