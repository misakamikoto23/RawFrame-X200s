from pathlib import Path
import json,zipfile,hashlib,statistics
work=Path(__file__).parent
out=work.parent/'outputs'
report=json.loads((work/'phone.json').read_text(encoding='utf-8'))
trials=report['trials']
assert len(trials)==15 and report['camera']['model']=='V2458A'
videos=[t for t in trials if 'encodedFrames' in t]
assert len(videos)==11
rows=[]
for v in videos:
    pts=sorted(v['presentationTimeUs'])
    assert len(pts)==v['encodedFrames'] and v['status']=='ok'
    fps=1e6*(len(pts)-1)/(pts[-1]-pts[0])
    assert abs(fps-v['measuredFps'])<0.001
    result='达到目标' if abs(fps/v['requestedFps']-1)<.04 else '**未达到**'
    interval=max(b-a for a,b in zip(pts,pts[1:]))/1000
    if v['requestedHlg']:
        assert v['outputBt2020'] and v['outputHlg'] and v['spsProfileIdc']==2 and v['spsLumaBits']==v['spsChromaBits']==10
    if v.get('forcedPhysicalId'):
        assert v['physicalResultCount']>0 and v['physicalFocalLengthsMm']==v['focalLengthsMm']
    rows.append('| '+v['name']+' | '+','.join(v['activePhysicalIds'])+f" | {len(pts)} | {v['sensorFps']:.2f} | {fps:.2f} | {interval:.2f} | {result} |")
frames=trials[1]['frames']
for f in frames:
    assert f['iso']==f['requestedIso']==100 and f['exposureNs']==f['requestedExposureNs']
for ix in (6,7):
    r=trials[ix]; f=r['frames'][0]
    assert r['physicalVerified'] and r['forcedPhysicalId']==f['physicalResultId'] and f['imageTimestampNs']==f['timestampNs']
assert trials[0]['focusReadbackChanged'] and not trials[0]['physicalIdChanged']
data=json.dumps(report,indent=2,ensure_ascii=False)
(out/'X200s-Camera2.json').write_text(data,encoding='utf-8')
with zipfile.ZipFile(out/'X200s-Probe-source.zip','w',zipfile.ZIP_DEFLATED) as z:
    for f in sorted((work/'probe').rglob('*')):
        if f.is_file() and f.suffix in ('.java','.md','.py','.xml'):
            z.write(f,'X200s-Probe/'+f.relative_to(work/'probe').as_posix())
with zipfile.ZipFile(out/'X200s-Probe-source.zip') as z:
    assert len(z.namelist())==11 and z.testzip() is None
sha=hashlib.sha256((out/'X200s-Probe.apk').read_bytes()).hexdigest()
analysis=f"""# vivo X200s 相机实测报告

**V2458A　·　Android 16　·　{report['firmware']}**

镜头实验室 1.0 的 6 项基础测试与 1.1 的 9 项补测，共 15 条记录。只读取该应用的诊断报告。测试未保存照片、视频或音频。

**开发建议**　首版优先做三摄选择、主摄 RAW 包围曝光、4K24 和 4K30。主摄可试用 10 位 HLG 电影模式。普通录制暂不提供已验证的 60p 选项。选择长焦时显式指定物理镜头，同时显示实际回读。

## 01　如何选中真正的镜头

Camera2 只列出两个可单独打开的 ID。后置逻辑相机为 0，前置相机为 1，均报告 LEVEL_3。后置的三个物理 ID 各自报告 FULL。以下映射适用于这台手机的当前固件。

| 镜头 | ID | 实际焦距 | 光圈 | RAW 实测 | 4K30 SDR 实测 |
|---|---|---|---|---|---|
| 主摄 | 2 | 5.60 mm | f/1.57 | 4096 × 3072，手动三帧 | 30.00 fps |
| 潜望长焦 | 3 | 13.30 mm | f/2.57 | 4096 × 3072，自动单帧 | 30.02 fps |
| 超广角 | 4 | 2.32 mm | f/2.0 | 4080 × 3060，自动单帧 | 30.00 fps |

**3× 复测**　普通变焦选 3× 时，640 × 480 预览采样与 4K30 编码均回报主摄 ID 2、5.6 mm。当应用打开逻辑 0 并通过 OutputConfiguration.setPhysicalCameraId 指定 3，4K 视频回传了 100 条物理镜头结果，焦距为 13.3 mm。指定 4 时得到 96 条物理镜头结果，焦距为 2.32 mm。长焦与超广角的 RAW 时间戳分别与对应物理镜头的逐帧结果一致。自动切镜策略可能随场景而改变。

**对焦**　主摄关闭 AF 后，两个镜头位置请求为 0 和 6.25，稳定后回读约 0.069 和 6.247。可以开发 A/B 点拉焦。系统报告对焦距离未标定，建议先使用相对位置，不直接标米数。镜头切换平滑性、实际合焦准确度和呼吸效应尚未测量。

## 02　RAW 与曝光

主摄 4096 × 3072 共 1258 万像素。当前普通 RAW 接口没有列出 5000 万像素 RAW。后置逻辑 ID 0 声明的 ISO 范围为 71～6400，曝光为 0.1 ms～16 s。这些边界尚未逐项实拍。三张主摄测试帧均关闭自动曝光，黑电平为 64，白电平为 1023。

| 请求时间 | 实际时间 | ISO | 全画面抽样剪切率 | 第 99.8 百分位 |
|---|---|---|---|---|
"""
for f in sorted(frames,key=lambda f:f['exposureNs']):
    analysis+=f"| {f['requestedExposureNs']/1e6:g} ms | {f['exposureNs']/1e6:g} ms | {f['iso']} | {f['sample']['clippedFraction']*100:.3f}% | {f['sample']['p99_8']:.2f} |\n"
