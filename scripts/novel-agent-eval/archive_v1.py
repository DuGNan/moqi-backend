"""#207 单轮历史归档适配。只读输入，输出必须使用全新目录。"""

import hashlib
import json
from pathlib import Path
import subprocess
import sys

from eval_contract import read_json, require


# 固定可执行依赖的信任起点，不能让待复算目录自行提供执行许可。
PROFILE_SHA256 = "2f801e5f77b9f84fa9ce9a08ff7e4ecef3267252fd4977e8a70f21c5eeebd6b4"
BOOTSTRAP = """
import runpy, sys
sys.path.insert(0, sys.argv.pop(1))
sys.argv[0] = sys.path[0] + "/score.py"
runpy.run_path(sys.argv[0], run_name="__main__")
"""


def _checked(path, expected):
    require(path.is_file(), f"缺少归档文件 {path.name}")
    data = path.read_bytes()
    require(hashlib.sha256(data).hexdigest() == expected, f"哈希不符 {path.name}")
    return data


def _environment():
    return {"implementation": sys.implementation.name, "python": sys.version.split()[0],
            "platform": sys.platform, "encoding": "utf-8", "isolated": True}


def _check_records(folder, expected):
    digest = hashlib.sha256()
    for path in sorted(folder.glob("*.json")):
        digest.update(path.name.encode() + b"\0" + hashlib.sha256(path.read_bytes()).digest())
    require(digest.hexdigest() == expected, "运行记录集哈希不符")


def adapt(report, expected_probes):
    """保留未观测、零分母与显式失败的区别，不从汇总值推算逐题状态。"""
    rows = report["details"]
    ids = [row["probe"] for row in rows]
    require(len(set(ids)) == len(ids) == report["observedAttempts"]
            and set(ids) == set(expected_probes), "探针重复、缺失或错配")
    return {
        "releaseStatus": report["releaseStatus"],
        "statusCounts": report["statusCounts"],
        "missingFullSuiteAttempts": report["missingFullSuiteAttempts"],
        "pending": report["pending"],
        "hardFailures": report["hardFailures"],
        "metrics": report["metrics"],
        "probes": {row["probe"]: {
            "status": row["collectionStatus"],
            "metrics": {key: row["metrics"].get(key) for key in report["metrics"]},
            "observed": sorted(row["metrics"]),
        } for row in rows},
    }


def compare_reports(reference, candidate, probes):
    actual = adapt(candidate, probes)
    expected = adapt(reference, probes)
    for section, value in expected.items():
        if isinstance(value, dict):
            for key in value.keys() | actual[section].keys():
                require(key in value and key in actual[section] and value[key] == actual[section][key],
                        f"归档差异 {section}.{key}")
        else:
            require(value == actual[section], f"归档差异 {section}")
    require(reference == candidate, "其他归档字段不一致")
    return actual


def replay(root, archive, checker, output):
    """以已验证的冻结评分器执行一次全量，再用当前评分函数独立复算两种映射。"""
    root, archive, checker, output = (Path(p).resolve() for p in (root, archive, checker, output))
    profile = json.loads(_checked(root / "docs/评测/专项契约/v1/replay-207.json", PROFILE_SHA256))
    index = json.loads(_checked(root / "docs/评测/main基线索引.json", profile["indexSha256"]))
    scripts = {n: _checked(archive / "frozen-scorer" / n, h)
               for n, h in index["verifiedScorerFiles"].items()}
    scripts["checker.py"] = _checked(checker, profile["checker"]["sha256"])
    require(_environment() == profile["environment"], f"历史复算环境不可比 {_environment()}")
    suite_path = root / index["suite"]["path"]
    suite = json.loads(_checked(suite_path, index["suite"]["sha256"]))
    require(suite["version"] == index["suite"]["version"], "题库版本不一致")
    _checked(archive / index["mapping"]["path"], index["mapping"]["sha256"])
    annotations = archive / "baseline/annotations.json"
    labels = json.loads(_checked(annotations, profile["annotationsSha256"]))
    records = archive / "baseline/complete"
    _check_records(records, profile["recordSetSha256"])
    manifest = read_json(records / "manifest.json")
    require(manifest["suiteSha256"] == index["suite"]["sha256"]
            and manifest["mappingSha256"] == index["mapping"]["sha256"]
            and all(index["model"][k] == v for k, v in manifest["model"].items()),
            "运行清单与索引不匹配")
    full = index["reports"]["allCasesSingleTrial"]
    small = index["reports"]["smallSingleTrial"]
    expected = json.loads(_checked(archive / full["path"], full["sha256"]))
    subset = json.loads(_checked(archive / small["path"], small["sha256"]))
    require(manifest == expected["manifest"] == subset["manifest"], "归档实验臂或配置不匹配")

    # 仅复制三份已核对字节。-I -S 排除用户路径、环境变量、site 与当前目录。
    output.mkdir(parents=True, exist_ok=False)
    runtime = output / "runtime"
    runtime.mkdir()
    for name, data in scripts.items():
        (runtime / name).write_bytes(data)
    frozen = output / "frozen.json"
    subprocess.run([sys.executable, "-I", "-S", "-B", "-X", "utf8", "-c", BOOTSTRAP,
                    str(runtime), "--suite", str(suite_path), "--run", str(records),
                    "--annotations", str(annotations), "--output", str(frozen)],
                   cwd=output, check=True, timeout=90)
    _checked(frozen, full["sha256"])

    from run import SMALL, load_records, write
    from score import probe_index, score

    all_ids = set(probe_index(suite))
    require(set(small["caseIds"]) == SMALL and len(suite["cases"]) == full["caseCount"],
            "基线题号漂移")
    small_ids = {pid for pid in all_ids if pid.split(".")[0] in SMALL}
    raw = load_records(records)
    require(len(raw) == len(all_ids) and {r["probe"] for r in raw} == all_ids, "原始探针错配")
    result = {"environment": _environment(), "frozenSha256": full["sha256"]}
    for name, config, ids, reference in (("all", full, all_ids, expected),
                                         ("small", small, small_ids, subset)):
        require(len(ids) == config["observedAttempts"], f"{name} 试次不齐")
        selected = [row for row in raw if row["probe"] in ids]
        current = score(suite, selected, {k: v for k, v in labels.items() if k in ids})
        current["manifest"] = manifest
        result[name] = compare_reports(reference, current, ids)
    require(all(result["all"]["probes"][key] == row
                for key, row in result["small"]["probes"].items()), "小集映射与全量不一致")
    write(output / "comparison.json", result)
    return result
