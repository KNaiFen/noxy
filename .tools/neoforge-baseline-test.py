"""Run the local NeoForge pack copy with Python 3 and pywin32."""

import argparse
import json
import os
from pathlib import Path
import re
from shutil import copy2
import subprocess
from string import Template
import time
from tempfile import TemporaryDirectory
from zipfile import ZipFile

import win32api
import win32con
import win32job


ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / ".run/neoforge-1.21.1-baseline"
GAME = BASE / "game"
VERSION = BASE / "version/HI_NeoJournarutics_1.8_Modify.json"
ASSETS = Path("E:/Downloads/MC/HI_NeoJournarutics_1.8_Modify/.minecraft/assets")
JAVA = Path("C:/Program Files/Java/jdk-21/bin/java.exe")
WORLD = "noxy_baseline_test"
SHADERS = {
    "off": "",
    "photon-voxy": "低配photon-voxy-support.zip",
    "bsl": "BSL_v10.1.3 + Clrwl_1.0.5.zip",
}


def allowed(entry, features):
    permitted = "rules" not in entry
    for rule in entry.get("rules", []):
        os_rule = rule.get("os", {})
        if os_rule and any({"name": "windows", "arch": "x86_64"}.get(k) != v
                           for k, v in os_rule.items()):
            continue
        if all(features.get(k, False) == v for k, v in rule.get("features", {}).items()):
            permitted = rule["action"] == "allow"
    return permitted


def command(args):
    version = json.loads(VERSION.read_text(encoding="utf-8"))
    features = {
        "has_custom_resolution": True,
        "is_quick_play_singleplayer": (GAME / "saves" / WORLD / "level.dat").is_file(),
    }
    libraries = BASE / "libraries"
    classpath = [libraries / lib["downloads"]["artifact"]["path"]
                 for lib in version["libraries"] if allowed(lib, features)]
    classpath.append(VERSION.with_suffix(".jar"))
    classpath = list(dict.fromkeys(classpath))
    missing = [str(p) for p in classpath if not p.is_file()]
    if missing:
        raise FileNotFoundError("Missing baseline libraries:\n" + "\n".join(missing))
    variables = {
        "library_directory": libraries.as_posix(),
        "natives_directory": (BASE / "natives").as_posix(),
        "classpath": os.pathsep.join(p.as_posix() for p in classpath),
        "classpath_separator": os.pathsep,
        "launcher_name": "noxy-baseline",
        "launcher_version": "1",
        "auth_player_name": "NoxyBaseline",
        "auth_uuid": "cda21808-0678-30ac-8fc8-1149d07edc3e",
        "auth_access_token": "0",
        "clientid": "",
        "auth_xuid": "",
        "user_type": "legacy",
        "version_name": version["id"],
        "version_type": version["type"],
        "game_directory": GAME.as_posix(),
        "assets_root": ASSETS.as_posix(),
        "assets_index_name": version["assetIndex"]["id"],
        "resolution_width": args.width,
        "resolution_height": args.height,
        "quickPlaySingleplayer": WORLD,
    }

    def expand(kind):
        for entry in version["arguments"][kind]:
            if isinstance(entry, str):
                entry = [entry]
            elif allowed(entry, features):
                entry = entry["value"]
                if isinstance(entry, str):
                    entry = [entry]
            else:
                continue
            for value in entry:
                yield Template(value).substitute(variables)

    jvm = [str(JAVA), "-Xms2G", "-Xmx12G", "-Dfile.encoding=UTF-8"]
    if not args.launch_only:
        jvm += ["-Dnoxy.baselineHarness=true", f"-Dnoxy.baselineOutput={args.out.resolve()}",
                f"-Dnoxy.baselineQuickPlay={str(features['is_quick_play_singleplayer']).lower()}"]
    return [*jvm, *expand("jvm"), version["mainClass"], *expand("game")], classpath


