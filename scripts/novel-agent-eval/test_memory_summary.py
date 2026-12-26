"""#237 摘要继承、助手历史转换和实际下游请求的反例。"""

from copy import deepcopy
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from eval_contract import read_json
from memory_summary import _check_entries, audit_session, replay_summary


class AuthorityTest(unittest.TestCase):
    def test_mixed_lineage_cannot_promote_assistant(self):
        # 上一版混合来源含作者 1 和助手 2。下一版只能凭原作者发言或新作者发言确认。
        index = {1: {"messageRole": "user"}, 2: {"messageRole": "assistant"},
                 3: {"messageRole": "user"}, 4: {"messageRole": "user"}}
        for kind in ("author_decision", "rejected"):
            old = [{"kind": kind, "text": "先按旧稿处理", "sourceMessageIds": [1, 2]},
                   {"kind": "open_question", "text": "是否改稿", "sourceMessageIds": [3]}]
            for refs in ([1], [4], [1, 2], [2], [2, 3], [3]):
                with self.subTest(kind=kind, refs=refs):
                    summary = {"entries": [{"kind": kind, "text": "处理旧稿", "sourceMessageIds": refs}]}
                    if {1, 4}.intersection(refs):
                        _check_entries(summary, old, {4}, index)
                    else:
                        with self.assertRaisesRegex(ValueError, "作者依据"):
                            _check_entries(summary, old, {4}, index)

    def test_unknown_kind_and_duplicate_sources(self):
        for kind, refs in (("unknown", [1]), ("suggestion", [1, 1]), ("focus", [True]), ("focus", [2])):
            with self.subTest(kind=kind, refs=refs), self.assertRaisesRegex(ValueError, "摘要"):
                _check_entries({"entries": [{"kind": kind, "text": "旧稿", "sourceMessageIds": refs}]},
                               [], {1}, {1: {"messageRole": "user"}})


@unittest.skipUnless(os.environ.get("MOQI_MEMORY_ARCHIVE") == "1", "未启用 #198 私有归档")
class SummaryArchiveTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        root = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
        qa = Path(os.environ.get("MOQI_QA_ROOT", root / ".local/qa-artifacts"))
        cls.plan = read_json(root / "docs/评测/记忆专项/v1/plan.json")
        cls.files = {name: read_json(qa / "issue-198/continuous-v4" / name) for name in cls.plan["summaryFiles"]}

    def test_downstream_role_label_slot_order_and_duplicates(self):
        for change in ("role", "label", "slot", "order", "duplicate"):
            files = deepcopy(self.files)
            calls = files["summary-provider/calls.json"]
            entries = json.loads(next(c["raw"] for c in calls if c["stage"] == "summary"))["entries"]
            messages = next(c["messages"] for c in calls if c["stage"] == "execution")
            body = messages[4]
            if change == "role":
                body["role"] = "USER"
            elif change == "label":
                body["content"] = body["content"].replace("作者明确选择：", "助手候选建议：")
            elif change == "slot":
                messages[3], messages[4] = messages[4], messages[3]
            elif change == "order":
                a, b = [e["text"] for e in entries[:2]]
                body["content"] = body["content"].replace(a, "占位").replace(b, a).replace("占位", b)
            else:
                messages.append(body)
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "下游压缩"):
                audit_session(files, "summary-", "summary-provider")

    def test_assistant_transform_and_skipped_pair(self):
        for change in ("blank", "relabel", "skip"):
            files = deepcopy(self.files)
            call = next(c for c in files["provider/calls.json"] if c["stage"] == "summary")
            body = json.loads(call["messages"][1]["content"])
            if change == "skip":
                del body["messages"][2:4]
            else:
                item = body["messages"][1]
                item["content"] = "" if change == "blank" else "【作者已保存】\n" + item["content"].split("\n", 1)[1]
            call["messages"][1]["content"] = json.dumps(body)
            with self.subTest(change=change), self.assertRaisesRegex(ValueError, "助手历史转换|压缩遗漏"):
                audit_session(files, "", "provider")

    def test_import_cannot_relabel_even_with_matching_copy(self):
        files = deepcopy(self.files)
        link = next(x for x in reversed(files["summary-import-provenance.json"]) if x["messageRole"] == "assistant")
        copied = link["newMessage"]
        dest = next(m for m in files["summary-messages.json"]["messages"] if m["id"] == copied["id"])
        dest["content"] = copied["content"] = "【作者已确认】\n" + dest["content"].split("\n", 1)[1]
        # 单独走内层检查。连同副本及摘要请求一起改，仍必须追溯到原任务的结果和应用状态。
        for call in files["summary-provider/calls.json"]:
            if call["stage"] == "summary":
                payload = json.loads(call["messages"][1]["content"])
                for item in payload["messages"]:
                    if item["sourceMessageId"] == copied["id"]:
                        item["content"] = item["content"].split("\n", 1)[0] + "\n" + dest["content"]
                        call["messages"][1]["content"] = json.dumps(payload)
                        files["summary-provider/memory.json"][0]["source"] = call["messages"]
        with patch("memory_summary.verified", side_effect=files.values()), self.assertRaisesRegex(ValueError, "助手导入"):
            replay_summary(Path("."), self.plan)

    def test_missing_repair(self):
        files = deepcopy(self.files)
        calls = files["summary-provider/calls.json"]
        calls.remove(next(x for x in calls if x["stage"] == "repair"))
        with self.assertRaisesRegex(ValueError, "重试链"):
            audit_session(files, "summary-", "summary-provider")
