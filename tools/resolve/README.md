# 原帧 RF-Log · Resolve 还原助手

这个可选的 Windows 脚本在调色页手动运行一次，检查播放头所在片段的 MP4 内嵌标记，确认后在**新建的本地调色版本**里套用 Soft 709。只处理原帧 RF-Log v1、BT.2020、全范围的原始 MP4。原片和先前调色版本保留。不会开启导入监听或替 Resolve 注册输入色彩空间。

## 先用测试片试还原

配套包中的 `RF-Log-test.mp4` 是 1 秒 4K30 合成信号。上排是 12 档灰阶，第 7 块为中灰，第 10 块为反射白。中排有 12 个色块，下排为平滑灰阶。用普通 DaVinci YRGB 项目，在片段属性里将数据级别设为 Full。先在空白节点上手动套用 `RawFrame/RawFrame_RFLOG_Soft709.cube`，检查黑色、灰阶和色块。若要试脚本，先将节点重置为空白。

Soft 709 用 65³ 网格，包含 RF-Log 反解、BT.2020 至 Rec.709 转换和高光柔化。Creative 文件夹中的 14 份 33³ 风格 LUT 也各自包含完整还原，使用时任选一份直接替代 Soft 709。避免两个 LUT 叠加。请勿用于 S-Log3、HLG、PQ 或已经导出到相册的调色副本。

## 安装一次

1. 在 Resolve 的项目设置中打开 LUT 文件夹，新建 **RawFrame** 子目录，把还原 LUT 放到其中。文件相对路径应为 `RawFrame/RawFrame_RFLOG_Soft709.cube`。回到 Resolve 刷新 LUT 列表。
2. 将 `RawFrame_RFLog.py` 复制到当前用户的调色页脚本目录 `%USERPROFILE%\AppData\Roaming\Blackmagic Design\DaVinci Resolve\Support\Fusion\Scripts\Color\`。只复制这一个脚本。若目录不同，按所安装版本的「帮助 → 开发人员文档 → Scripting」说明找到 Scripts 目录。
3. 重启 Resolve，在「调色 → 工作区 → 脚本」查找 `RawFrame_RFLog`。需使用支持脚本菜单、节点图接口和本地调色版本的 Resolve 版本，并能运行 64 位 Python 3。无需另装 Python 包，无需启用外部脚本访问。

## 还原一个片段

1. 建议先在新建测试时间线中试用。使用普通 **DaVinci YRGB** 工程，检查「片段属性 → 数据级别」为 **Full**。确保片段、组、时间线和项目没有附加输入 LUT、CST 或自动色彩转换。脚本不会修改这些设置。
2. 在调色页，把播放头停在目标片段上。支持单层节点堆栈、独立的本地调色版本和一个空白节点。若有叠放轨道，请特别核对弹窗中的片段名。
3. 在「工作区 → 脚本」运行 `RawFrame_RFLog`，核对文件名、Full 范围以及未重复转换后确认。脚本只读取 UUID 中约定的字段，使用固定的本机还原 LUT。即使改过文件名，也需要原有标记完整。
4. 成功后激活 `RawFrame RF-Log Soft 709` 本地版本。想恢复灰片时，在调色页切回原版本即可。若已有同名版本，脚本会停止，以免重复应用。LUT 不可用或校验失败时会尝试切回原版本，可能保留未完成的新版本，请按弹窗核实。

## 无法运行时

如果脚本接口不可用、无法判断节点状态，或传输软件移除了 MP4 自定义标记，仍可在确认源文件是 RF-Log v1 后，手动为干净的单个节点指定 `RawFrame_RFLOG_Soft709.cube`。该 LUT 已经包含还原至显示域的处理，避免再次套用 Log 转换。

在终端可用以下命令一次只读检查多份原片。这项操作无需安装 Resolve，也不会触碰工程。

~~~powershell
python RawFrame_RFLog.py --inspect ".\A.mp4" ".\B.mp4"
~~~

脚本按 Resolve Scripting API 的 `GetCurrentVideoItem`、`GetNodeGraph`、`AddVersion`、`LoadVersionByName` 和 `SetLUT` 等接口设计。可查阅[脚本接口文档的公开镜像](https://gist.github.com/X-Raym/2f2bf453fc481b9cca624d7ca0e19de8)，具体以本机随附文档为准。已用合成 MP4 结构与模拟接口验证标记解析、操作确认、拒绝重复处理及失败回切。未在真实 Resolve 工程验证，部分版本可能无法读取所需属性。
