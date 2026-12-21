# -*- coding: utf-8 -*-
"""Manual Resolve Color page action, or a read-only MP4 inspector from a terminal.

No import hook, filename fallback, arbitrary LUT paths or in-place grade changes.
Requires Resolve's Python 3 integration for the Color page action.
"""
import json
import os
import struct
import sys
import uuid
from pathlib import Path

BOX_ID = uuid.UUID("ba425211-b1b1-47bf-826c-f60704e800f2").bytes
LUT = "RawFrame/RawFrame_RFLOG_Soft709.cube"
VERSION = "RawFrame RF-Log Soft 709"
EXPECTED = {
    "schema": "org.rawframe.log/1", "profile": "RFLOG",
    "curve": "RF-Log", "curveVersion": 1, "gamut": "BT.2020",
    "range": "full", "lut": "RawFrame_RFLOG_Soft709.cube",
    "whitePoint": "D65", "monitorLutBaked": False, "bits": 10, "chroma": "4:2:0",
    "matrixCoefficients": 9, "primaries": 9, "transferCharacteristics": 2,
}


class Stop(Exception):
    """Do not touch this clip, or stop and return to its earlier version."""


def require(ok, message):
    if not ok:
        raise Stop(message)


def unique_object(pairs):
    obj = {}
    for name, value in pairs:
        require(name not in obj, "元数据中有重复字段。")
        obj[name] = value
    return obj


def inspect_file(path):
    """Walk top-level boxes, seeking over all media data even in >4 GiB files."""
    path = Path(path)
    require(path.is_file() and path.suffix.lower() == ".mp4", "找不到本地 MP4 原片。")
    meta = None
    seen = set()
    with path.open("rb") as f:
        length = os.fstat(f.fileno()).st_size
        pos = 0
        for _ in range(8192):
            if pos == length:
                break
            f.seek(pos)
            raw = f.read(8)
            require(len(raw) == 8, "MP4 盒头被截断。")
            size, kind = struct.unpack(">I4s", raw)
            header = 8
            if size == 1:
                raw = f.read(8)
                require(len(raw) == 8, "MP4 扩展长度不完整。")
                size = struct.unpack(">Q", raw)[0]
                header = 16
            elif not size:
                size = length - pos
            require(header <= size <= length - pos, "MP4 盒长度无效。")
            if kind == b"uuid":
                require(size >= header + 16, "UUID 盒不完整。")
                if f.read(16) == BOX_ID:
                    n = size - header - 16
                    require(meta is None and 0 < n <= 16384, "RawFrame 元数据重复或过长。")
                    payload = f.read(n)
                    require(len(payload) == n, "RawFrame 元数据不完整。")
                    try:
                        meta = json.loads(payload.decode("utf-8"), object_pairs_hook=unique_object)
                    except (ValueError, RecursionError) as err:
                        raise Stop("RawFrame 元数据无法读取。") from err
                    require(isinstance(meta, dict), "RawFrame 元数据格式错误。")
            elif size > header and kind in (b"ftyp", b"moov", b"mdat"):
                seen.add(kind)
            pos += size
        require(pos == length and len(seen) == 3, "未识别到完整的原帧 MP4 结构。")
    require(meta is not None, "缺少原帧内嵌标记。请用原始录像，转发或重新封装可能移除标记。")
    for k, wanted in EXPECTED.items():
        value = meta.get(k)
        require(type(value) is type(wanted) and value == wanted,
                "不匹配 RF-Log v1 的 {} 字段，已停止。".format(k))
    return meta


def current_version(item):
    v = item.GetCurrentVersion()
    require(isinstance(v, dict) and str(v.get("versionType")) == "0" and v.get("versionName"),
            "仅支持可确认名称的本地调色版本。")
    return v["versionName"]


def empty_graph(item):
    graph = item.GetNodeGraph(1)
    require(graph and graph.GetNumNodes() == 1, "请使用仅有一个空白节点的片段。")
    require(graph.GetLUT(1) in ("", None), "节点已套用 LUT。")
    tools = graph.GetToolsInNode(1)
    require(isinstance(tools, (list, tuple, dict)) and not tools,
            "节点已调色或无法确认节点为空。")
    return graph


def target(api):
    require(api.GetCurrentPage() == "color", "请在调色页将播放头放在目标片段上。")
    project = api.GetProjectManager().GetCurrentProject()
    require(project, "请先打开项目。")
    timeline = project.GetCurrentTimeline()
    require(timeline, "当前没有时间线。")
    item = timeline.GetCurrentVideoItem()
    require(item, "播放头下没有当前视频片段。")
    uid = (project.GetUniqueId(), timeline.GetUniqueId(), item.GetUniqueId())
    require(all(uid), "无法确定当前片段。")
    require(project.GetSetting("colorScienceMode") == "davinciYRGB" and
            timeline.GetSetting("colorScienceMode") in (None, "", "davinciYRGB"),
            "请使用普通 DaVinci YRGB 项目和时间线。自动色彩管理可能造成重复转换。")
    require(str(project.GetSetting("nodeStackLayers")) == "1",
            "只支持单层节点堆栈。如无法确认，请手动导入 LUT。")
    require(not item.GetColorGroup(), "当前片段属于调色组。请使用未分组的片段。")
    media = item.GetMediaPoolItem()
    require(media, "当前片段没有可读取的媒体池原片。")
    props = media.GetClipProperty()
    require(isinstance(props, dict) and props.get("File Path"), "无法确定媒体池源文件。")
    path = Path(props["File Path"])
    inspect_file(path)
    levels = str(props.get("Data Levels") or props.get("Data Level") or "").strip().lower()
    require(levels not in ("video", "limited", "legal", "视频", "有限"),
            "请在片段属性里将数据级别改为 Full 后重试。")
    require(str(props.get("Input LUT") or "").strip().lower() in ("", "none", "no lut", "无"),
            "检测到输入 LUT 或无法识别其状态。请检查片段属性。")
    old = current_version(item)
    names = item.GetVersionNameList(0)
    require(isinstance(names, (tuple, list)) and old in names, "无法确认调色版本列表。")
    require(VERSION not in names, "已经有同名调色版本。为避免重复还原，已停止。")
    empty_graph(item)
    return item, (uid, path, old, levels, tuple(names))


