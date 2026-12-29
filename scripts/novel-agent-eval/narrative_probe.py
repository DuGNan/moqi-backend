"""经预登记的构建与编号请求离线验证 ChapterReplyGrounding，不加载服务、数据库或模型。"""

from collections import Counter
import hashlib
from io import BytesIO
import json
import os
from pathlib import Path
import subprocess
import zipfile

from archive_checks import require
from narrative_checks import render
from narrative_pairs import unique


def digest(value):
    raw = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"), allow_nan=False)
    return hashlib.sha256(raw.encode()).hexdigest()


def _members(archive):
    files = [info for info in archive.infolist() if not info.is_dir()]
    require(len(files) == len({f.filename for f in files}), "构建包内文件重名")
    return sorted(files, key=lambda info: info.filename)


def _library(name):
    return name.startswith("BOOT-INF/lib/") and name.endswith(".jar")


def build_digest(jar):
    """按条目名与解压内容绑定外层包及每个依赖。ZIP 时间戳和压缩方式不参与判定。"""
    entries, libraries = {}, set()
    with zipfile.ZipFile(jar) as archive:
        for info in _members(archive):
            name, raw = info.filename, archive.read(info)
            if not _library(name):
                entries[name] = hashlib.sha256(raw).hexdigest()
                continue
            base = name.removeprefix("BOOT-INF/lib/")
            require(base and not any(c in base for c in "/\\:") and base.casefold() not in libraries,
                    "依赖名冲突或目录越界")
            libraries.add(base.casefold())
            with zipfile.ZipFile(BytesIO(raw)) as dependency:
                entries[name] = digest({f.filename: hashlib.sha256(dependency.read(f)).hexdigest()
                                        for f in _members(dependency)})
    require(libraries, "构建包缺少依赖")
    return digest(entries)


def jobs(records):
    return [dict(id=f'{r["id"]}.{a["attempt"]}', candidate=r["candidate"], sources=r["sources"],
                 raw=a["raw"]) for r in records for a in r["attempts"] if "raw" in a]


def verify_results(requests, outputs, records, pins):
    expected = [a["displayed"] for row in records for a in row["attempts"] if "raw" in a]
    cases = pins["cases"]
    require(type(requests) is list and type(outputs) is list and digest(requests) == digest(jobs(records))
            and len(outputs) == len(expected) == len(cases) > 0
            and {job["id"] for job in requests} == cases.keys(), "检查试次或原包错配")
    failures = Counter()
    for job, result, final in zip(requests, outputs, expected, strict=True):
        pin = cases[job["id"]]
        messages = result["messages"]
        sources = job["sources"]
        require(result["id"] == job["id"] and result["displayed"] == final
                and result["rejected"] is (final is None) and digest(final) == pin["displayed"],
                "与产品解析或修订结果不一致")
        require([m["role"] for m in messages] == ["SYSTEM", "SYSTEM", *[s["role"] for s in sources],
                                                 "ASSISTANT", "USER"], "产品请求角色错配")
        require(digest(messages) == pin["messages"], "完整检查请求不符")
        for i, source in enumerate(sources, 1):
            require(messages[i+1]["content"] == f'【资料 {i}】\n【段落 1】\n{source["text"]}', "选入正文不符")
        numbered = "\n\n".join(f"【候选段落 {i}】\n{p}" for i, p in enumerate(job["candidate"].split("\n\n"), 1))
        require(messages[-2]["content"] == "【待校验回复，仅为候选，不能作为依据】\n" + numbered, "候选编号错误")

        # Java 异常原文与预登记原因逐条绑定，再与独立离线解析器判定的失败阶段交叉核对。
        state, rendered = render(job["candidate"], sources, job["raw"])
        failure = None if state == "checked" else state
        require(pin["failure"] == failure and rendered == final, "检查失败类别或修订错配")
        reason = result.get("reason")
        require(digest(reason) == pin["reason"]
                and ((failure is None and "reason" not in result)
                     or (failure is not None and type(reason) is str and reason.strip())), "拒绝原因不符")
        if failure:
            failures[failure] += 1
    return dict(planned=len(expected), appliedOrUnchanged=sum(x is not None for x in expected),
                rejected=expected.count(None), failures=dict(failures), modelCalled=False)


def experiment(jar, output, records, pins):
    # 同一份字节用于摘要与解包，构建不匹配时禁止加载 Java 类。
    binary = jar.read_bytes()
    build = build_digest(BytesIO(binary))
    require(build == pins["build"], "构建内容与预登记不符")
    output.mkdir(parents=True, exist_ok=False)
    libs = output / "lib"
    libs.mkdir()
    with zipfile.ZipFile(BytesIO(binary)) as archive:
        for info in _members(archive):
            if _library(info.filename):
                (libs / Path(info.filename).name).write_bytes(archive.read(info))
    source = Path(__file__).with_name("NarrativeProbe.java")
    requests = jobs(records)
    data, dest = output / "jobs.json", output / "results.json"
    data.write_text(json.dumps(requests, ensure_ascii=False), encoding="utf-8")
    subprocess.run(["javac", "-proc:none", "--release", "17", "-encoding", "UTF-8", "-cp", str(libs / "*"),
                    "-d", str(output), str(source)], check=True, timeout=90)
    subprocess.run(["java", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join([str(output), str(libs / "*")]),
                    "NarrativeProbe", str(data), str(dest)], check=True, timeout=90)
    recorded, returned = data.read_bytes(), dest.read_bytes()
    report = verify_results(json.loads(recorded, object_pairs_hook=unique),
                            json.loads(returned, object_pairs_hook=unique), records, pins)
    report["build"] = build
    report["sha256"] = {p.name: hashlib.sha256(raw).hexdigest()
                        for p, raw in ((jar, binary), (data, recorded), (dest, returned))}
    (output / "verification.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    return report