def compile_harness(path, classpath, noxy_jar):
    source = ROOT / ".tools/baseline-harness"
    named = next((ROOT / "versions/1.21.1-neoforge/build/moddev/artifacts").glob("neoforge-*-merged.jar"))
    mods = GAME / "mods"
    with TemporaryDirectory(prefix="harness-", dir=BASE) as classes:
        work = Path(classes)
        sodium = work / "sodium.jar"
        with ZipFile(next(mods.glob("*sodium-neoforge-0.8.13*.jar"))) as distribution:
            sodium.write_bytes(distribution.read(next(
                name for name in distribution.namelist() if name.endswith("-mod.jar"))))
        dependencies = [named, noxy_jar, sodium, next(mods.glob("iris-neoforge-1.8.14*.jar")), *classpath]
        output_classes = work / "classes"
        subprocess.run([JAVA.with_name("javac.exe"), "--release", "21", "-encoding", "UTF-8",
                        "-proc:none", "-cp", os.pathsep.join(map(str, dependencies)),
                        "-d", output_classes, source / "BaselineHarness.java"], check=True)
        subprocess.run([JAVA.with_name("jar.exe"), "--create", "--file", path, "-C", output_classes, ".",
                        "-C", source, "META-INF"], check=True)


def update_lines(path, separator, values):
    lines = path.read_text(encoding="utf-8").splitlines()
    values = dict(values)
    for i, line in enumerate(lines):
        key, _, _ = line.partition(separator)
        if key in values:
            lines[i] = key + separator + values.pop(key)
    lines.extend(key + separator + value for key, value in values.items())
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def run(java_command, output, timeout):
    job = win32job.CreateJobObject(None, "")
    limits = win32job.QueryInformationJobObject(job, win32job.JobObjectExtendedLimitInformation)
    limits["BasicLimitInformation"]["LimitFlags"] |= win32job.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
    win32job.SetInformationJobObject(job, win32job.JobObjectExtendedLimitInformation, limits)
    with (output / "console.log").open("wb") as log:
        process = subprocess.Popen(java_command, cwd=GAME, stdout=log, stderr=subprocess.STDOUT)
        attached = False
        timed_out = False
        try:
            handle = win32api.OpenProcess(win32con.PROCESS_SET_QUOTA | win32con.PROCESS_TERMINATE,
                                          False, process.pid)
            try:
                win32job.AssignProcessToJobObject(job, handle)
                attached = True
            finally:
                handle.Close()
            print(f"Java PID: {process.pid}", flush=True)
            process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
        finally:
            if attached:
                accounting = win32job.JobObjectBasicAccountingInformation
                remaining = win32job.QueryInformationJobObject(job, accounting)["ActiveProcesses"]
                if remaining:
                    win32job.TerminateJobObject(job, 124)
                process.wait(timeout=10)
                deadline = time.monotonic() + 10
                while remaining and time.monotonic() < deadline:
                    remaining = win32job.QueryInformationJobObject(job, accounting)["ActiveProcesses"]
                    if remaining:
                        time.sleep(0.1)
            else:
                process.kill()
                process.wait()
            job.Close()
    result = {"pid": process.pid, "exitCode": process.returncode, "timedOut": timed_out,
              "remainingProcesses": remaining}
    (output / "process.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(result, flush=True)
    return 124 if timed_out or remaining else process.returncode


def record_errors(output):
    lines = (output / "console.log").read_text(encoding="utf-8", errors="replace").splitlines()
    errors = {
        "openGl": re.compile(r"GL[_ ]INVALID|OpenGL debug message.*type\s*[=:]\s*ERROR|(?:OpenGL|GL) error:", re.I),
        "uncaught": re.compile(r'Exception in thread|uncaught exception|ReportedException|EXCEPTION_ACCESS_VIOLATION', re.I),
        "mixinFailures": re.compile(r"Mixin apply.*failed|MixinTransformerError|InvalidInjectionException|InjectionError", re.I),
        "noxy": re.compile(r"\b(?:ERROR|FATAL)\b.*(?:\[Noxy[\]/]|\[Voxy[\]/])", re.I),
    }
    telemetry_path = output / "telemetry.json"
    telemetry = json.loads(telemetry_path.read_text(encoding="utf-8")) if telemetry_path.exists() else {}
    telemetry["logErrorCounts"] = {key: sum(bool(regex.search(line)) for line in lines)
                                  for key, regex in errors.items()}
    telemetry.update(json.loads((output / "process.json").read_text(encoding="utf-8")))
    telemetry_path.write_text(json.dumps(telemetry, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    return telemetry


def validate(args, result):
    expected = {"worldDisconnected": True, "irisEnabled": args.shader != "off",
                "superResolutionLoaded": args.sr}
    if args.shader != "off":
        expected["shaderPack"] = SHADERS[args.shader]
    screenshots = ["world.png"]
    if not args.without_noxy:
        expected.update(voxyAvailable=True, instanceCreated=True, renderSystemCreated=True, configPages=4,
                        fullDepthSetting=args.full_depth, rendererReleased=True, instanceReleased=True)
        if args.shader == "off":
            expected["pipelineClass"] = "NormalRenderPipeline"
        elif args.shader == "photon-voxy":
            expected["pipelineClass"] = "IrisVoxyRenderPipeline"
        screenshots.extend(f"config-{i}.png" for i in range(1, 5))
    for key, value in expected.items():
        if result.get(key) != value:
            raise RuntimeError(f"{key}: expected {value!r}, observed {result.get(key)!r}")
    if result.get("clientChunks", 0) <= 0:
        raise RuntimeError("No client chunks loaded")
    for name in screenshots:
        if not (args.out / name).is_file():
            raise FileNotFoundError(args.out / name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--shader", choices=SHADERS, default="off")
    parser.add_argument("--without-noxy", action="store_true", help="run the pure pack control")
    parser.add_argument("--launch-only", action="store_true", help="start without the test mod")
    parser.add_argument("--sr", action="store_true")
    parser.add_argument("--full-depth", action="store_true")
    parser.add_argument("--width", type=int, default=1280)
    parser.add_argument("--height", type=int, default=720)
    parser.add_argument("--timeout", type=int, default=420)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=False)
    java_command, classpath = command(args)

    mods = GAME / "mods"
    quarantine = BASE / "duplicates"
    quarantine.mkdir(exist_ok=True)
    for old, new in [("architectury-13.0.11-neoforge.jar", "architectury-13.0.12-neoforge.jar"),
                     ("geckolib-neoforge-1.21.1-4.9.3.jar", "geckolib-neoforge-1.21.1-4.9.5.jar")]:
        if (mods / old).is_file() and (mods / new).is_file():
            (mods / old).replace(quarantine / old)
    for stale in mods.glob("noxy-*1.21.1-neoforge-windows.jar"):
        stale.unlink()
    built = max((ROOT / "versions/1.21.1-neoforge/build/libs").glob(
        "noxy-*1.21.1-neoforge-windows.jar"), key=lambda path: path.stat().st_mtime)
    if not args.without_noxy:
        copy2(built, mods)
    iris = GAME / "config/iris.properties"
    options = GAME / "options.txt"
    render = GAME / "config/noxy-render.json"
    original_render = render.read_bytes() if render.is_file() else None
    config = json.loads(original_render) if original_render is not None else {}
    sr = mods / "superresolution-1.21.1-neoforge.jar"
    harness = mods / "noxy-baseline-harness.jar"
    for temp_mod in (sr, harness):
        if temp_mod.exists():
            raise FileExistsError(temp_mod)
    original_iris = iris.read_bytes()
    original_options = options.read_bytes()
    fml = GAME / "config/fml.toml"
    original_fml = fml.read_bytes() if args.sr else None
    try:
        shader = SHADERS[args.shader]
        if shader and not (GAME / "shaderpacks" / shader).is_file():
            raise FileNotFoundError(shader)
        # Iris uses Java Properties (ISO-8859-1 escapes for non-ASCII pack names).
        shader = "".join(c if ord(c) < 128 else f"\\u{ord(c):04x}" for c in shader)
        update_lines(iris, "=", {"enableShaders": str(bool(shader)).lower(), "shaderPack": shader})
        update_lines(options, ":", {"fullscreen": "false", "pauseOnLostFocus": "false",
                                    "overrideWidth": "0", "overrideHeight": "0"})
        config["features.fullDistanceDepth"] = args.full_depth
        render.write_text(json.dumps(config, indent=2) + "\n", encoding="utf-8")
        if not args.launch_only:
            compile_harness(harness, classpath, built)
        if args.sr:
            # SR needs to create the first OpenGL context itself; otherwise it prompts for a restart.
            update_lines(fml, " = ", {"earlyWindowControl": "false"})
            copy2(ROOT.parent / ".upstream/superresolution-api" / sr.name, sr)
        result = run(java_command, args.out, args.timeout)
        telemetry = record_errors(args.out)
        if result == 0 and not args.launch_only:
            validate(args, telemetry)
        return result
    finally:
        iris.write_bytes(original_iris)
        options.write_bytes(original_options)
        if original_render is None:
            render.unlink(missing_ok=True)
        else:
            render.write_bytes(original_render)
        if args.sr:
            sr.unlink(missing_ok=True)
            fml.write_bytes(original_fml)
        harness.unlink(missing_ok=True)


if __name__ == "__main__":
    raise SystemExit(main())
