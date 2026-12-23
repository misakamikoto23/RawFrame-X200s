# RawFrame Data Contracts (`schemas/`)

本目录保存与平台解耦的机器可读数据契约（JSON Schema Draft 2020-12），用于约束 Android、未来 iOS 及桌面评测工具之间的元数据交换。详细阅读说明与字段解释见 HTML 工程文档 [数据契约与测试验证](../docs/schemas.html)。

| Schema 文件 | 对应产物 | 说明 |
| --- | --- | --- |
| `capture-manifest.schema.json` | `capture.json` | 拍照 / 连拍 / HDR / 多帧超分清单、校准参数、配准统计与回退原因 |
| `frame-record.schema.json` | `frames.csv` | 逐帧传感器时间戳、ISO、曝光、行步幅、AF/镜头状态与 DNG 回退记录（21 列） |
| `movie-manifest.schema.json` | `movie.json` | SDR / RAW→Log / HLG10 录像模式、编码器、目标/实际渲染帧率 |
| `capability-report.schema.json` | 设备检测导出 JSON | Android Camera2 / iOS AVFoundation 逐镜头能力与实机验证分级报告（不含照片） |
