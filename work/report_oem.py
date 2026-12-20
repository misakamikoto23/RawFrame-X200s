from pathlib import Path
import zipfile,json
base=Path(__file__).resolve().parent
d=base/'oem'
out=base.parent/'outputs'
notes=(d/'notes.md').read_text(encoding='utf8')
caps=(d/'capabilities.md').read_text(encoding='utf8')
intro='''# vivo X200s 原厂相机与系统接口实测

**适合直接接入的有两个入口。** 要使用 vivo 自带的拍摄处理，可切换到原厂录像界面，或委托原厂拍摄并返回文件。要在自研界面里逐帧调曝光、接收双路图像并融合，当前可验证的路径是 Camera2 的分时请求。没有找到公开参数能在双 4K30 同步录像中独立控制这两颗镜头，也没有找到可以取回原厂处理前长短曝光视频的公开入口。

实测对象为 V2458A、Android 16、PD2458B_A_16.1.12.40.W10。通过 USB 从 /system/app/VivoCamera/VivoCamera.apk 只读提取了 com.android.camera 13.0.47.422，版本码 130047422，目标 API 36。原包 501,074,418 字节，SHA-256 为 `62c60be8a8491ede206029b4bc316c5474e4f467141289fbda84094ddf0c1648`。保留了 [原厂安装包备份](VivoCamera-13.0.47.422-original.zip)，仅用于本机对照。系统相机依赖固件环境，升级双镜录像请使用自研的 [1.1.1 安装包](X200s-Duet-1.1.1.apk)。

## 第三方应用实际看到了什么

下表来自双镜录像 1.1.1 在手机上的标准 Camera2 查询。第三方查询结果和原厂 APK 中的字面量是两类独立证据。下方另列的早期探针只保留部分键名，因此计数不同。

| 镜头 | 声明可请求的键名 | 声明可回读的键名 | 可逐物理镜头覆盖的列表 |
|---|---:|---:|---|
| 后置逻辑 0 | 737 | 684 | null |
| 主摄 2 | 725 | 673 | null |
| 超广角 4 | 724 | 671 | null |

在实际捕获回调中，应用可以用 `getPhysicalCameraTotalResults()` 分别取得 2 和 4 的元数据，再遍历每份结果的 `getKeys()`，保留系统返回的原始 Key 对象读取值。以下为默认分时自检中，用第 11、12 次成功回调取得的每个 ID 首个可用样本。它们并非同一时刻。未向未知厂商键写入值。

| 字段 | Java 值类型 | 主摄样本 | 超广样本 |
|---|---|---:|---:|
| `vivo.feedback.hdrShortExpTime` | long[] | [5166172] | [10000000] |
| `vivo.feedback.PreviewHDRRecommend` | int[] | [10] | [0] |

这两个名称出现在本次具体回调中，但未在三个静态结果键表里列出。它们能作为后续测试的观测值。字段单位、枚举含义、数据时效、拍摄与录像模式差异尚无公开说明，不能将其中的数字直接用作第二路真实曝光，或据此认定当前有可分离的 HDR 视频。另能读取 `vivo.parameter.rawHDRParams`、`vivo.parameter.VivoRawHdrMotionMetering` 和 `vivo.parameter.rawHDRCaptureDrcGain` 的数据类型。具体实现见源码 Oem.java。

```java
// 在 CameraCaptureSession.CaptureCallback.onCaptureCompleted 中只读抽样。
for (Map.Entry<String, TotalCaptureResult> lens
        : result.getPhysicalCameraTotalResults().entrySet()) {
    CaptureResult frame = lens.getValue();
    for (CaptureResult.Key<?> key : frame.getKeys()) {
        if (!"vivo.feedback.hdrShortExpTime".equals(key.getName())) continue;
        Object value = frame.get(key);
        if (value instanceof long[]) {
            long[] sample = ((long[]) value).clone();
            // 此处将镜头 ID、帧号和样本一并送到后台统计。
        }
    }
}
```

双镜录像实机查询 `SYSTEM_CAMERA` 权限，原厂为 true，自研应用为 false。四个标准 Intent 在限定原厂包名后均能解析，系统包管理器与普通应用的查询一致。新版的「素材信息 → 原厂录像」会先释放双摄会话再请求打开原厂录像界面。已验证解析和代码路径，未代用户在原厂界面录像，也未验证原厂返回文件的分辨率。实验记录见 [相机能力与试拍数据](X200s-Duet-1.1.1-evidence.zip)。

'''
notes=notes[notes.index('## 可直接使用的入口'):]
notes=notes.replace('以下合约','以下合约').replace('此版静态报告没有列出可逐镜覆盖的请求键。','本次自研应用查询返回 null。')
caps=caps[caps.index('## 实测结果'):].replace('## 实测结果','## 前期同步控制与 HLG 测试')
caps=caps.replace('是否为结果字段仍需独立核实','新版静态结果键名单也未列出这两个名称')
caps=caps[:caps.index('**回读范围**')]+caps[caps.index('## 公开接口的边界与下一步'):]
caps=caps.split('3. **资料缺口。**')[0]+'''3. **后续验证。** 进一步记录会话键，在稳定光源下将标准曝光时间与厂商反馈按帧号配对，逐档比较前后变化。只有官方文档或可重复的控制实验才能确定各键的类型、单位与作用。实拍视频还需要检查同一区域的高光纹理和运动重影。
'''
caps=caps.replace('outputs/','').replace('work/ev/src/lab/x200s/probe/EvTrial.java','EvTrial.java')
text=intro+notes+'\n\n'+caps
(out/'X200s-原厂相机与系统接口.md').write_text(text,encoding='utf8')
