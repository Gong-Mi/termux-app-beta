#!/usr/bin/env python3
"""Build and run the real-ART Termux parser-worker race probe.

Writes only under --out (default: an exclusive directory below
~/.hermes/cache/scratch/termux-art-races).  Never modifies production sources:
the negative control is applied to an isolated copy and the original file hash
is verified before and after.

The probe grades named contracts; a failing contract is a recorded finding, not
an infrastructure error.  This runner therefore separates:
  * build/runtime failure (no usable evidence), from
  * a semantic contract rejection (RESULT <name> FAIL with observations).
"""
import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PROBE_ROOT = Path(__file__).resolve().parent
EXPECTED_REF = "0b5e92864888b5c960b013d6a72bf48b7353d157"
EMULATOR_SRC = ROOT / "terminal-emulator/src/main/java"
VIEW_SRC = ROOT / "terminal-view/src/main/java/com/termux/view"
PROBE_SRC = PROBE_ROOT / "src"
PARSER_WORKER = EMULATOR_SRC / "com/termux/terminal/TerminalParserWorker.java"

VIEW_FILES = ("TerminalRenderMailbox.java", "RenderFrameMetrics.java", "TerminalRenderSessionGate.java")
BOOT_JARS = [
    "/apex/com.android.art/javalib/core-oj.jar",
    "/apex/com.android.art/javalib/core-libart.jar",
    "/apex/com.android.art/javalib/okhttp.jar",
    "/apex/com.android.art/javalib/bouncycastle.jar",
    "/apex/com.android.art/javalib/apache-xml.jar",
    "/apex/com.android.i18n/javalib/core-icu4j.jar",
    "/system/framework/framework.jar",
    "/system/framework/framework-graphics.jar",
    "/system/framework/ext.jar",
]
DALVIKM = "/apex/com.android.art/bin/dalvikvm64"
D8_JAR = Path(os.path.expanduser("~/android-sdk/build-tools/35.0.0/lib/d8.jar"))
ANDROID_JAR = Path(os.path.expanduser("~/android-sdk/platforms/android-36/android.jar"))
ANNOTATION_JAR = Path(os.path.expanduser(
    "~/.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation/1.3.0/"
    "21f49f5f9b85fc49de712539f79123119740595/annotation-1.3.0.jar"))

CASES = [
    ("append-coalesce-last-bytes",
     "Last PTY chunk arrives while the first 32 KiB append is publishing; the "
     "collapsed requestAppend must be recovered by processAppend's finally re-check."),
    ("finish-backpressured-final-frame",
     "FINISH must force a terminal snapshot while a latest-only sink still holds an "
     "unconsumed frame, drain accepted bytes and deliver one completion callback."),
    ("stop-duplicate-join",
     "Concurrent duplicate stop() must enqueue one sentinel, be observed once and "
     "actually join the worker; no lost wake-up."),
    ("viewport-merge-resize-clamp",
     "Concurrent viewport requests collapse to one command with the latest pending "
     "row; the row is clamped against the transcript both on apply and on publish."),
    ("sink-swap-generation-handoff",
     "A frame captured on the old sink route after a view swap must be rejected by "
     "the real generation gate; re-attach resumes on the next trigger command."),
    ("paste-backpressure-head-of-line",
     "Paste on the worker holding the emulator monitor fills the real 4 KiB outbound "
     "queue; getter and FINISH wait until the queue is closed."),
    ("paste-writer-exit-without-close",
     "The outbound writer can exit on IOException without closing the session queue; "
     "FINISH must still complete. Contract is expected to be violated here."),
    ("queue-close-single-notify-two-producers",
     "ByteQueue.close() must release every producer blocked on a full queue; "
     "a single notify() strands the others. Contract is expected to be violated."),
    ("reader-worker-writer-three-way-wedge",
     "After writer loss the wedged worker leaves the inbound queue full; the "
     "production-shaped reader blocks in queue.write, the reader-timeout path cannot "
     "unblock it, and FINISH starves. Contract is expected to be violated."),
    ("stop-before-finish-drops-finish",
     "requestFinish after stop() must still complete cleanup/callback; the admission "
     "gate drops it silently. Contract is expected to be violated."),
    ("finish-then-stop-clean-exit",
     "FINISH before stop() completes once; the late stop sentinel is inert."),
    ("client-handoff-post-handoff-delivery",
     "After worker.setClient swaps the client, post-handoff text/finish events reach "
     "only the new client; the old client receives nothing."),
    ("republish-carries-dirty-after-consume",
     "When the mailbox slot was occupied during an append, onFrameConsumed must "
     "trigger a republish whose frame carries the skipped content."),
]
MUTATION_OLD = """            // A concurrent requestAppend() may have been collapsed while we were processing.
            // If input still remains, ensure another append is scheduled.
            if (!mStopped && !mStopRequested.get() && mInputQueue.hasData()) {
                scheduleAppendIfNeeded();
            }"""
