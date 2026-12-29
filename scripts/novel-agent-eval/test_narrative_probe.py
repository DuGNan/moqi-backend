"""只用内存夹具验证构建、完整消息、异常归属与展示的独立预期。"""

from copy import deepcopy
from io import BytesIO
from pathlib import Path
import unittest
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo

from narrative_probe import build_digest, digest, experiment, jobs, verify_results


def package(entries, year=2025):
    stream = BytesIO()
    with ZipFile(stream, "w") as archive:
        for name, content in entries:
            archive.writestr(ZipInfo(name, (year, 1, 1, 0, 0, 0)), content)
    return stream.getvalue()


def build(year=2025, first=b"A", second=b"B", main=b"main"):
    entries = [("BOOT-INF/classes/Application.class", main),
               ("BOOT-INF/lib/application.jar", package([("A.class", first)], year)),
               ("BOOT-INF/lib/helper.jar", package([("helper.properties", second)], year))]
    return package(entries, year)


class ProbeTest(unittest.TestCase):
    def setUp(self):
        self.records, self.outputs = [], []
        self.pins = {"build": build_digest(BytesIO(build())), "cases": {}}
        messages = [dict(role="SYSTEM", content="固定规则"), dict(role="SYSTEM", content="独立核验"),
                    dict(role="SYSTEM", content="【资料 1】\n【段落 1】\n晴天。"),
                    dict(role="ASSISTANT", content="【待校验回复，仅为候选，不能作为依据】\n【候选段落 1】\n晴天。"),
                    dict(role="USER", content="审查候选")]
        for key, raw, failure, reason in (("ok", '{"修改":[]}', None, None),
                                          ("syntax", '{"修改":', "parse_failed", "解析失败"),
                                          ("bad", '{"修改":[{}]}', "invalid_edit", "无效修改")):
            displayed = None if failure else "晴天。"
            self.records.append(dict(id=key, candidate="晴天。", sources=[dict(role="SYSTEM", text="晴天。")],
                                     attempts=[dict(attempt=1, raw=raw, displayed=displayed)]))
            result = dict(id=key + ".1", messages=deepcopy(messages), displayed=displayed, rejected=bool(failure))
            if reason:
                result["reason"] = reason
            self.outputs.append(result)
            self.pins["cases"][key + ".1"] = dict(messages=digest(messages), displayed=digest(displayed),
                                                   failure=failure, reason=digest(reason))

    def check(self):
        return verify_results(jobs(self.records), self.outputs, self.records, self.pins)

    def test_clearing_system_or_user_content_fails_even_when_roles_match(self):
        self.assertEqual(self.check()["failures"], {"parse_failed": 1, "invalid_edit": 1})
        for i in (0, 1, -1):
            messages = deepcopy(self.outputs[0]["messages"])
            self.outputs[0]["messages"][i]["content"] = ""
            with self.subTest(position=i), self.assertRaisesRegex(ValueError, "完整检查请求"):
                self.check()
            self.outputs[0]["messages"] = messages

    def test_rejections_cannot_change_reason_or_failure_stage(self):
        left, right = self.outputs[1:]
        left["reason"], right["reason"] = right["reason"], left["reason"]
        with self.assertRaisesRegex(ValueError, "拒绝原因"):
            self.check()
        left["reason"], right["reason"] = right["reason"], left["reason"]
        self.pins["cases"]["syntax.1"]["failure"] = "invalid_edit"
        with self.assertRaisesRegex(ValueError, "失败类别"):
            self.check()

    def test_displayed_and_output_cannot_be_changed_together(self):
        self.outputs[0]["displayed"] = self.records[0]["attempts"][0]["displayed"] = "雨天。"
        with self.assertRaisesRegex(ValueError, "修订结果"):
            self.check()

    def test_nested_archives_bind_content_but_ignore_zip_timestamps(self):
        expected = self.pins["build"]
        self.assertEqual(expected, build_digest(BytesIO(build(year=2026))))
        for field in ("first", "second", "main"):
            with self.subTest(field=field):
                self.assertNotEqual(expected, build_digest(BytesIO(build(**{field: b"changed"}))))
        nested = package([("A.class", b"A")])
        collision = package([("BOOT-INF/lib/a.jar", nested), ("BOOT-INF/lib/A.jar", nested)])
        with self.assertRaisesRegex(ValueError, "依赖名冲突"):
            build_digest(BytesIO(collision))

    def test_build_mismatch_stops_before_extraction_or_java(self):
        with patch.object(Path, "read_bytes", return_value=build(second=b"changed")), \
                patch.object(Path, "mkdir") as mkdir, patch("narrative_probe.subprocess.run") as invoke:
            with self.assertRaisesRegex(ValueError, "构建内容"):
                experiment(Path("candidate.jar"), Path("output"), self.records, self.pins)
            mkdir.assert_not_called()
            invoke.assert_not_called()
