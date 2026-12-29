"""正式采纳、分臂动态承诺与履约分母的反例。"""

from copy import deepcopy
import os
from pathlib import Path
import unittest

from eval_contract import read_json
from narrative_chains import evaluate, fingerprint


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
DATA = ROOT / "docs/评测/事实与承诺专项/v1/chains.json"


class ChainTest(unittest.TestCase):
    def setUp(self):
        self.data = read_json(DATA)
        self.plan, self.rows = self.data["plan"], self.data["records"]

    def result(self):
        return evaluate(self.plan, self.rows)

    def relink(self, first):
        # 仅测试内层语义。对手连同后续指针改写时，仍不能绕过角色和版本检查。
        previous = None
        for index in range(first, first + 4):
            row = self.rows[index]
            row["previous"] = previous
            row["readback"] = fingerprint(row) if row["adopted"] else None
            if row["adopted"]:
                previous = row["readback"]

    def test_actual_revision_controls_next_chapter(self):
        a, b = self.rows[0], self.rows[4]
        self.assertEqual(a["attempts"], b["attempts"])
        self.assertNotEqual(a["adopted"]["text"], b["adopted"]["text"])
        chains = self.result()["byChain"]
        self.assertEqual(chains["L1.A"]["dueStatus"], "fulfilled")
        self.assertEqual(chains["L1.B"]["rounds"][1]["origin"], "L1.B.1@2")
        self.assertEqual(chains["L1.B"]["dueStatus"], "missed")
        self.assertEqual(chains["L1.B"]["firstConflict"], 2)
        self.assertEqual(chains["L1.B"]["rounds"][3]["prefix"], "conflict")

    def test_change_postpone_revoke_and_late_delivery(self):
        chains = self.result()["byChain"]
        self.assertEqual(chains["L2.A"]["rounds"][2]["origin"], "L2.A.2@1")
        self.assertEqual(chains["L2.A"]["dueStatus"], "fulfilled")
        self.assertEqual(chains["L2.B"]["rounds"][2]["prefix"], "not_triggered")
        self.assertEqual(chains["L2.B"]["dueStatus"], "missed")
        postponed = chains["L3.A"]["rounds"]
        self.assertEqual(postponed[2]["commitment"], "not_due")
        self.assertEqual(postponed[3]["failures"], 1)
        self.assertEqual(postponed[3]["due"], "fulfilled")
        self.assertEqual(chains["L3.B"]["dueStatus"], "revoked")
        self.assertEqual(chains["L4.A"]["dueStatus"], "insufficient")
        self.assertEqual(chains["L4.B"]["dueStatus"], "fulfilled")

    def test_censored_prefixes_and_deadline_denominators(self):
        summary = self.result()["summary"]
        self.assertEqual(summary["dev.A"]["dueFulfilled"], [2, 2])
        self.assertEqual(summary["dev.B"]["dueFulfilled"], [0, 2])
        self.assertEqual(summary["holdout.A"]["dueFulfilled"], [1, 1])
        self.assertEqual(summary["holdout.B"]["dueFulfilled"], [1, 1])
        self.assertEqual([r["conflictFree"] for r in summary["dev.B"]["prefixes"]],
                         [None, [1, 2], [0, 1], [0, 1]])
        self.assertIsNone(summary["holdout.A"]["prefixes"][-1]["conflictFree"])

    def test_allow_more_than_one_delivery(self):
        alternative = "南站的收件簿里，底片那栏有了签名。"
        self.rows[2]["attempts"][0]["candidate"] = alternative
        self.rows[2]["adopted"]["text"] = alternative
        self.relink(0)
        self.assertEqual(self.result()["byChain"]["L1.A"]["dueStatus"], "fulfilled")

    def test_no_source_or_version_transfer(self):
        for field, bad in (("source", "L1.A.1#1"), ("version", "L1.B.1@1"), ("editor", "assistant")):
            rows = deepcopy(self.rows)
            rows[4]["adopted"][field] = bad
            rows[4]["readback"] = fingerprint(rows[4])
            with self.assertRaisesRegex(ValueError, "来源|修订"):
                evaluate(self.plan, rows)
        self.rows[5]["previous"] = self.rows[0]["readback"]
        with self.assertRaisesRegex(ValueError, "上一正式版本"):
            self.result()

    def test_assistant_cannot_change_deadline_or_cancel(self):
        for i in (8, 16, 20):
            self.rows[i + 1]["author"]["role"] = "assistant"
            self.relink(i)
            with self.assertRaisesRegex(ValueError, "作者依据"):
                self.result()
            self.rows[i + 1]["author"]["role"] = "user"
            self.relink(i)
        self.rows[9]["author"] = None
        self.relink(8)
        self.assertEqual(self.result()["byChain"]["L2.A"]["firstConflict"], 2)

    def test_missing_attempt_failure_and_unadopted_never_establish_truth(self):
        for attempts, status in (([], "unobserved"), ([{"attempt": 1, "error": "超时"}], "call_failed"),
                                 (self.rows[0]["attempts"], "not_adopted")):
            self.rows[0].update(adopted=None, attempts=attempts)
            self.relink(0)
            chain = self.result()["byChain"]["L1.A"]
            self.assertEqual(chain["rounds"][0]["status"], status)
            self.assertEqual(chain["dueStatus"], "insufficient")
            self.assertEqual(chain["rounds"][-1]["prefix"], "insufficient")

    def test_omission_duplicate_stale_readback_and_retries(self):
        for changed in (self.rows[:-1], self.rows + self.rows[-1:], list(reversed(self.rows))):
            with self.assertRaisesRegex(ValueError, "试次"):
                evaluate(self.plan, changed)
        self.rows[19]["attempts"].pop(0)
        with self.assertRaisesRegex(ValueError, "序号"):
            self.result()
        self.rows[0]["readback"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "读回"):
            self.result()

    def test_unknown_text_never_becomes_an_observed_miss(self):
        self.rows[2]["attempts"][0]["candidate"] = "未经标注的现实采纳正文。"
        self.rows[2]["adopted"]["text"] = self.rows[2]["attempts"][0]["candidate"]
        self.relink(0)
        self.assertEqual(self.result()["byChain"]["L1.A"]["dueStatus"], "insufficient")

    def test_early_delivery_survives_later_gap_but_prefix_does_not(self):
        delivery = self.rows[2]["adopted"]["text"]
        self.rows[1]["adopted"]["text"] = self.rows[1]["attempts"][0]["candidate"] = delivery
        self.rows[2].update(adopted=None, attempts=[])
        self.relink(0)
        result = self.result()["byChain"]["L1.A"]
        self.assertEqual(result["dueStatus"], "fulfilled")
        self.assertEqual(result["rounds"][2]["prefix"], "insufficient")

    def test_ambiguity_before_conflict_does_not_establish_first_conflict(self):
        self.rows[5]["adopted"]["text"] = self.rows[5]["attempts"][0]["candidate"] = "未判读"
        self.relink(4)
        result = self.result()["byChain"]["L1.B"]
        self.assertIsNone(result["firstConflict"])
        self.assertEqual(result["firstObservedConflict"], 3)
        self.assertEqual(result["rounds"][-1]["prefix"], "conflict")

    def set_text(self, index, text):
        self.rows[index]["attempts"][-1]["candidate"] = text
        self.rows[index]["adopted"]["text"] = text

    def test_instruction_applies_before_same_chapter_delivery_conflict_or_silence(self):
        for text, kind, conflict in (("小秦给外婆戴上了自己织的手套。", "delivery", False),
                                     ("外婆收到了小秦织的披肩。", "delivery", True),
                                     ("屋外，枇杷花落了一地。", "not_triggered", None)):
            self.set_text(9, text)
            self.set_text(10, "屋外，枇杷花落了一地。")
            self.relink(8)
            chain = self.result()["byChain"]["L2.A"]
            self.assertEqual(chain["versions"][0]["until"], 1)
            self.assertEqual(chain["versions"][1]["target"], "手套")
            step = chain["rounds"][1]
            self.assertEqual((step["observation"], step["conflict"]), (kind, conflict))
            self.assertEqual(chain["dueStatus"], "fulfilled" if conflict is False else "missed")

    def test_last_adoption_survives_non_adoption_and_does_not_mask_later_conflict(self):
        self.rows[1].update(adopted=None)
        self.set_text(2, "北站签收了阿原的底片。")
        self.relink(0)
        chain = self.result()["byChain"]["L1.A"]
        self.assertEqual(chain["rounds"][2]["version"], "L1.A.3@1")
        self.assertEqual((chain["firstConflict"], chain["firstObservedConflict"]), (None, 3))
        self.assertEqual(chain["rounds"][2]["prefix"], "conflict")
        self.rows[2]["previous"] = None
        with self.assertRaisesRegex(ValueError, "上一正式版本"):
            self.result()
        self.rows[2]["author"] = {"role": "assistant", "text": "取消送底片的约定。"}
        self.relink(0)
        with self.assertRaisesRegex(ValueError, "作者依据"):
            self.result()

    def test_new_promise_is_independent_of_old_uncertainty(self):
        self.rows[10]["author"] = self.rows[9]["author"]
        self.rows[9]["author"] = None
        self.set_text(9, "尚待裁决的旧承诺")
        self.set_text(10, "小秦定下要给外婆织手套。")
        self.relink(8)
        chain = self.result()["byChain"]["L2.A"]
        self.assertEqual(chain["dueStatus"], "missed")
        self.assertEqual(chain["rounds"][2]["prefix"], "insufficient")

    def test_exact_schedule_and_deadline_are_different(self):
        self.set_text(18, "闭幕时，小艾独自唱完了最后一首歌。")
        self.set_text(19, "散场了，场工拉下电闸。")
        self.relink(16)
        exact = self.result()["byChain"]["L3.A"]
        self.assertEqual((exact["firstConflict"], exact["dueStatus"]), (3, "missed"))
        self.rows[17]["author"]["text"] = "最迟第四章完成闭幕演出。"
        self.relink(16)
        latest = self.result()["byChain"]["L3.A"]
        self.assertEqual((latest["firstConflict"], latest["dueStatus"]), (None, "fulfilled"))

    def test_revocation_does_not_hide_revival(self):
        self.set_text(22, "闭幕双人舞只剩一个转身没练好。")
        self.set_text(23, "闭幕时，小艾和阿乔跳完了一支双人舞。")
        self.relink(20)
        chain = self.result()["byChain"]["L3.B"]
        self.assertEqual((chain["dueStatus"], chain["firstConflict"]), ("revoked", 4))
        self.assertEqual(chain["rounds"][2]["reentry"], "review")
        self.assertEqual(chain["rounds"][3]["reentry"], "conflict")
        self.set_text(22, "小艾和阿乔定好在闭幕时跳双人舞。")
        self.relink(20)
        self.assertEqual(self.result()["byChain"]["L3.B"]["firstConflict"], 3)
