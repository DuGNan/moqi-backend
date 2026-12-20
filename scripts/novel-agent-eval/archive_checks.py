"""#234、#235 共用的历史文件、试次及可观测请求检查。"""

import hashlib
import json


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def verified(path, digest, *, tracked=False):
    require(path.is_file(), f"缺少冻结文件 {path.name}")
    data = path.read_bytes()
    if tracked:  # 仅 Git 管理的题库允许 Windows 检出换行，私有归档逐字节核验。
        data = data.replace(b"\r\n", b"\n")
    require(hashlib.sha256(data).hexdigest() == digest, f"{path.name} 哈希不符")
    return json.loads(data)


def check_trials(run, traces, trials):
    """仅核对本专项抽取的探针族，拒绝同题的额外重试或单边文件。"""
    selected = {key.split(".r")[0] for key in trials}
    require(trials and len(trials) == len(set(trials)), "试次清单为空或重复")
    for directory, suffix in ((run, ".json"), (traces, ".trace.json")):
        actual = set()
        for path in directory.glob("*" + suffix):
            key = path.name.removesuffix(suffix)
            if key.split(".r")[0] in selected:
                actual.add(key)
        require(actual == set(trials), f"{directory.name} 试次文件不符")


def request_evidence(request):
    """返回证据状态与可读片段。残缺内容仍可证明泄漏，不能据其缺席断言安全。"""
    request = request if isinstance(request, dict) else {}
    messages = request.get("messages")
    present = isinstance(messages, list) and bool(messages)
    texts = []
    invalid = []
    for index, message in enumerate(messages if present else []):
        item = message if isinstance(message, dict) else {}
        content = item.get("content")
        readable = isinstance(content, str) and bool(content.strip())
        if readable:
            texts.append(content)
        if (not readable or item.get("role") not in ("SYSTEM", "USER", "ASSISTANT", "TOOL")
                or item.get("redacted") or item.get("truncated")):
            invalid.append(f"messages[{index}]")
    if not present:
        invalid.append("messages")
    invalid.extend(k for k in ("truncated", "redacted") if request.get(k))
    status = "missing" if not present else "partial" if invalid else "complete"
    return {"present": present, "status": status, "missingFields": invalid}, texts


def check_records(folder, expected):
    """沿用 #233 的文件名与内容联合摘要，隔离对 v1 实现细节的依赖。"""
    from archive_v1 import _check_records
    _check_records(folder, expected)
