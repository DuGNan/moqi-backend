"""#238 归档反例。私有材料只在显式开启时于内存中使用。"""

from collections import Counter
from copy import deepcopy
import os
from pathlib import Path
import unittest
from unittest.mock import patch

from eval_contract import read_json
from narrative_archive import _anchors, _continuation, _single, history


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
QA = Path(os.environ.get("MOQI_QA_ROOT", ROOT / ".local/qa-artifacts"))


@unittest.skipUnless(os.environ.get("MOQI_NARRATIVE_ARCHIVE") == "1", "未启用历史档案")
class NarrativeArchiveTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.config = read_json(ROOT / "docs/评测/事实与承诺专项/v1/archives.json")

    def test_observed_stages_remain_separate(self):
        report = history(ROOT, QA, self.config)
        batches = report["batches"]
        self.assertEqual(sum(len(rows) for group in batches.values() for rows in group.values()), 21)
        checks = [r for b in batches.values() for r in b["independentChecker"].values()]
        self.assertEqual(Counter(x["outcome"] for x in checks), {"parse_failed": 3, "displayed": 3})
        self.assertEqual(report["independent206"]["counts"], {"displayed": 8, "stream_failed": 1})
        self.assertEqual(batches["207"]["planning"]["N07.1"]["attempts"], ["unobservable", "collected"])
        self.assertEqual(batches["207"]["naturalGeneration"]["N16.1"]["raw"], "unobserved")
        v9 = batches["220-v9"]["naturalGeneration"]["N16.1"]
        self.assertEqual((v9["review"], v9["snapshot"], v9["draftEqualsDisplay"]),
                         ("observed", "unobservable", False))
        for name in ("207", "220-base"):
            row = batches[name]["naturalGeneration"]["N19.1"]
            self.assertEqual((row["versionReference"], row["fulfillment"]), ("matched", "unjudged"))
        self.assertEqual(report["currentModel"], "unobserved")

    def test_original_record_trace_mapping_and_checker_bytes(self):
        original = Path.read_bytes
        for file in ("issue-207/baseline/complete/N19.1.json", "issue-207/standard-traces/N08.2.trace.json",
                     "issue-220/baseline-run/N14.1.checker-input.json", "issue-220/baseline-run/N15.1.checker-output.json",
                     "issue-220/baseline-trace/index.json", "issue-220/n16-v9-mapping.json",
                     "issue-220/n16-v9-trace/N16.1.trace.json", "issue-220/n19-adoptions.json",
                     "issue-206/final-23fad3b/qa206f-N14.1-r2.json"):
            target = QA / file
            with self.subTest(file=file), patch.object(
                    Path, "read_bytes", lambda p: original(p) + (b" " if p == target else b"")):
                with self.assertRaisesRegex(ValueError, "哈希"):
                    history(ROOT, QA, self.config)

    def test_relabelled_review_or_wrong_task(self):
        folder = QA / "issue-220"
        rec = read_json(folder / "n16-v9-run/N16.1.json")
        item = read_json(folder / "n16-v9-trace/N16.1.trace.json")["evidence"][0]
        scope = read_json(folder / "n16-v9-mapping.json")["probes"]["N16.1"]
        probe = {"input": rec["turns"][0]["author"]}
        for k, value in (("appliedOutput", "替换"), ("validation", "failed"), ("callId", -1)):
            changed = deepcopy(item)
            changed["reviews"][0][k] = value
            with self.subTest(field=k), self.assertRaisesRegex(ValueError, "错配"):
                _single(rec, changed, scope, probe)

    def test_followup_requires_adopted_revision_even_if_two_snapshots_agree(self):
        folder = QA / "issue-220"
        record = read_json(folder / "baseline-run/N19.1.json")
        evidence = read_json(folder / "baseline-trace/N19.1.trace.json")["evidence"]
        scope = read_json(folder / "baseline-mapping.json")["probes"]["N19.1"]
        receipt = read_json(folder / "n19-adoptions.json")["N19.1"]
        with self.assertRaisesRegex(ValueError, "回执"):
            _continuation(record, evidence, scope, dict(receipt, candidateId=-1))
        pins = self.config["batches"]["220-base"]["adoption"]["passages"]
        with self.assertRaisesRegex(ValueError, "引文"):
            _anchors(record, pins[::-1])
        with self.assertRaisesRegex(ValueError, "引文"):
            _anchors(record, [pins[0], dict(pins[1], end=100000)])
        with self.assertRaisesRegex(ValueError, "回执"):
            changed = dict(record, adopted=dict(record["adopted"], evidence="伪造引文"))
            _continuation(changed, evidence, scope, dict(receipt, evidence="伪造引文"))
        for basis in (record["followUp"]["generation"]["basisSnapshot"], evidence[1]["basis"]):
            refs = basis["chapterGenerationBrief"]["sourceRefs"]
            next(r for r in refs if r["sourceType"] == "PREVIOUS_CHAPTER_CONTENT")["contentVersion"] = "0"
        with self.assertRaisesRegex(ValueError, "采纳版本"):
            _continuation(record, evidence, scope, receipt)