analysis+="""
每帧抽样 200,704 个像素。即使 1 ms 时全画面 P99.8 仍然饱和，不能从这个分位数推断还应降多少曝光。HDR 规划应先分离需要保细节的高光与允许溢出的点光源，再针对保护区域测光。如果目标高光已剪切，缩短探测快门重测。这里仅有抽样统计，无法判断具体物体。

**噪声模型**　主摄 ISO 100 返回如下四通道系数。归一化信号为 x，噪声方差取 Sx + O。数据来自机内元数据，不能当作实验室实测噪声曲线，也不可直接外推到其他 ISO 或镜头。

| CFA 顺序 | S | O |
|---|---:|---:|
"""
for i,n in enumerate(frames[0]['noiseProfile']):
    analysis+=f"| {i} | {n['S']:.7g} | {n['O']:.7g} |\n"
analysis+="""
三张 RAW 是逐张提交和回读，首末帧传感器时间戳相差约 221 ms。不能据此推断最短连拍时间。下一步应以 captureBurst 测连续缓冲、快门间隔和移动主体鬼影。

## 03　录像结果

每项约 3 秒，使用单个相机输出流直接送入硬件编码器。表内传感器和编码帧率分别按相机时间戳、码流显示时间戳计算。最长间隔以毫秒计。将编码帧率与请求值偏差不超过 4% 作为本次短测的筛选条件。

| 请求 | 实际 ID | 编码帧数 | 传感器 fps | 编码 fps | 最长间隔 ms | 帧率判定 |
|---|---:|---:|---:|---:|---:|---|
"""+"\n".join(rows)+"""

**HLG**　主摄 4K24 与 4K30 使用 c2.mtk.hevc.encoder。HEVC 序列参数集显示 Main10，亮度与色度都是 10 位。编码器输出格式标明 BT.2020 与 HLG。这里验证的是编码链路，尚未测量实际可用动态范围、色彩准确度，也未验证厂商 Log。

**60p**　自动模式下请求与回读的 AE 档位均为 60～60，但 4K 和 1080p 的相机时间戳都显示约 30 fps。关闭 AE 后的 4K 试验中，末帧 8 ms 与 ISO 400 生效，帧周期仍为 33.35 ms，未达到 16.67 ms 目标。仅靠提高编码帧率或缩短曝光无法解决这次限制。不能从这组结果推断原厂相机或其他高速会话的上限。

**帧率选择**　普通后置 AE 列出了固定 24、30、60 fps 等档位，没有列出固定 25、50 fps。建议先以 24p、30p 建立电影工程。50 Hz 场地可试 24p 搭配 1/50 秒即 172.8°，现场检查频闪。列出的 1080p 120/240 属于受限高速会话，本轮未测。

## 04　下一轮验证优先级

1. **同时预览和录制**。先做主摄 4K24/30 HLG 加预览，再加入小分辨率 YUV 做深度估计，比较帧间隔、发热和连续性。系统未声明标准深度输出，需单独验证单目模型的时延和边缘质量。
2. **连续录像**。加入音频和 MP4 封装，录制 10 分钟，检查音画同步、文件色彩标记、回放、防抖与热降频。
3. **HDR 拍照**。实测多帧连续 RAW 读出和拍摄时延，分别校准每颗镜头和不同增益的噪声。长焦与超广角仍需验证手动曝光及各自的 HLG 链路。

## 文件与复核

原始数据见同目录 X200s-Camera2.json。camera.cameras 是设备声明，trials 是实测。视频的 status=ok 仅表示有输出，帧率判定请查看 measuredFps、sensorFps、warnings 和 presentationTimeUs。应用只保存诊断数据，报告中的时间戳、固件号和亮度分布在分享前可按需移除。

测试包为本地调试签名，保留 run-as 以方便已授权电脑读取应用的报告。APK 的 SHA-256 为 `"""+sha+"""`。
"""
(out/'X200s-真机实测.md').write_text(analysis,encoding='utf-8')
print("Verified",len(trials),"records",len(videos),"PTS series",len(analysis),"report characters")
