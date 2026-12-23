/* RawFrame Engineering Documentation Manifest — Single Source of Truth
 *
 * Adding or updating a page? Edit ONLY this file and run:
 *   python3 tools/check_docs.py --strict-manifest
 *
 * Works offline over file:// and http:// with zero build step.
 */
window.RAWFRAME_DOCS = {
  siteName: "RAWFRAME",
  siteSubtitle: "ENGINEERING DOCS",
  baseline: {
    appVersion: "1.18.0",
    coreVersion: "1.0.0",
    schemaVersion: "1.0.0",
    updated: "2026-12-23"
  },
  groups: [
    {
      id: "overview",
      label: "概览 · Overview",
      items: [
        {
          id: "index",
          path: "index.html",
          title: "项目总览",
          kicker: "Dashboard",
          summary: "活基线状态、证据看板、四支柱路由与最近工程动态。",
          keywords: "首页 总览 状态 证据 基线 Android iOS 1.18.0 core"
        },
        {
          id: "changelog",
          path: "changelog.html",
          title: "演进与变更日志",
          kicker: "Changelog",
          summary: "目录重构、C++ 核心 C ABI 抽离、文档改版及 v1.2–1.18.0 里程碑。",
          keywords: "变更 日志 版本 changelog 1.18.0 重构 历史 里程碑"
        }
      ]
    },
    {
      id: "product",
      label: "产品与体验 · Product & UX",
      items: [
        {
          id: "product-ux",
          path: "product-ux.html",
          title: "竞品分析与体验设计",
          kicker: "Product & UX",
          summary: "竞品深剖（MotionCam / Halide / Lightroom / Blackmagic / Pixel）、真码 UX 审计与 P0–P2 功能构想。",
          keywords: "竞品 用户体验 UX 易用性 MotionCam Halide Lightroom Blackmagic Pixel 新功能 对焦 历史 导出"
        },
        {
          id: "compatibility",
          path: "compatibility.html",
          title: "设备兼容矩阵",
          kicker: "Compatibility",
          summary: "Android Camera2 / iOS AVFoundation 按镜头分级兼容、ProRAW 与 Bayer 区分及 API 36/37 门槛。",
          keywords: "兼容 设备 矩阵 Android iOS iPhone iPad X200s Ace2 Xperia Bayer ProRAW HLG10 API36 API37"
        }
      ]
    },
    {
      id: "engineering",
      label: "架构与工程 · Engineering",
      items: [
        {
          id: "architecture",
          path: "architecture.html",
          title: "系统架构与目录规范",
          kicker: "Architecture",
          summary: "采集/核心/发布数据流、重构后真实仓库目录图、模块职责边界与 C++ C ABI 接口。",
          keywords: "架构 目录 结构 apps core schemas tools archive C ABI JNI Swift Camera2 AVFoundation Gradle AGP NDK 签名"
        },
        {
          id: "schemas",
          path: "schemas.html",
          title: "数据契约与测试验证",
          kicker: "Schemas & QA",
          summary: "capture.json / frames.csv / movie.json / capability-report JSON Schema 与统一主机回归命令。",
          keywords: "schema json csv capture frames movie capability 测试 回归 CMake CTest Java host"
        },
        {
          id: "adr",
          path: "adr/index.html",
          title: "架构决策记录（ADR）",
          kicker: "Decisions",
          summary: "记录长期维护决策的背景、备选方案、代价与复评触发条件（ADR-0001 ~ 0007）。",
          keywords: "ADR 决策 HTML C ABI ProRAW Bayer 归档 架构"
        }
      ]
    },
    {
      id: "planning",
      label: "规划、研究与治理 · Plan & Research",
      items: [
        {
          id: "roadmap",
          path: "roadmap.html",
          title: "后续详细工作计划",
          kicker: "Roadmap",
          summary: "融合 Codex 架构阶段与 UX/产品改进的详细执行路线、任务拆解与阶段验收门控。",
          keywords: "路线 计划 roadmap Phase Gradle CI NDK iOS POC UX 验收 里程碑"
        },
        {
          id: "research",
          path: "research/index.html",
          title: "研究资料与历史归档",
          kicker: "Research & Archive",
          summary: "Google 手持多帧超分论文、一手平台文档、冻结评估快照与 48 份历史实验/指南完整索引。",
          keywords: "论文 Google MFSR 资料 Apple Android 历史 归档 legacy work outputs 快照"
        },
        {
          id: "exp-linear-dng",
          path: "../research/experiments/EXP-20261223-linear-dng.html",
          title: "Linear DNG 显影实验",
          kicker: "T1.4 · Host Interoperability",
          summary: "12 份合成输入的三端解码、方向、中性灰与曝光标度差异，不是实机证据。",
          keywords: "Lightroom Classic RawTherapee rawpy LibRaw BaselineExposure 色卡 EXIF 互操作"
        },
        {
          id: "governance",
          path: "governance.html",
          title: "文档规范与模板",
          kicker: "Governance",
          summary: "文档随改随更触发矩阵、1 步页面注册流程、check_docs.py 自动校验与可复制页面骨架。",
          keywords: "规范 模板 HTML 维护 校验 check_docs site-manifest AGENTS 文档"
        }
      ]
    }
  ],
  snapshots: [
    {
      id: "assessment-2026-12-22",
      path: "reports/project-assessment.html",
      title: "基线评估快照（2026-12-22）",
      kicker: "Frozen Snapshot",
      summary: "Codex 于目录重构前基于 ab204da 产出的静态基线评估报告（冻结保留，活内容已迁入各专题页）。",
      keywords: "评估 报告 快照 2026-12-22 Codex 基线 ab204da"
    }
  ],
  sectionsIndex: [
    { page: "index.html", anchor: "health", title: "工程健康度与验证看板", keywords: "CoreAbiTest CMake Java Schema 校验" },
    { page: "index.html", anchor: "pillars", title: "四大文档支柱（单一真相源）", keywords: "概览 产品 架构 规划 导航" },
    { page: "index.html", anchor: "evidence", title: "当前平台与设备证据基线", keywords: "X200s 通用模式 Ace2 Xperia iOS" },
    { page: "changelog.html", anchor: "log-2026-12-22", title: "2026-12 近期工程里程碑", keywords: "重构 文档体系 C ABI Gradle CI Android" },
    { page: "changelog.html", anchor: "history-timeline", title: "Android 应用演进史（1.2 → 1.18.0）", keywords: "摇摇乐 历史清理 慢快门 通用相机 LUT" },
    { page: "product-ux.html", anchor: "competitors", title: "竞品全景与定位差异", keywords: "MotionCam Halide Lightroom Blackmagic Pixel" },
    { page: "product-ux.html", anchor: "ux-audit", title: "从 1.18.0 体验审计到当前工作树", keywords: "PortableActivity MainActivity HistoryActivity AlertDialog 弹窗" },
    { page: "product-ux.html", anchor: "inline-controls", title: "通用相机：横滑快调，点按精调", keywords: "T1.2 ControlTray EV LUT 滑杆 连拍 RAW 模式" },
    { page: "product-ux.html", anchor: "finder-guides", title: "通用取景辅助与预览曝光", keywords: "T1.2 FinderHud PixelCopy 九宫格 水平仪 直方图 斑马纹" },
    { page: "product-ux.html", anchor: "feature-ideas", title: "功能改进与新功能构想（P0 / P1 / P2）", keywords: "拍摄预设 实时预算 质量对比 A/B 队列 后台合成 ProRAW" },
    { page: "compatibility.html", anchor: "matrix", title: "可筛选设备与能力矩阵", keywords: "Android iOS 筛选 状态 X200s Ace2 Xperia" },
    { page: "compatibility.html", anchor: "oem-qa", title: "逐镜头实测与显影器门控", keywords: "T1.4 OEM vivo OnePlus Ace 2 Sony Pixel Samsung DNG UNKNOWN" },
    { page: "compatibility.html", anchor: "gates", title: "iOS Bayer vs ProRAW 与 Android API 36/37 门槛", keywords: "ProRAW Bayer API36 API37 竖屏 折叠屏" },
    { page: "architecture.html", anchor: "dataflow", title: "跨平台数据流与模块边界", keywords: "Camera2 AVFoundation Frame Contract C ABI Publisher" },
    { page: "architecture.html", anchor: "repo-map", title: "重构后仓库目录全景", keywords: "apps core schemas tools docs research archive" },
    { page: "architecture.html", anchor: "android-build", title: "Android 构建、兼容包与签名恢复", keywords: "T0.3 Gradle AGP NDK gradlew APK 签名 RAWFRAME_KEYS_DIR portableOnly" },
    { page: "architecture.html", anchor: "fusion-queue", title: "Android 原片提交与后台融合队列", keywords: "FusionService fusionInputs fusionState 后台 服务 温控 T1.3" },
    { page: "product-ux.html", anchor: "fusion-retry", title: "后台融合与历史页重试", keywords: "补存 JPEG 通知 重新合成 原片 T1.3" },
    { page: "product-ux.html", anchor: "scene-guides", title: "场景预设、预算与手持提示", keywords: "T1.5 灰片 HDR 空间 采集 耗时 微位移" },
    { page: "architecture.html", anchor: "capture-guide", title: "拍前估算与角速度反馈", keywords: "T1.5 ShiftMotion HandheldMotion CaptureBudget 陀螺仪" },
    { page: "architecture.html", anchor: "core-abi", title: "Shared C++ Core C ABI (v1.0.0)", keywords: "rawframe_core.h rf_core_align_frame rf_core_merge_stripe" },
    { page: "schemas.html", anchor: "contracts", title: "四大 JSON Schema 契约速查", keywords: "capture.json frames.csv movie.json capability-report" },
    { page: "schemas.html", anchor: "panel-cap", title: "逐镜头能力体检与脱敏报告", keywords: "T1.1 设备检测 脱敏 JSON capability-report unavailableLenses Diagnostics" },
    { page: "schemas.html", anchor: "host-tests", title: "统一主机回归命令与实机测试协议", keywords: "run_host_tests.py CTest Java py_compile" },
    { page: "schemas.html", anchor: "continuous-integration", title: "持续集成的验证范围", keywords: "T0.4 GitHub Actions CI Gradle Debug Lint APK 16 KiB Resolve 真机" },
    { page: "adr/index.html", anchor: "adr-0001", title: "ADR-0001：HTML-first 文档体系与单一清单驱动", keywords: "HTML manifest 离线 搜索" },
    { page: "adr/index.html", anchor: "adr-0002", title: "ADR-0002：原生相机/UI + 共享 C++ C ABI 边界", keywords: "C ABI JNI Swift KMP" },
    { page: "adr/index.html", anchor: "adr-0003", title: "ADR-0003：逐镜头运行时准入与 ProRAW/Bayer 分离", keywords: "ProRAW Bayer Camera2 AVFoundation" },
    { page: "adr/index.html", anchor: "adr-0004", title: "ADR-0004：仓库分层重构与历史原型只读冻结", keywords: "apps core archive git mv" },
    { page: "adr/index.html", anchor: "adr-0005", title: "ADR-0005：Android 构建迁移与外置签名", keywords: "Gradle AGP NDK CMake PKCS12 build.py T0.3" },
    { page: "adr/index.html", anchor: "adr-0006", title: "ADR-0006：原片与串行后台融合队列", keywords: "T1.3 重试 温控 恢复 内存 Foreground Service 原片" },
    { page: "adr/index.html", anchor: "adr-0007", title: "ADR-0007：Linear DNG 基准曝光与显影互操作", keywords: "T1.4 CCM Orientation BaselineExposure" },
    { page: "roadmap.html", anchor: "tracks", title: "双轨并行计划（工程基线 + 产品体验）", keywords: "Phase 0 1 2 3 Gradle CI UX iOS" },
    { page: "roadmap.html", anchor: "milestones", title: "详细分阶段任务清单与验收门控", keywords: "验收 出口条件 依赖 优先级" },
    { page: "roadmap.html", anchor: "phase1-next", title: "下一步：Android 真机复测与首次试拍", keywords: "Phase 1 T1.4 T1.5 逐镜头 OEM 30 秒 首次用户 显影 续拍 中断恢复" },
    { page: "research/index.html", anchor: "tab-papers", title: "学术论文、平台官方与竞品来源", keywords: "Google Handheld MFSR Apple Android" },
    { page: "../research/experiments/EXP-20261223-linear-dng.html", anchor: "method", title: "Linear DNG 合成色卡与解码判据", keywords: "T1.4 三端 显影器 方法 方向 颜色" },
    { page: "../research/experiments/EXP-20261223-linear-dng.html", anchor: "results", title: "三端显影结果与中灰亮度差异", keywords: "T1.4 Lightroom RawTherapee rawpy BaselineExposure 18% 灰阶 线性标度" },
    { page: "../research/experiments/EXP-20261223-linear-dng.html", anchor: "reproduce", title: "复现 Linear DNG 互操作实验", keywords: "T1.4 check_shift_dng.py 色卡 命令 SHA-256" },
    { page: "research/index.html", anchor: "tab-archive", title: "冻结历史目录与 35 份旧版指南索引", keywords: "legacy-work legacy-outputs 1.2 1.18.0" },
    { page: "governance.html", anchor: "sync-matrix", title: "随改随更：代码变动与文档同步矩阵", keywords: "触发点 更新 维护 AGENTS" },
    { page: "governance.html", anchor: "templates", title: "可复制 HTML 页面骨架与校验命令", keywords: "check_docs.py 模板 ADR 实验" }
  ]
};
