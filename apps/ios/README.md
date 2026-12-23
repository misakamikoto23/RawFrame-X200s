# RawFrame iOS (`apps/ios/`) — Phase 2 占位说明

**当前状态：尚未实现（No Xcode project or AVFoundation implementation yet）。**

根据 [ADR-0002](../../docs/adr/index.html#adr-0002)、[ADR-0003](../../docs/adr/index.html#adr-0003) 与 [后续详细工作计划](../../docs/roadmap.html)，`apps/ios/` 将在 **Phase 2** 启动，按以下顺序验证：

1. **前置门控**：Android 基线完成 Gradle/CI 迁移且 JNI 收口至 `core/include/rawframe_core.h`。
2. **第一步（POC 探针）**：建立 Swift + AVFoundation 最小工程，逐物理镜头探测 `availableRawPhotoPixelFormatTypes`，**严格区分 Bayer RAW 与 Apple ProRAW**，导出符合 `schemas/capability-report.schema.json` 的结构化报告。
3. **第二步（单帧与离线核心调用）**：通过 Swift Bridging Header 引入 `../../core/include/rawframe_core.h`，验证同一合成 Bayer fixture 在 Android JNI 与 iOS Swift 下输出一致。
4. **第三步（决策门控）**：在 3–4 台不同代际 iPhone 上完成三轮连拍与 DNG 外部显影实测；若连拍间隔与亚像素覆盖稳定达标，再开放机内多帧 SR Beta，否则优先提供单帧 RAW 采集 + 共享 Core 离线融合工作流。

规划的目录布局：
```text
apps/ios/
├── RawFrame.xcodeproj
└── Sources/
    ├── App/
    ├── Capture/    # AVFoundation 探针与 Bayer RAW 采集代理
    ├── Bridge/     # Swift ↔ rawframe_core.h 桥接
    ├── Library/    # Photos / Files / DNG 导出
    └── UI/
```
