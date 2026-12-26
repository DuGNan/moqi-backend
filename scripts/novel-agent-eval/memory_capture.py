"""外部投影的受控凭证。原始采集先独立封存，随后由评审绑定归一结果。"""

import hashlib
import json

from archive_checks import require, verified
from eval_contract import read_json
from memory_pin import PLAN_SHA


def digest(value):
    data = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(data.encode()).hexdigest()


def load_archive(path, expected, keys):
    obj = verified(path, expected)
    require(obj == read_json(path) and set(obj) == keys and obj["planSha256"] == PLAN_SHA,
            "批次结构或计划不符")
    return obj


def nonempty(value):
    return type(value) is str and bool(value.strip())


def check_review(call, attempt, review):
    """人工判读的每个字段都必须能定位到原回复。文本含义仍需人工检查。"""
    require(set(review) == {"reviewer", "callId", "callSha256", "answerSha256", "quotes"}
            and nonempty(review["reviewer"]) and review["callId"] == call["callId"]
            and review["callSha256"] == digest(call) and review["answerSha256"] == digest(attempt["answer"]),
            "原始调用或归一判读绑定不符")
    quotes = review["quotes"]
    require(type(quotes) is dict and quotes.keys() == attempt["answer"].keys()
            and all(nonempty(q) and q in call["response"] for q in quotes.values()), "判读引文不符")


def check_calls(record, source, seen, reviews):
    attempts = record["attempts"]
    require(set(source) == {"caseId", "calls"} and source["caseId"] == record["caseId"]
            and type(source["calls"]) is list and len(source["calls"]) == len(attempts), "调用链错配")
    previous = None
    for n, (call, attempt) in enumerate(zip(source["calls"], attempts, strict=True), 1):
        state = attempt["state"]
        if state in ("not_applicable", "not_triggered"):
            require(set(call) == {"state", "reason"} and call["state"] == state and nonempty(call["reason"]),
                    "未触发或不适用缺理由")
            continue
        require(set(call) == {"callId", "attempt", "retryOf", "request", "response", "error"}
                and type(call["attempt"]) is int and call["attempt"] == n and call["retryOf"] == previous
                and nonempty(call["callId"]) and call["callId"] not in seen
                and call["request"] == attempt["material"], "调用身份、重试链或原始请求不符")
        previous = call["callId"]
        seen.add(previous)
        if state == "call_failed":
            require(nonempty(call["error"]) and call["response"] is None, "原始失败凭证缺失")
        else:
            require(nonempty(call["response"]) and call["error"] is None, "原始回复缺失")
            if state == "answered":
                require(previous in reviews, "缺少判读记录")
                check_review(call, attempt, reviews.pop(previous))


def load_assessment(path, sha, capture, capture_sha):
    require(bool(path) and bool(sha) and bool(capture) == bool(capture_sha), "外部批次与摘要不符")
    keys = {"planSha256", "records"}
    if not capture:
        return load_archive(path, sha, keys)["records"]
    data = load_archive(path, sha, keys | {"captureSha256", "reviews"})
    raw = load_archive(capture, capture_sha, {"planSha256", "model", "configuration", "trials"})
    require(data["captureSha256"] == capture_sha and nonempty(raw["model"]) and nonempty(raw["configuration"])
            and type(raw["trials"]) is list and len(raw["trials"]) == len(data["records"])
            and type(data["reviews"]) is dict, "独立采集批次不符")
    seen, reviews = set(), data["reviews"].copy()
    for record, source in zip(data["records"], raw["trials"], strict=True):
        check_calls(record, source, seen, reviews)
    require(not reviews, "存在多余判读")
    return data["records"]
