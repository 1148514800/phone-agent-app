"""Run the opt-in host benchmarks serially, without a model account or connected phone."""

import argparse
import os
from pathlib import Path
import subprocess
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[1]
WRAPPER = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
# Each task reruns even when the previous invocation ran without the benchmark flag.
SUITES = (
    ("transport-https", "test", ("*selectedBinderTool*",), "LOCAL"),
    ("android/memory-core", "test", ("*HanMemoryRetrievalTest",), "MEMORY"),
    ("android/apps/gallery", "testDebugUnitTest",
     ("*GalleryOpaqueIdTest", "*GalleryCategoryCleanupTest"), "GALLERY"),
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle", default=str(WRAPPER), help="Gradle 8.9 executable")
    parser.add_argument("--offline", action="store_true", help="Use only cached build dependencies")
    args = parser.parse_args()
    command = [args.gradle, "--console=plain", "--no-parallel", "--max-workers=1"]
    if args.offline:
        command.append("--offline")
    env = os.environ.copy()
    for module, task, filters, flag in SUITES:
        env["PAOS_BENCH_" + flag] = "1"
        command += [":" + module.replace("/", ":") + ":" + task, "--rerun"]
        for pattern in filters:
            command += ["--tests", pattern]
    command += [":android:model-openai-compatible:benchmarkAgentHotPaths", "--args=payload"]
    subprocess.run(command, cwd=ROOT, env=env, check=True)

    for module, task, _, _ in SUITES:
        results = ROOT / module / "build" / "test-results" / task
        lines = []
        for xml in sorted(results.glob("TEST-*.xml")):
            out = ET.parse(xml).getroot().findtext("system-out", "")
            lines.extend(line for line in out.splitlines() if line.startswith(
                ("selected_read ", "agent_run ", "memory 200x600 ", "gallery_lookup ", "gallery_categories ")
            ))
        if not lines:
            raise RuntimeError(f"No benchmark output in {results}")
        print(*lines, sep="\n")


if __name__ == "__main__":
    main()
