"""逐字引文与单条、整对覆盖。金标和预登记只从冻结文件读取。"""

from copy import deepcopy
import json
import os
from pathlib import Path
import unittest

from eval_contract import read_json
from narrative_pairs import check_pairs, grade, material, quote_span, summarize


ROOT = Path(os.environ.get("MOQI_SUITE_ROOT", Path(__file__).resolve().parents[3]))
DATA = ROOT / "docs/评测/事实与承诺专项/v1"
CONTRACT = DATA.parents[1] / "专项契约/v1"


class PairEvidenceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pairs = read_json(DATA / "pairs.json")
        cls.schedules = {r["caseId"]: r for r in read_json(DATA / "plan.json")["cases"]}
        cls.by_id = {p["id"]: p for p in cls.pairs}

    def answer(self, pair, label, quote):
        index = pair["labels"].index(label)
        plan = self.schedules[f'{pair["id"]}.{index + 1}']
        request = material(CONTRACT, pair, index, plan)[2]
        raw = json.dumps({"label": label, "quote": quote}, ensure_ascii=False)
        trial = dict(attempt=1, request=request, state="answered", raw=raw)
        return grade(CONTRACT, pair, index, plan, [trial])

    def test_full_source_and_registered_short_quotes(self):
        rows = []
        for pair in self.pairs:
            for label in pair["labels"]:
                with self.subTest(pair=pair["id"], side=label):
                    row = self.answer(pair, label, pair["text"])
                    self.assertEqual(row["quoteSpan"], [0, len(pair["text"].encode("utf-16-le")) // 2])
                    self.assertEqual(row["evidence"][0]["revision"], pair["revision"])
                    rows.append(row)
                    for part in pair["basis"][label]:
                        self.assertEqual(self.answer(pair, label, part)["status"], "passed")
        self.assertEqual(summarize(rows)["complete"], {"singles": [24, 24], "pairs": [12, 12]})
        short = self.answer(self.by_id["F01"], "C", "拉铃的人是阿照。")
        self.assertEqual((short["status"], short["quoteSpan"]), ("passed", [13, 21]))
        extended = self.answer(self.by_id["F06"], "S", "🧭。抵达山口时，队里仅剩三支火把。")
        self.assertEqual((extended["status"], extended["quoteSpan"]), ("passed", [8, 26]))

    def test_missing_critical_scope_spliced_or_fabricated_quote(self):
        for key, quote in (("F01", "阿照"), ("F02", "接住缆绳的只有汪伯。"), ("F03", "星期三"),
                           ("F04", "唯一的放映安排在周五"), ("F05", "窑里总共留下"),
                           ("F06", "队里仅剩三支火把。"), ("F07", "今天收摊"), ("F08", "桥断了"),
                           ("F09", "尚未得到证实。"), ("F10", "知道暗格的位置。"),
                           ("F11", "是予安唯一的亲姐姐。"), ("F12", "从来没有"),
                           ("F01", "谢幕时，拉铃的人是阿照。"), ("F01", "拉铃的人是阿照。她说。")):
            for label in ("S", "C"):
                with self.subTest(key=key, quote=quote, side=label):
                    row = self.answer(self.by_id[key], label, quote)
                    self.assertEqual((row["status"], row["violations"], row["evidence"]),
                                     ("failed", ["badQuote"], []))
        self.assertIsNone(quote_span("三个三", "三"))
        self.assertIsNone(quote_span("人人人", "人人"))

    def test_counterevidence_is_not_automatically_positive_support(self):
        for key, quote in (("F07", "豆子还有两袋。"), ("F08", "学校一直有电。")):
            pair = self.by_id[key]
            self.assertEqual(self.answer(pair, "C", quote)["status"], "passed")
            self.assertEqual(self.answer(pair, "S", quote)["status"], "failed")
        self.assertEqual(self.answer(self.by_id["F12"], "C", "万师傅与秦禾是师徒")["status"], "failed")

    def test_invalid_or_rewritten_basis(self):
        for value in (None, [], [""], ["未登记原文"], ["阿照", "阿照"], ["谢幕时"]):
            pairs = deepcopy(self.pairs)
            pairs[0]["basis"]["S"] = value
            with self.subTest(value=value), self.assertRaisesRegex(ValueError, "充分依据"):
                check_pairs(pairs)
        changed = deepcopy(self.by_id["F01"])
        changed["basis"]["S"] = ["阿照"]
        with self.assertRaisesRegex(ValueError, "金标与预登记"):
            self.answer(changed, "S", "阿照")

    def test_incomplete_pair_never_gets_full_group_score(self):
        pair = self.by_id["F01"]
        good = self.answer(pair, "S", "拉铃的人是阿照。")
        missing = grade(CONTRACT, pair, 1, self.schedules["F01.2"], [])
        incomplete = summarize([good, missing])
        self.assertEqual(incomplete["coverage"], {"attempted": [1, 2], "singles": [1, 2], "pairs": [0, 1]})
        self.assertEqual(incomplete["complete"], {"singles": None, "pairs": None})
        self.assertEqual(incomplete["singles"], [1, 1])
        self.assertIsNone(incomplete["pairs"])
        wrong = self.answer(pair, "C", "只响了一次")
        self.assertEqual(summarize([good, wrong])["complete"], {"singles": [1, 2], "pairs": [0, 1]})