MUTATION_NEW = """            // NEGATIVE CONTROL: the finally-block re-check was removed.
            // A requestAppend() collapsed while mAppendScheduled was still true is lost."""

MUTATION2_OLD = """    public synchronized void close() {
        mOpen = false;
        notify();
    }"""
MUTATION2_NEW = """    public synchronized void close() {
        mOpen = false;
        notifyAll();
    }"""

# Each control is applied to an isolated copy of the frozen sources; production
# files are never touched.  expect=FAIL means the mutation must break the named
# case (the probed code is load-bearing); expect=PASS means the mutation is the
# candidate fix for the finding and must flip the named case (mechanism proof).
NEGATIVE_CONTROLS = [
    {
        "name": "append-finally-recheck-removed",
        "file": "com/termux/terminal/TerminalParserWorker.java",
        "old": MUTATION_OLD, "new": MUTATION_NEW,
        "case": "append-coalesce-last-bytes", "expect": "FAIL",
    },
    {
        "name": "queue-close-notify-to-notifyall",
        "file": "com/termux/terminal/ByteQueue.java",
        "old": MUTATION2_OLD, "new": MUTATION2_NEW,
        "case": "queue-close-single-notify-two-producers", "expect": "PASS",
    },
]


def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def run(argv, cwd, env, stdout_path, stderr_path, timeout):
    started = time.monotonic()
    with open(stdout_path, "wb") as out, open(stderr_path, "wb") as err:
        proc = subprocess.Popen([str(x) for x in argv], cwd=str(cwd), env=env,
                                stdin=subprocess.DEVNULL, stdout=out, stderr=err)
        try:
            rc = proc.wait(timeout=timeout)
            timed_out = False
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            rc = -999
            timed_out = True
    return {"argv": [str(x) for x in argv], "rc": rc, "timed_out": timed_out,
            "seconds": round(time.monotonic() - started, 3),
            "stdout": str(stdout_path), "stderr": str(stderr_path)}


def sources():
    files = sorted(EMULATOR_SRC.rglob("*.java"))
    files += [VIEW_SRC / name for name in VIEW_FILES]
    files += sorted(PROBE_SRC.rglob("*.java"))
    return files


def expand(paths):
    out = []
    for path in paths:
        path = Path(path)
        if path.is_dir():
            out += sorted(path.rglob("*.java"))
        elif path.is_file():
            out.append(path)
        else:
            raise SystemExit("missing source path: " + str(path))
    return out


def build(work, label, source_paths, driver_root):
    build_dir = work / label
    classes = build_dir / "classes"
    dex = build_dir / "dex"
    classes.mkdir(parents=True, exist_ok=True)
    dex.mkdir(parents=True, exist_ok=True)
    inputs = expand(source_paths)
    if driver_root is not None:
        inputs += expand([driver_root])
    javac = run(["javac", "--release", "8", "-encoding", "UTF-8",
                 "-cp", "%s:%s" % (ANDROID_JAR, ANNOTATION_JAR),
                 "-d", str(classes)] + inputs,
                build_dir, os.environ.copy(), build_dir / "javac.stdout", build_dir / "javac.stderr", 300)
    if javac["rc"] != 0:
        return {"ok": False, "stage": "javac", "javac": javac, "dex": None, "sources": inputs}
    class_files = sorted(classes.rglob("*.class"))
    d8 = run(["java", "-cp", str(D8_JAR), "com.android.tools.r8.D8", "--min-api", "26",
              "--lib", str(ANDROID_JAR), "--classpath", str(ANNOTATION_JAR),
              "--output", str(dex)] + class_files,
             build_dir, os.environ.copy(), build_dir / "d8.stdout", build_dir / "d8.stderr", 300)
    dex_file = dex / "classes.dex"
    if d8["rc"] != 0 or not dex_file.is_file():
        return {"ok": False, "stage": "d8", "javac": javac, "dex": d8, "sources": inputs}
    dex_file.chmod(0o444)
    return {"ok": True, "stage": "built", "javac": javac, "dex": d8,
            "dex_file": str(dex_file), "dex_sha256": sha_file(dex_file),
            "sources": [str(p) for p in inputs],
            "source_hashes": {str(p): sha_file(p) for p in inputs}}


