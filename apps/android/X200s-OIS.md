# vivo X200s 防抖控制与回读

**1.9.0 更新** 「摇摇乐」在一次连拍期间按设备能力请求 OIS 统计，读取逻辑与物理结果，并在同一组目录记录陀螺仪和各帧时序。下文关于尚未采集位移的描述针对旧版录像。新拍照模式的使用方法和日志字段见 [SHIFT.md](SHIFT.md)。本次未连接 X200s 实测样本回传。

**原帧 1.8.0 保留相机模板的 OIS 选择，并明确请求关闭 EIS。** 新增防抖模式回读和能力日志，未主动驱动防抖组。此处整理的是手机曾经返回的静态能力与 Android 公开接口，尚未进行 4K RAW 录制下的 OIS 开关对拍。

## 这台手机报告了什么

此前在用户的 X200s 机型 V2458A、Android 16、固件 PD2458B_A_16.1.12.40.W10 上采集 Camera2 静态能力。可复核原始检测报告 X200s-Camera2.json 中的 camera.cameras 列表。模式值 0 代表关，1 代表开，视频防抖的 2 代表预览防抖。

| 镜头 | Camera2 ID | OIS 可请求 | 电子视频防抖可请求 |
|---|---|---|---|
| 后置逻辑相机 | 0 | 关、开 | 关、开、预览防抖 |
| 后置主摄 5.6 mm | 2 | 关、开 | 关、开、预览防抖 |
| 3× 长焦 13.3 mm | 3 | 关、开 | 关、开、预览防抖 |
| 超广角 2.32 mm | 4 | 关 | 关、开、预览防抖 |
| 前置 3.09 mm | 1 | 关 | 关、开、预览防抖 |

主摄与长焦的 OIS 能力也见 [vivo X200s 官方参数](https://m.vivo.com.cn/vivo/param/x200s)。原帧使用相机 0，3× 输出指定物理相机 3。物理相机报告开关能力，仍需分别在实际会话中核验生效情况。不能据此推断多摄可同时独立下发不同 OIS 设置。

## 镜组怎么运动

一种常见镜头位移方案会从陀螺仪取得角速度，估计曝光期间的抖动，控制器根据光学模型驱动音圈马达，移动补偿镜组。霍尔传感器反馈位置，控制器持续减小目标与实测位置的偏差。该闭环的更新频率可以高于视频帧率。原理可参考 [ST 光学防抖白皮书](https://www.st.com/resource/en/white_paper/ois_white_paper.pdf#page=11)。这描述的是常见架构，尚未核实 X200s 的驱动芯片、控制算法或各轴机械行程。

## 应用层能指定的参数

- [LENS_OPTICAL_STABILIZATION_MODE](https://developer.android.com/reference/android/hardware/camera2/CaptureRequest#LENS_OPTICAL_STABILIZATION_MODE) 支持请求 OFF 或 ON。设备切换可能花几帧，需读 CaptureResult 看实际状态。公开标准没有补偿强度百分比、指定镜组 X/Y 位置、跟随速度、阻尼、反馈增益或电机电流这些请求项。
- [CONTROL_VIDEO_STABILIZATION_MODE](https://developer.android.com/reference/android/hardware/camera2/CaptureRequest#CONTROL_VIDEO_STABILIZATION_MODE) 控制系统电子视频防抖。预览防抖针对非 RAW 流，且可能覆盖单独下发的 OIS 模式。Android 提醒同时启用两种防抖可能相互影响。现有 640 × 480 YUV 辅流只用于部分取景与相机会话，Log 画面来源为 RAW，不能假设系统已经对原帧的 RAW 像素做了防抖。
- [STATISTICS_OIS_DATA_MODE](https://developer.android.com/reference/android/hardware/camera2/CaptureRequest#STATISTICS_OIS_DATA_MODE) 在设备支持时可请求位置采样。通过 [STATISTICS_OIS_SAMPLES](https://developer.android.com/reference/android/hardware/camera2/CaptureResult#STATISTICS_OIS_SAMPLES) 可能获得每次采样的时间戳和 X/Y 像素偏移。坐标属于畸变校正前的有效阵列，需考虑裁切、旋转与比例。这里的数据供读取，不能当成驱动目标。原帧没有打开这项采集，现有静态报告也没检测这一字段。

## 从原帧报告看实际状态

1.8 的 Log 录像继续写入 Android/media/lab.x200s.raw/MovieReports/。在 movie.json 查看 availableOisModes、availableEisModes 和 availableOisDataModes。最后一项包含 1 才表明镜头公布了位置采样开启模式，还需确认会话和实际回调。null 代表没有得到该信息。

在 frames.csv 对照 sensor 时间戳、ois_mode 与 eis_mode。主摄记录逻辑结果，长焦优先记录物理结果的 OIS 字段，EIS 记录逻辑结果。空值或 null 代表没有回报。模式 1 只说明系统报告防抖开启，无法由此还原镜组每帧运动的距离或效果。

## 如何验证

后续可保持 EIS 关闭，在 1× 和 3× 各独立对比模板默认、OIS 关与 OIS 开。固定帧率、快门、ISO、焦距、画面纹理及可重复的运动。跳过模式刚切换的过渡帧，分别核对请求值和回报值，再对比画面亚像素位移、边缘清晰度、拖影和滚动快门形变。

如果要做可调的防抖强度、跟随速度或地平线，原帧可以另做陀螺仪或图像跟踪驱动的电子防抖。4096 × 3072 输入居中裁为 3840 × 2160 时，原始几何余量横向每侧 128 像素，纵向每侧 456 像素。当前着色器只上传需要的行并固定中心裁切，尚未使用这部分余量进行稳像。要同时保留 4K、旋转校正和足够强度，需要重新评估有效视角与插值开销。
