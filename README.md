# 原帧 RAW 与 vivo X200s 相机实验

当前版本为 **原帧 RAW 1.5.1**，应用包名为 `lab.x200s.raw`，版本标签为 `rawframe-v1.5.1`。

## 从这里开始

- [拍摄、回放与 LUT 导出指南](work/rawcine/README.md) 介绍如何保留 Log 原片并导出调色副本。
- [主应用源码](work/rawcine/) 包含 Camera2 采集、RAW 写入、Log 录制、实时监看与 4K 10 位导出。
- [离线 LUT 预览](work/rawcine_build/film_web/looks.html) 可在本地浏览器打开。50D、500T、K64 是自制风格近似。
- [合成素材导出测试](outputs/RawFrame-1.5.1-Export-Test.json)、[长录测试](outputs/RawFrame-4K30-report.html) 和 [4K60 分析](outputs/X200s-4K60分析.md) 记录了各自测试条件下的结果。历史报告对应当时的应用版本。

## Windows 构建与验证

在仓库根目录使用 Python 3 运行 `python work/rawcine/build.py`。设置 `JAVA_HOME` 指向 JDK 17，`ANDROID_HOME` 指向装有 Android 35 平台和 Build Tools 35.0.0 的 SDK，`LLVM_BIN` 指向包含 `clang++.exe` 和 `ld.lld.exe` 的目录。具体依赖和输出路径见 [构建脚本](work/rawcine/build.py)。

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
