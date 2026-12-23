"""Isolated diagnostic launcher for the built backend, without starting product workers."""

import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import zipfile


def prepare(jar, output, main="NovelAgentChecker"):
    # Archives before the sentence reviewer existed must still compile the legacy bridge.
    sources = [Path(__file__).with_name("NovelAgentChecker.java")]
    if main == "NovelAgentSentenceChecker":
        sources.append(Path(__file__).with_name("NovelAgentSentenceChecker.java"))
    with jar.open("rb") as stream:
        jar_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    source_hash = hashlib.sha256(b"".join(source.read_bytes() for source in sources)).hexdigest()
    cache = output / ".checker-runtime" / (jar_hash[:20] + "-" + source_hash[:12])
    classes = cache / "classes"
    marker = classes / (main + ".class")
    if not marker.is_file():
        libs = cache / "lib"
        libs.mkdir(parents=True, exist_ok=True)
        classes.mkdir(exist_ok=True)
        with zipfile.ZipFile(jar) as archive:
            for entry in archive.infolist():
                if entry.filename.startswith("BOOT-INF/lib/") and entry.filename.endswith(".jar"):
                    with archive.open(entry) as src, (libs / Path(entry.filename).name).open("wb") as dest:
                        shutil.copyfileobj(src, dest)
        subprocess.run(["javac", "-proc:none", "--release", "17", "-encoding", "UTF-8",
                        "-cp", str(libs / "*"), "-d", str(classes), *map(str, sources)], check=True)
    return classes, jar_hash


def run_diagnostic(jar, output, request_file, result_file, timeout):
    mode = json.loads(request_file.read_text(encoding="utf-8")).get("checkerMode", "legacy")
    main = {"legacy": "NovelAgentChecker", "sentence": "NovelAgentSentenceChecker"}[mode]
    classes, jar_hash = prepare(jar, output, main)
    # Product libraries, application.yml and profiles are resolved by the Boot loader.
    subprocess.run(["java", "-Dfile.encoding=UTF-8", "-Dloader.main=" + main,
                    "-Dloader.path=" + str(classes), "-cp", str(jar),
                    "org.springframework.boot.loader.launch.PropertiesLauncher", str(request_file),
                    str(result_file)], timeout=timeout, check=True)
    result = json.loads(result_file.read_text(encoding="utf-8"))
    result["backendJarSha256"] = jar_hash
    return result