def apply_current(api, confirm):
    """Only modify a newly created local grade version after explicit confirmation."""
    _, identity = target(api)
    uid, path, old, levels, names = identity
    check = ("片段报告的数据级别为 Full。" if levels in ("full", "full range", "完整")
             else "脚本无法确认数据级别。请先核实片段属性为 Full，未确认请取消。")
    text = ("当前片段　{}\n原版本　{}\n\n"
            "检测到 RF-Log v1 / BT.2020。将在新本地调色版本中套用 Soft 709。\n"
            "{}\n请确认片段、项目和时间线均未另做输入转换。\n\n是否继续？").format(
                path.name, old, check)
    if not confirm(text):
        return "已取消，没有改动。"
    item, again = target(api)
    require(again == identity, "片段或设置已经改变，请重新运行。")
    # Never delete a version, relink a file, change a media-pool property,
    # or fall back to writing to the old version.
    try:
        require(item.AddVersion(VERSION, 0), "无法创建本地调色版本。")
        new_names = item.GetVersionNameList(0)
        require(isinstance(new_names, (tuple, list)) and
                set(new_names) == set(names) | {VERSION}, "无法核实新建的调色版本。")
        if current_version(item) == old:
            require(item.LoadVersionByName(VERSION, 0), "无法激活新调色版本。")
        require(current_version(item) == VERSION, "新版本没有激活。")
        graph = empty_graph(item)
        require(current_version(item) == VERSION and item.GetUniqueId() == uid[-1],
                "当前调色版本或片段已经改变。")
        require(graph.SetLUT(1, LUT), "套用失败，请确认已安装 LUT 并刷新列表。")
        readback = str(graph.GetLUT(1) or "").replace("\\", "/").lower()
        require((readback == LUT.lower() or readback.endswith("/" + LUT.lower())) and
                current_version(item) == VERSION, "无法核实套用结果。")
    except Exception as err:
        outcome = "未能核实恢复状态，请切回原版本“{}”。".format(old)
        try:
            if current_version(item) == VERSION:
                item.LoadVersionByName(old, 0)
            if current_version(item) == old:
                outcome = "当前仍为原版本。"
        except Exception:
            pass
        raise Stop("{}\n{} 可能保留了新建版本，脚本不会删除版本。".format(err, outcome)) from err
    return "已套用 Soft 709。切回本地版本“{}”即可恢复原画面。".format(old)


def dialog(text, ask=False):
    if os.name != "nt":
        print(text)
        if ask:
            raise Stop("此确认对话框仅适用于 Windows。请改用手动 LUT。")
        return False
    from ctypes import windll
    # Yes/No with No as the default. The prompt cannot be bypassed by a project setting.
    flags = 0x00010000 | (0x104 | 0x30 if ask else 0x40)
    return windll.user32.MessageBoxW(None, str(text), "RawFrame RF-Log", flags) == 6


def run_resolve():
    try:
        api = globals().get("resolve")
        if api is None and globals().get("bmd") is not None:
            api = globals()["bmd"].scriptapp("Resolve")
        if api is None:
            import DaVinciResolveScript as driver
            api = driver.scriptapp("Resolve")
        require(api, "请从 Resolve 调色页运行此脚本。")
        dialog(apply_current(api, lambda text: dialog(text, ask=True)))
    except Stop as err:
        dialog(str(err))
    except Exception as err:
        dialog("此版本的脚本接口或文件不可用。可手动套用 LUT。\n{}".format(err))


def inspect_cli(paths):
    """Read only. Never interact with Resolve or change an input file."""
    status = 0
    for path in paths:
        try:
            inspect_file(path)
            print("{}  RF-Log v1 / BT.2020 / Full  ->  {}".format(Path(path).name, LUT))
        except (OSError, Stop) as err:
            print("{}  {}".format(Path(path).name, err), file=sys.stderr)
            status = 1
    return status


if __name__ == "__main__" or globals().get("resolve") is not None:
    if sys.argv[1:2] == ["--inspect"]:
        if not sys.argv[2:]:
            raise SystemExit("python RawFrame_RFLog.py --inspect file.mp4 [file2.mp4 ...]")
        raise SystemExit(inspect_cli(sys.argv[2:]))
    run_resolve()
