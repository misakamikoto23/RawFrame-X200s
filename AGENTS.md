# AGENTS.md — RawFrame 工程协作与文档维护规则

本文件面向人类维护者与 AI 编程助手，定义仓库架构边界、验证基线以及**文档随改随更**强制规范。

## 1. 仓库架构边界（不可逆向穿透）

- `apps/android/`：Android Camera2 产品主线（包名 `lab.x200s.raw`）。可依赖 `core/` 与 `schemas/`。
- `apps/ios/`：Phase 2 iOS/AVFoundation 工程目录（当前仅占位）。严禁将 Apple ProRAW 不加区分地当作未处理 Bayer RAW 输入核心算法。
- `core/`：跨平台共享 C++17 Bayer 配准与融合核心（C ABI：`core/include/rawframe_core.h`）。**严禁引入 JNI、Android NDK、UIKit/AVFoundation 或平台存储代码**。
- `schemas/`：跨平台 JSON Schema（`capture.json`、`frames.csv`、`movie.json`、能力报告）。新增字段须向后兼容；破坏性变更必须升级 `schemaVersion`。
- `tools/`：主机回归脚本、文档校验脚本与桌面配套工具。
- `archive/`：只读历史归档（`legacy-work/` 与 `legacy-outputs/`），**不要修改已冻结的历史原型或旧版指南**。

## 2. 文档体系强制同步规则（HTML-first）

除根目录 `README.md`、`AGENTS.md` 及子目录极简占位说明外，所有详细设计、架构、兼容矩阵、竞品/UX 分析、ADR、实验记录与路线图**统一在 `docs/` 中用离线静态 HTML 维护**。

**任何代码、架构、测试或计划推进，必须在同一次变更中同步更新对应单一真相源页面：**

| 项目变动 | 必改 HTML 文档 |
| --- | --- |
| 目录调整、模块边界或 `core/` C ABI 变更 | `docs/architecture.html` + `docs/changelog.html`（重大取舍同步新增 `docs/adr/index.html`） |
| 数据结构字段变化（`capture.json`/`frames.csv`/`movie.json`/能力报告） | `schemas/*.schema.json` + `docs/schemas.html` |
| 新设备 / 新系统 OTA / 镜头真机测试结果 | `docs/compatibility.html` + `docs/index.html` |
| 相机 UI / 交互优化、新功能或竞品分析变动 | `docs/product-ux.html` + `docs/roadmap.html` |
| 完成路线图任务或发版 | `docs/roadmap.html` + `docs/changelog.html` + `docs/index.html` |
| 新增算法/画质/设备基准实验 | `research/experiments/EXP-YYYYMMDD-*.html` + `docs/research/index.html` |

### 新增或调整文档页面流程
1. 参考 `docs/governance.html` 中的页面骨架创建或编辑 HTML（纯本地资产，禁止外部 CDN/在线字体/构建依赖）。
2. 若新增/重命名页面或核心章节，同步更新单一清单 **`docs/assets/site-manifest.js`**（全站侧边栏、面包屑、上下篇与 `/` 全站搜索自动同步）。
3. **禁止修改冻结快照** `docs/reports/project-assessment.html` 的评估正文。
4. 保持证据诚实：严格区分“主机合成验证”、“API 声明”、“真机实测”与“尚未实现”。

## 3. 提交前必跑校验命令

```bash
python3 tools/run_host_tests.py --strict-docs
```

若只修改了文档，至少执行：

```bash
python3 tools/check_docs.py --strict-manifest
```

## 4. 安全与隐私红线

- 严禁提交任何签名密钥（`*.p12`、`*.jks`、`*.keystore`、`*.pass`、`*_keys/`）、真实用户照片/DNG/视频或未脱敏设备私密信息。
- 诊断报告（能力报告、`capture.json`）默认不包含图像与定位数据。
