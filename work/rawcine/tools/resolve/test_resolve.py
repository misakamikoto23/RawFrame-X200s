"""Offline tests. No Resolve process, camera, downloaded media, or personal data."""
import json
import os
import struct
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock
import RawFrame_RFLog as rf


def box(kind, content=b"abcd", large=False):
    size = 8 + len(content)
    header = struct.pack(">I4sQ", 1, kind, size + 8) if large else struct.pack(">I4s", size, kind)
    return header + content


def metadata(**options):
    info = dict(rf.EXPECTED)
    info.update(options)
    return box(b"uuid", rf.BOX_ID + json.dumps(info).encode("utf8"))


BASE = box(b"ftyp") + box(b"mdat", large=True) + box(b"moov") + box(b"uuid", b"\0" * 20)


class FileTests(unittest.TestCase):
    def setUp(self):
        # The test harness stays in a local temp folder and never uses the user's video path.
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.path = Path(scratch.name) / "renamed.mp4"

    def test_detect_after_rename_and_trailing_free_box(self):
        content = BASE + metadata() + box(b"free")
        self.path.write_bytes(content)
        self.assertEqual(rf.inspect_file(self.path), rf.EXPECTED)
        self.assertEqual(self.path.read_bytes(), content)

    def test_skip_invalid_metadata(self):
        incomplete = dict(rf.EXPECTED)
        del incomplete["transferCharacteristics"]
        self.path.write_bytes(BASE+box(b"uuid",rf.BOX_ID+json.dumps(incomplete).encode("utf8")))
        with self.assertRaises(rf.Stop):
            rf.inspect_file(self.path)
        for data in (b"", BASE, BASE + metadata(profile="SLOG3"), BASE + metadata(gamut="V-Gamut"),
                     BASE + metadata(monitorLutBaked=True), BASE + metadata(matrixCoefficients=1),
                     BASE + metadata(bits=8), BASE + metadata(transferCharacteristics=18),
                     BASE + metadata(range="limited"), BASE + metadata(lut="../other.cube"),
                     BASE + metadata(curveVersion=True), BASE + metadata(curveVersion=2),
                     BASE + metadata() + metadata(), BASE + metadata()[:-3],
                     BASE + box(b"uuid", rf.BOX_ID + b'{"profile":"RFLOG","profile":"RFLOG"}'),
                     BASE + box(b"uuid", rf.BOX_ID + b" "*17000),
                     BASE + box(b"uuid", rf.BOX_ID + b"\xff"),
                     BASE + box(b"mdat", metadata()), BASE + b"\0\0\0\0mdat" + metadata(),
                     BASE + b"\0\0\0\1uuid\xff\xff\xff\xff\xff\xff\xff\xff", BASE + b"abc"):
            self.path.write_bytes(data)
            with self.assertRaises(rf.Stop):
                rf.inspect_file(self.path)

    def test_resolve(self):
        self.path.write_bytes(BASE + metadata())
        mock = Harness(self.path)
        self.assertIn("已套用", rf.apply_current(mock.api, lambda msg: True))
        self.assertEqual(mock.writes, [(rf.VERSION, 1, rf.LUT)])
        self.assertEqual(mock.active, rf.VERSION)
        self.assertEqual(mock.names, ["Origin", rf.VERSION])
        with self.assertRaises(rf.Stop):
            rf.apply_current(mock.api, lambda msg: True)
        self.assertEqual(len(mock.writes), 1)

    def test_confirm_and_guards(self):
        self.path.write_bytes(BASE + metadata())
        mock = Harness(self.path)
        self.assertIn("取消", rf.apply_current(mock.api, lambda msg: False))
        mock.item.AddVersion.assert_not_called()
        def changed(msg):
            mock.item.GetUniqueId.return_value = "changed"
            return True
        with self.assertRaises(rf.Stop):
            rf.apply_current(mock.api, changed)
        mock.item.AddVersion.assert_not_called()
        for key in ("rcm", "remote", "input", "group", "video", "tools", "lut", "nodes", "layers"):
            mock = Harness(self.path, key)
            with self.assertRaises(rf.Stop, msg=key):
                rf.apply_current(mock.api, lambda msg: True)
            mock.item.AddVersion.assert_not_called()

    def test_failure_and_restore(self):
        self.path.write_bytes(BASE + metadata())
        for key in ("missing", "mismatch", "changed_after_switch", "not_added", "version_dirty"):
            mock = Harness(self.path, key)
            with self.assertRaises(rf.Stop, msg=key):
                rf.apply_current(mock.api, lambda msg: True)
            self.assertEqual(mock.active, "Origin", key)
            self.assertTrue(all(v == rf.VERSION for v, _, _ in mock.writes))
            mock.item.DeleteVersionByName.assert_not_called()


class Harness:
    def __init__(self, path, case="ok"):
        self.api = Mock()
        self.api.GetCurrentPage.return_value = "color"
        project = self.api.GetProjectManager().GetCurrentProject()
        project.GetSetting.side_effect = {"colorScienceMode": "acescc" if case == "rcm" else "davinciYRGB",
                                          "nodeStackLayers": "2" if case == "layers" else "1"}.get
        tl = project.GetCurrentTimeline()
        tl.GetSetting.return_value = ""
        item = self.item = tl.GetCurrentVideoItem()
        item.GetColorGroup.return_value = object() if case == "group" else None
        item.GetMediaPoolItem().GetClipProperty.return_value = {
            "File Path": os.fspath(path), "Data Levels": "Video" if case == "video" else "Full",
            "Input LUT": "other.cube" if case == "input" else "",
        }
        self.names = ["Origin"]
        self.active = "Origin"
        self.writes = []
        self.lut = "prior.cube" if case == "lut" else ""
        item.GetCurrentVersion.side_effect = lambda: {"versionName": self.active,
                                                      "versionType": int(case == "remote")}
        item.GetVersionNameList.side_effect = lambda n: self.names[:]
        def add(name, kind):
            if case == "not_added":
                return False
            self.names.append(name)
            return True
        item.AddVersion.side_effect = add
        def activate(name, kind):
            self.active = name
            if case == "changed_after_switch" and name == rf.VERSION:
                item.GetUniqueId.return_value = "new-id"
            return True
        item.LoadVersionByName.side_effect = activate
        graph = item.GetNodeGraph(1)
        graph.GetNumNodes.return_value = 3 if case == "nodes" else 1
        graph.GetToolsInNode.side_effect = lambda node: (
            ["Curves"] if case == "tools" or (case == "version_dirty" and self.active != "Origin") else [])
        graph.GetLUT.side_effect = lambda node: self.lut
        def write(node, lut):
            self.writes.append((self.active, node, lut))
            if case == "missing":
                return False
            self.lut = "bad.cube" if case == "mismatch" else lut.replace("/", "\\")
            return True
        graph.SetLUT.side_effect = write


if __name__ == "__main__":
    unittest.main()
