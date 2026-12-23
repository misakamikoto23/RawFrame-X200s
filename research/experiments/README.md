# Controlled Research Experiments (`research/experiments/`)

本目录用于存放 **2026-12-22 目录重构之后** 的所有受控算法对照、画质 MTF50、动态去鬼影、真机连拍节奏与 iOS 探针实验记录。

## 命名与编写约定

- 文件名：`EXP-YYYYMMDD-<short-slug>.html`（采用 HTML-first 规范，参见 [docs/governance.html](../../docs/governance.html)）。
- 必填字段：实验目的与假设、设备型号/SKU/系统 Build、App/Core/Schema 版本、输入来源与哈希、参数与复现命令、完整结果（含失败与边界样本）、结论状态。
- 历史早期实验已冻结保存在 `archive/legacy-work/` 与 `archive/legacy-outputs/`，新实验完成后请在 `docs/research/index.html` 中登记索引。
