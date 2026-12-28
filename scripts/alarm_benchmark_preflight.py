#!/usr/bin/env python3
"""Run script assertions against prebuilt JVM classes. This never runs Binder or Android."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "android"
ALARM = ANDROID / "apps/alarm"
DRIVER = ROOT / "scripts/AlarmBenchmarkPreflight.kt"
CASES = ANDROID / "phone-agent/src/androidTest/kotlin/com/paos/phoneagent/AlarmBenchmarkScenarios.kt"


def fixture_file(folder):
    # Reuse the private in-memory AlarmStore from the Alarm AAP tests, unchanged except
    # for its class name and clock dependency. Never edit the test or the source tree.
    fixture = ALARM / "src/test/kotlin/com/paos/alarm/agent/AlarmToolsFactoryTest.kt"
    _, marker, body = fixture.read_text(encoding="utf-8").partition("private inner class TestStore : AlarmStore {")
    if not marker or not body.rstrip().endswith("}"):
        raise ValueError("AlarmToolsFactoryTest.TestStore changed; review the preflight fixture")
    file = folder / "PreflightStore.kt"
    file.write_text("""package com.paos.phoneagent
import com.paos.alarm.agent.AlarmStore
import com.paos.alarm.data.*
import java.time.Clock
internal class PreflightStore(private val clock: Clock) : AlarmStore {
""" + body.rstrip()[:-1], encoding="utf-8")
    return file


def dependencies(home):
    versions = dict(re.findall(r'^(\w+) = "([^"]+)"', (ROOT / "gradle/libs.versions.toml").read_text(encoding="utf-8"), re.M))
    cache = home / "caches/modules-2/files-2.1"

    def jar(group, artifact, version="*"):
        files = sorted((cache / group / artifact).glob(f"{version}/*/{artifact}-*.jar"))
        if not files:
            raise FileNotFoundError(f"Missing {group}:{artifact}:{version} under {home}. Run the debug build first.")
        return files[-1]

    runtime = [
        jar("org.jetbrains.kotlin", "kotlin-stdlib", versions["kotlin"]),
        jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", versions["coroutines"]),
        jar("org.jetbrains.kotlinx", "kotlinx-serialization-core-jvm", versions["serialization"]),
        jar("org.jetbrains.kotlinx", "kotlinx-serialization-json-jvm", versions["serialization"]),
        jar("org.jetbrains", "annotations"),
    ]
    compiler = runtime + [
        jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", versions["kotlin"]),
        jar("org.jetbrains.kotlin", "kotlin-script-runtime", versions["kotlin"]),
        jar("org.jetbrains.kotlin", "kotlin-reflect", versions["kotlin"]),
        jar("org.jetbrains.intellij.deps", "trove4j"),
    ]
    return runtime, compiler


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gradle-home", type=Path, default=os.environ.get("GRADLE_USER_HOME", ROOT / ".dev-env/gradlehome"))
    parser.add_argument("--java", default=str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java")
    args = parser.parse_args()
    alarm_classes = ALARM / "build/tmp/kotlin-classes/debug"
    classes = [ANDROID / module / "build/classes/kotlin/main" for module in
               ("agent-core", "memory-core", "protocol-core")]
    classes += [alarm_classes, ANDROID / "agent-sdk/build/tmp/kotlin-classes/debug",
                ALARM / "build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"]
    if any(not item.is_dir() for item in classes):
        parser.error("Build :android:apps:alarm:assembleDebug and :android:phone-agent:assembleDebug first.")
    runtime, compiler = dependencies(args.gradle_home)
    classpath = os.pathsep.join(map(str, classes + runtime))
    launcher = [args.java, "-Dfile.encoding=UTF-8", "-cp"]
    with tempfile.TemporaryDirectory() as workspace:
        output = Path(workspace) / "probe.jar"
        subprocess.run(launcher + [os.pathsep.join(map(str, compiler)), "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                       "-no-stdlib", "-no-reflect", "-jvm-target", "17", f"-Xfriend-paths={alarm_classes}",
                       "-cp", classpath, "-d", output, CASES, DRIVER, fixture_file(Path(workspace))], check=True)
        subprocess.run(launcher + [classpath + os.pathsep + str(output), "com.paos.phoneagent.AlarmBenchmarkPreflightKt"], check=True)


if __name__ == "__main__":
    main()