def art_env(run_dir):
    data = run_dir / "android-data"
    (data / "dalvik-cache").mkdir(parents=True, exist_ok=True)
    tmp = run_dir / "tmp"
    tmp.mkdir(parents=True, exist_ok=True)
    env = dict(os.environ)
    for key in ("LD_PRELOAD", "LD_LIBRARY_PATH", "CLASSPATH", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH"):
        env.pop(key, None)
    # Only these two are redirected; adding ANDROID_ROOT/ART_ROOT/etc. aborts this
    # dalvikvm64 on this device (rc=-6, empty stderr).
    env["ANDROID_DATA"] = str(data)
    env["TMPDIR"] = str(tmp)
    return env, data, tmp


def art_run(work, label, build_result, case, timeout):
    run_dir = work / label / "run"
    run_dir.mkdir(parents=True, exist_ok=True)
    env, data, tmp = art_env(run_dir)
    argv = [DALVIKM, "-Xallowinmemorycompilation",
            "-Xbootclasspath:" + ":".join(BOOT_JARS),
            "-Xusejit:false", "-Xnoimage-dex2oat",
            "-Djava.io.tmpdir=" + str(tmp), "-cp", build_result["dex_file"],
            "com.termux.terminal.ArtRaceProbe", case]
    rec = run(argv, run_dir, env, run_dir / "stdout.log", run_dir / "stderr.log", timeout)
    text = (run_dir / "stdout.log").read_text("utf-8", "replace")
    rec["parsed"] = parse(text)
    rec["android_data"] = str(data)
    rec["runtime_line"] = next((line for line in text.splitlines() if line.startswith("RUNTIME ")), None)
    return rec


def parse(text):
    observations = {}
    results = []
    cases = []
    summary = None
    runtime = None
    for line in text.splitlines():
        if line.startswith("RUNTIME "):
            runtime = line
        elif line.startswith("CASE "):
            parts = line.split()
            if len(parts) >= 2:
                cases.append(parts[1])
        elif line.startswith("OBS "):
            rest = line[4:]
            if " " in rest and "=" in rest:
                case, rest = rest.split(" ", 1)
                key, value = rest.split("=", 1)
                observations.setdefault(case, {})[key] = value
        elif line.startswith("RESULT "):
            parts = line.split(" ", 3)
            if len(parts) >= 3:
                results.append({"case": parts[1], "verdict": parts[2],
                                "note": parts[3] if len(parts) > 3 else ""})
        elif line.startswith("SUMMARY "):
            summary = line
    return {"runtime": runtime, "cases": cases, "observations": observations,
            "results": results, "summary": summary}


def semantic_outcome(parsed, rc, expected_cases=None):
    """Require a complete named result set and matching raw runner completion."""
    results = parsed.get("results", [])
    names = [r.get("case") for r in results]
    if not names or len(set(names)) != len(names) or parsed.get("cases") != names:
        return False
    if expected_cases is not None and names != expected_cases:
        return False
    if not parsed.get("runtime") or "vm.name=Dalvik " not in parsed["runtime"]:
        return False
    if any(r.get("verdict") not in ("PASS", "FAIL") for r in results):
        return False
    match = re.fullmatch(r"SUMMARY total=(\d+) pass=(\d+) fail=(\d+)", parsed.get("summary") or "")
    if not match:
        return False
    passed = sum(r["verdict"] == "PASS" for r in results)
    failed = len(results)-passed
    return tuple(map(int, match.groups())) == (len(results), passed, failed) and rc == (1 if failed else 0)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", type=Path, default=None)
    ap.add_argument("--case", default="all", choices=["all"] + [name for name, _ in CASES])
    ap.add_argument("--timeout", type=int, default=180)
    ap.add_argument("--skip-negative-control", action="store_true")
    ap.add_argument("--keep-classes", action="store_true", help="keep javac class trees")
    ap.add_argument("--build-only", action="store_true", help="freeze and build; do not execute ART")
    args = ap.parse_args()

    if not DALVIKM or not Path(DALVIKM).is_file():
        sys.exit("missing dalvikvm64: " + DALVIKM)
    for tool in (D8_JAR, ANDROID_JAR, ANNOTATION_JAR):
        if not tool.is_file():
            sys.exit("missing tool: " + str(tool))
    for jar in BOOT_JARS:
        if not Path(jar).is_file():
            sys.exit("missing boot classpath member: " + jar)

    if args.out is None:
        stamp = time.strftime("%Y%m%d-%H%M%S")
        base = Path.home() / ".hermes/cache/scratch/termux-art-races"
        base.mkdir(parents=True, exist_ok=True)
        out = base / ("run-%s" % stamp)
    else:
        out = args.out.expanduser().absolute()
    out.mkdir(parents=True, exist_ok=False)

    production_before = sha_file(PARSER_WORKER)
    report = {
        "status": "STARTED",
        "created": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "uid": os.getuid(),
        "source_ref_expected": EXPECTED_REF,
        "source_ref_actual": subprocess.run(["git", "-C", str(ROOT), "rev-parse", "HEAD"],
                                            capture_output=True, text=True).stdout.strip(),
        "production_parser_worker_sha256_before": production_before,
        "contracts": [{"name": n, "claim": c} for n, c in CASES],
        "build": None,
        "run": None,
        "negative_controls": None,
    }

    # Freeze real git blobs, not mutable working-tree source paths.
    frozen = out / "source-snapshot"
    paths = subprocess.run(["git", "-C", str(ROOT), "ls-tree", "-r", "--name-only", EXPECTED_REF,
                            "terminal-emulator/src/main/java"], check=True, capture_output=True, text=True).stdout.splitlines()
    paths = [p for p in paths if p.endswith(".java")]
    paths += ["terminal-view/src/main/java/com/termux/view/" + name for name in VIEW_FILES]
    for relative in paths:
        data = subprocess.run(["git", "-C", str(ROOT), "show", EXPECTED_REF + ":" + relative],
                              check=True, capture_output=True).stdout
        dest = frozen / relative
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
    driver = out / "driver-snapshot"
    shutil.copytree(PROBE_SRC, driver)
    frozen_emulator = frozen / "terminal-emulator/src/main/java"
    frozen_view = frozen / "terminal-view/src/main/java/com/termux/view"
    base_paths = [frozen_emulator] + [frozen_view / name for name in VIEW_FILES]
    report["frozen_source_ref"] = EXPECTED_REF
    report["frozen_source_sha256"] = {p: sha_file(frozen / p) for p in paths}
    build_result = build(out / "build", "base", base_paths, driver)
    report["build"] = {k: v for k, v in build_result.items() if k != "source_hashes"}
    report["source_hashes"] = build_result.get("source_hashes", {})
    if not build_result["ok"]:
        report["status"] = "BUILD_FAILED"
        (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
        print("BUILD_FAILED stage=" + build_result["stage"])
        sys.exit(2)

    if args.build_only:
        report["status"] = "BUILT_ART_NOT_RUN"
        report["production_parser_worker_sha256_after"] = sha_file(PARSER_WORKER)
        report["production_untouched"] = production_before == report["production_parser_worker_sha256_after"]
        (out / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        print("OUT=" + str(out))
        print("DEX=" + build_result["dex_file"])
        print("STATUS=BUILT_ART_NOT_RUN")
        return

    run_rec = art_run(out, "base", build_result, args.case, args.timeout)
    report["run"] = run_rec
    report["status"] = ("SEMANTIC_FAIL_PRESENT"
                        if any(r["verdict"] == "FAIL" for r in run_rec["parsed"]["results"])
                        else "ALL_PASS") if semantic_outcome(run_rec["parsed"], run_rec["rc"],
                            [n for n, _ in CASES] if args.case == "all" else [args.case]) else "RUNTIME_FAILED"

    if not args.skip_negative_control and args.case == "all":
        controls = []
        for control in NEGATIVE_CONTROLS:
            neg = out / ("negative-control-" + control["name"])
            nsrc = neg / "src"
            shutil.copytree(frozen_emulator, nsrc / "terminal-emulator")
            target = nsrc / "terminal-emulator" / control["file"]
            text = target.read_text("utf-8")
            entry = {"name": control["name"], "mutation": control["new"].split("\n")[0],
                     "mutated_file": str(target), "case": control["case"],
                     "expected_verdict": control["expect"]}
            if control["old"] not in text:
                entry.update({"ok": False, "reason": "mutation anchor not found"})
                controls.append(entry)
                continue
            target.write_text(text.replace(control["old"], control["new"], 1), "utf-8")
            label = "neg-" + control["name"]
            nb = build(out / "build", label,
                       [nsrc / "terminal-emulator"] + [frozen_view / name for name in VIEW_FILES], driver)
            nrec = None
            if nb["ok"]:
                nrec = art_run(out, label, nb, control["case"], args.timeout)
            semantic = semantic_outcome(nrec["parsed"], nrec["rc"], [control["case"]]) if nrec else False
            neg_result = (nrec["parsed"]["results"][0] if nrec and nrec["parsed"]["results"] else None)
            base_verdict = next((r["verdict"] for r in run_rec["parsed"]["results"]
                                 if r["case"] == control["case"]), None)
            verdict = neg_result["verdict"] if neg_result else None
            flipped = verdict == control["expect"] and verdict != base_verdict
            entry.update({
                "base_verdict": base_verdict,
                "compile_ok": nb["ok"],
                "runtime_started": bool(nrec and nrec["runtime_line"]),
                "run_rc": nrec["rc"] if nrec else None,
                "verdict": neg_result,
                "observations": nrec["parsed"]["observations"].get(control["case"], {}) if nrec else {},
                "run": nrec,
                "build": {k: v for k, v in nb.items() if k != "source_hashes"} if nb["ok"] else nb,
                "semantic_rejection": bool(semantic and verdict == "FAIL"),
                "ok": bool(semantic and flipped),
            })
            controls.append(entry)
        report["negative_controls"] = controls
        if not args.keep_classes:
            for control in NEGATIVE_CONTROLS:
                shutil.rmtree(out / "build" / ("neg-" + control["name"]) / "classes", ignore_errors=True)

    if report["negative_controls"] is not None and not all(c.get("ok") for c in report["negative_controls"]):
        report["status"] = "NEGATIVE_CONTROL_FAILED"
    production_after = sha_file(PARSER_WORKER)
    report["production_parser_worker_sha256_after"] = production_after
    report["production_untouched"] = production_before == production_after
    if not args.keep_classes:
        shutil.rmtree(out / "build/base/classes", ignore_errors=True)
    (out / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")

    response = run_rec["parsed"]
    print("OUT=" + str(out))
    print("STATUS=" + report["status"] + " rc=" + str(run_rec["rc"]))
    for item in response["results"]:
        print("CONTRACT " + item["case"] + " " + item["verdict"])
    print("SUMMARY " + str(response["summary"]))
    if report["negative_controls"] is not None:
        for nc in report["negative_controls"]:
            print("NEGATIVE_CONTROL name=%s ok=%s base=%s verdict=%s"
                  % (nc.get("name"), nc.get("ok"), nc.get("base_verdict"),
                     (nc.get("verdict") or {}).get("verdict")))
    print("REPORT=" + str(out / "report.json"))
    sys.exit(0 if report["status"] in ("ALL_PASS", "SEMANTIC_FAIL_PRESENT") else 1)


if __name__ == "__main__":
    main()
