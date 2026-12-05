"""Isolated diagnostic launcher for the built backend, without starting product workers."""

import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import zipfile


def prepare(jar, output):
    java_source = Path(__file__).with_name("NovelAgentChecker.java")
    with jar.open("rb") as stream:
        jar_hash = hashlib.file_digest(stream, "sha256").hexdigest()
    source_hash = hashlib.sha256(java_source.read_bytes()).hexdigest()
    cache = output / ".checker-runtime" / (jar_hash[:20] + "-" + source_hash[:12])
    classes = cache / "classes"
    marker = classes / "NovelAgentChecker.class"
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
                        "-cp", str(libs / "*"), "-d", str(classes), str(java_source)], check=True)
    return classes, jar_hash


def run_diagnostic(jar, output, request_file, result_file, timeout):
    classes, jar_hash = prepare(jar, output)
    # Product libraries, application.yml and profiles are resolved by the Boot loader.
    subprocess.run(["java", "-Dfile.encoding=UTF-8", "-Dloader.main=NovelAgentChecker",
                    "-Dloader.path=" + str(classes), "-cp", str(jar),
                    "org.springframework.boot.loader.launch.PropertiesLauncher", str(request_file),
                    str(result_file)], timeout=timeout, check=True)
    result = json.loads(result_file.read_text(encoding="utf-8"))
    result["backendJarSha256"] = jar_hash
    return result
