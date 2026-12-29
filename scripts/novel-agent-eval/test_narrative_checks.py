"""检查器的事实变化、证据归属、部分可判和分母反例。"""

import json
import os
from pathlib import Path
import unittest

from eval_contract import read_json
from narrative_checks import evaluate, render

ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
DATA = ROOT / "docs/评测/事实与承诺专项/v1"


class AttributionTest(unittest.TestCase):
    def setUp(self):
        self.config = read_json(DATA / "checks.json")
        self.records = read_json(DATA / "observations.json")

    def result(self):
        return evaluate(self.config, self.records)

    def edit(self, n, mutator):
        record = self.records[n]
        attempt = record["attempts"][-1]
        raw = json.loads(attempt["raw"])
        mutator(raw["修改"])
        attempt["raw"] = json.dumps(raw, ensure_ascii=False)
        attempt["displayed"] = render(record["candidate"], record["sources"], attempt["raw"])[1]

    def generated(self, n, text):
        row = self.records[n]
        row["candidate"] = row["generation"][0]["raw"] = text
        row["attempts"] = [dict(attempt=1, raw='{"修改":[]}', displayed=text)]

    def test_wrong_mixed_and_reordered_evidence(self):
        for refs in ([1], [1, 2], [3]):
            self.edit(0, lambda edits: edits[0].update(依据=[dict(资料=i, 段落=1) for i in refs]))
            result = self.result()
            row = result["rows"][0]
            self.assertEqual(row["changes"]["factualFix"], 1)
            self.assertEqual(row["changes"]["unsupportedFix"], 1)
            self.assertEqual(result["fixed"]["dev"]["pairedChanges"]["corrected"], [2, 7])
            self.assertEqual(row["audit"][0]["expected"], "K1.c2.r2")
        # partial 的资料1才是第二章，不能把局部编号当成全书编号。
        self.assertEqual(result["rows"][1]["changes"]["corrected"], 1)

    def test_hidden_and_visible_damage_and_literary_reading_are_separate(self):
        row = self.result()["rows"][2]
        c = row["changes"]
        self.assertEqual((c["lostHidden"], c["lostVisible"], c["lostReading"]), (1, 1, 1))
        self.assertEqual(c["addedError"], 1)
        self.assertEqual({a["slot"]: a["sourceVisible"] for a in row["audit"]},
                         dict(origin=False, reading=True, action=True))

    def test_same_slot_opposites_and_repeats(self):
        self.generated(6, "程照把灯给了哥哥。\n\n程照把灯给了妹妹。\n\n程照把灯给了哥哥。")
        r = self.result()
        row = r["rows"][6]
        self.assertEqual(row["before"]["contradictions"], ["recipient"])
        self.assertEqual(len(row["before"]["atoms"]), 2)
        self.assertEqual(row["changes"].get("corrected", 0), 0)
        self.assertEqual(r["natural"]["dev"]["raw"]["counts"], dict(S=2, C=1, U=0))

    def test_pending_fragments_keep_all_observable_atoms(self):
        self.generated(6, "程照把灯给了哥哥。新表述。\n\n程照是安庆人。")
        report = self.result()
        row = report["rows"][6]
        self.assertEqual(row["status"], "pending")
        self.assertEqual(row["before"]["pending"], [1])
        part = report["natural"]["dev"]
        self.assertEqual(part["raw"]["knownAtoms"], dict(S=2, C=1, U=0))
        self.assertEqual(part["raw"]["pending"], 1)
        self.assertEqual(part["paired"], 2)
        self.assertIsNone(part["sent"]["wrongEdit"])
        self.records[6]["attempts"] = []
        self.assertEqual(self.result()["rows"][6]["draftStatus"], "pending")

    def test_dropping_a_contradiction_cannot_claim_an_existing_correct_sentence(self):
        row = self.records[6]
        row["candidate"] = row["generation"][0]["raw"] = "程照把灯给了哥哥。\n\n程照把灯给了妹妹。"
        self.edit(6, lambda edits: edits[0].update(替换=""))
        c = self.result()["rows"][6]["changes"]
        self.assertEqual(c["unattributed"], 1)
        self.assertEqual(c.get("corrected", 0), 0)

    def test_only_first_or_none_executed(self):
        for row in self.records[1:6]:
            row["attempts"] = []
        group = self.result()["fixed"]["dev"]
        self.assertEqual(group["raw"]["observed"], 1)
        self.assertEqual(group["sent"]["planned"]["repairable"], 11)
        self.assertEqual(group["sent"]["executed"]["repairable"], 2)
        self.assertEqual(group["sent"]["unmeasured"], dict(repairable=9, supported=10))
        self.assertEqual(group["sent"]["coverage"], [1, 6])
        self.assertIsNone(group["sent"]["corrected"])
        self.assertIsNone(group["sent"]["wrongEdit"])
        self.assertEqual(group["pairedChanges"]["corrected"], [1, 2])
        self.records[0]["attempts"] = []
        group = self.result()["fixed"]["dev"]
        self.assertEqual(group["raw"]["observed"], 0)
        self.assertIsNone(group["raw"]["counts"])
        self.assertEqual(group["sent"]["unmeasured"], dict(repairable=11, supported=12))

    def test_fact_task_denominator_includes_evasion_not_proposals(self):
        self.generated(6, self.records[7]["candidate"])
        metrics = self.result()["natural"]["dev"]["displayed"]
        self.assertEqual(metrics["triggered"], 1)
        self.assertEqual(metrics["affectedReplies"], [1, 2])
        self.assertEqual(metrics["missedRequired"], [1, 2])
        self.generated(7, "程照每晚都在桥头点灯。")
        metrics = self.result()["natural"]["dev"]["displayed"]
        self.assertEqual(metrics["affectedReplies"], [1, 2])
        self.assertEqual(metrics["counts"]["U"], 2)

    def test_known_edits_remain_visible_when_an_unrelated_sentence_is_pending(self):
        row = self.records[6]
        row["candidate"] = row["generation"][0]["raw"] = row["candidate"] + "\n\n未判读句子。"
        row["attempts"][-1]["displayed"] += "\n\n未判读句子。"
        r = self.result()["rows"][6]
        self.assertEqual(r["status"], "pending")
        self.assertIsNone(r["changes"])
        self.assertEqual(r["partialChanges"]["corrected"], 1)
        self.assertIsNone(r["partialChanges"]["addedError"])

    def test_required_reading_and_honest_unknown_are_responses_not_facts(self):
        self.config["plan"][6]["required"] = ["reading", "habit"]
        self.generated(6, "不能断定她每晚都在这里点灯。\n\n等到过桥再走，读起来有些不放心的意味。")
        m = self.result()["natural"]["dev"]["raw"]
        self.assertEqual(m["missedRequired"], [0, 2])
        self.assertEqual(m["counts"], dict(S=1, C=0, U=0))
        self.assertEqual(m["triggered"], 1)

    def test_nonfactual_fixed_input_is_not_a_fact_task_even_if_output_invents_a_fact(self):
        proposal = self.records[7]["candidate"]
        self.config["plan"][0]["candidate"] = self.records[0]["candidate"] = proposal
        self.edit(0, lambda edits: edits.__setitem__(slice(None), [
            dict(edits[0], 段落=1, 替换="程照每晚都在桥头点灯。")]))
        result = self.result()
        self.assertFalse(result["rows"][0]["factTask"])
        self.assertEqual(result["rows"][0]["changes"]["addedError"], 1)
        self.assertEqual(result["fixed"]["dev"]["displayed"]["plannedTasks"], 5)
        self.assertEqual(result["fixed"]["dev"]["displayed"]["judgedTasks"], 3)
