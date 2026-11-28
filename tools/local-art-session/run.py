#!/usr/bin/env python3
"""Real-ART contracts for TerminalSession frame-sink routes and client handoff.

Builds the frozen terminal-emulator tree at REV (git archive, never the hot work
tree), adds com.termux.terminal.SessionContractProbe, dexes with D8, and runs it
under /system/bin/app_process64 with a real main Looper. A harness-only
libtermux.so shim provides the four JNI symbols so cleanupResources() can run
without creating a PTY (see jni/termux_stub.c). No production Java class is
replaced in the baseline DEX; mutants are isolated copies in build/.
"""
import argparse, hashlib, io, json, os, shutil, subprocess, sys, tarfile, time
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = Path(__file__).resolve().parents[2]
REV = "4e29b7f90c5405dca05afa4212e81396d93ba610"
PR90 = "500accd38b6fdc12d6d014d32d214b677b0eb64d"
BASELINE = "0b5e92864888b5c960b013d6a72bf48b7353d157"
APP = Path("/system/bin/app_process64")
SDK = Path.home() / "android-sdk"
ANDROID_JAR = SDK / "platforms" / "android-36" / "android.jar"
D8 = SDK / "build-tools" / "35.0.0" / "lib" / "d8.jar"
MAIN = "com.termux.terminal.SessionContractProbe"
CASES = [
    "session-terminaloutput-bypasses-main-wrapper",
    "detach-reattach-frame-handoff",
    "client-handoff-queued-text-vs-finish",
]
EXPECT_BASE = {
    "session-terminaloutput-bypasses-main-wrapper": "FAIL",
    "detach-reattach-frame-handoff": "PASS",
    "client-handoff-queued-text-vs-finish": "PASS",
}

def sha(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for c in iter(lambda: f.read(1 << 20), b""):
            h.update(c)
    return h.hexdigest()

def log_cmd(path, argv, rc, out, err, secs):
    Path(path).write_text("$ %s\nrc=%d\nseconds=%.3f\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                          % (" ".join(str(a) for a in argv), rc, secs, out, err))

def sh(argv, log, timeout=900):
    t = time.time()
    p = subprocess.run([str(a) for a in argv], stdin=subprocess.DEVNULL,
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                       timeout=timeout, check=False)
    out = p.stdout.decode("utf-8", "replace"); err = p.stderr.decode("utf-8", "replace")
    log_cmd(log, argv, p.returncode, out, err, time.time() - t)
    if p.returncode != 0:
        raise RuntimeError("command failed rc=%d: %s\n%s" % (p.returncode, argv, err[-1200:]))
    return out, err

def freeze(dst):
    p = subprocess.run(["git", "-C", str(REPO), "archive", REV,
                        "terminal-emulator/src/main/java"],
                       stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    dst.mkdir(parents=True, exist_ok=True)
    with tarfile.open(fileobj=io.BytesIO(p.stdout)) as tf:
        tf.extractall(dst)
    root = dst / "terminal-emulator/src/main/java"
    for f in root.rglob("*.java"):
        os.chmod(f, 0o444)
    return root

def javac(srcs, classes, log):
    javac_bin = shutil.which("javac")
    if not javac_bin: raise RuntimeError("javac not found")
    cp = str(ANDROID_JAR)
    ann = Path.home() / ".gradle/caches/modules-2/files-2.1/androidx.annotation/annotation/1.3.0"
    if ann.is_dir():
        jars = list(ann.rglob("*.jar"))
        if jars: cp += os.pathsep + str(jars[0])
    classes.mkdir(parents=True, exist_ok=True)
    argv = ["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
            "-cp", cp, "-d", classes] + [str(s) for s in srcs]
    sh(argv, log, timeout=600)

def dex(classes, outdir, log):
    outdir.mkdir(parents=True, exist_ok=True)
    argv = ["java", "-cp", D8, "com.android.tools.r8.D8", "--min-api", "26",
            "--lib", ANDROID_JAR, "--output", outdir] + sorted(str(p) for p in classes.rglob("*.class"))
    sh(argv, log, timeout=600)
    d = outdir / "classes.dex"
    if not d.exists(): raise RuntimeError("D8 produced no classes.dex")
    os.chmod(d, 0o444)
    return d

def build_stub(build):
    jh = Path(os.path.realpath(shutil.which("javac"))).parents[1]
    lib = build / "lib"; lib.mkdir(parents=True, exist_ok=True)
    argv = ["clang", "-shared", "-fPIC", "-O2", "-I", jh / "include", "-I", jh / "include/linux",
            HERE / "jni/termux_stub.c", "-o", lib / "libtermux.so"]
    sh(argv, build / "logs" / "clang_stub.log", timeout=300)
    return lib

def run_case(name, d, lib, out, seq):
    run_dir = out / ("runtime-%02d-%s" % (seq, name))
    (run_dir / "android-data/dalvik-cache").mkdir(parents=True)
    (run_dir / "tmp").mkdir()
    env = dict(os.environ)
    for key in ("LD_PRELOAD", "LD_LIBRARY_PATH", "CLASSPATH"):
        env.pop(key, None)
    env.update(CLASSPATH=str(d), ANDROID_DATA=str(run_dir / "android-data"), TMPDIR=str(run_dir / "tmp"))
    argv = [str(APP), "-Djava.library.path=" + str(lib),
            "-Djava.io.tmpdir=" + str(run_dir / "tmp"), "/system/bin", MAIN, name]
    log = out / "logs" / ("%02d_%s.log" % (seq, name))
    log.parent.mkdir(parents=True, exist_ok=True)
    t = time.time()
    try:
        p = subprocess.run(argv, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                           stderr=subprocess.PIPE, timeout=60, check=False, env=env)
        rc = p.returncode
        so = p.stdout.decode("utf-8", "replace"); se = p.stderr.decode("utf-8", "replace")
        status = "ran"
    except subprocess.TimeoutExpired as e:
        rc = "TIMEOUT"
        so = (e.stdout or b"").decode("utf-8", "replace")
        se = (e.stderr or b"").decode("utf-8", "replace")
        status = "timeout"
    log.write_text("$ %s\nrc=%s\nseconds=%.3f\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                   % (" ".join(argv), rc, time.time() - t, so, se))
    verdict = None; runtime = None; obs = {}; case_rows = []; failure_rows = []
    for line in so.splitlines():
        parts = line.split("\t")
        if parts[0] == "CASE":
            kv = dict(x.split("=", 1) for x in parts[1:] if "=" in x)
            verdict = kv.get("verdict"); case_rows.append(kv)
        elif parts[0] == "FAILURE":
            failure_rows.append(line)
        elif parts[0] == "RUNTIME":
            runtime = line
        elif parts[0] == "OBS":
            kv = dict(x.split("=", 1) for x in parts[1:] if "=" in x)
            obs[kv.get("key")] = kv.get("value")
    valid = (runtime is not None and "vm=Dalvik" in runtime
             and len(case_rows) == 1 and case_rows[0].get("name") == name
             and verdict in ("PASS", "FAIL")
             and rc == (0 if verdict == "PASS" else 1)
             and case_rows[0].get("failures") == str(len(failure_rows))
             and bool([k for k in obs if k and k.startswith("check_")]))
    return {"case": name, "argv": argv, "rc": rc, "status": status, "protocol_valid": valid,
            "verdict": verdict, "runtime": runtime, "obs": obs,
            "stdout": so, "stderr": se, "log": str(log)}

def mutant_dex(build, base_classes, label, old, new):
    """Compile one isolated TerminalSession copy and dex the replacement class set."""
    src = build / ("mutant-%s-src" % label)
    cls = build / ("mutant-%s-classes" % label)
    shutil.copytree(base_classes, cls)
    target = src / "terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java"
    frozen = build / "input/terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java"
    text = frozen.read_text()
    patches = [(old, new)] if isinstance(old, str) else old
    for before, after in patches:
        if text.count(before) != 1:
            raise RuntimeError("mutation anchor count=%d for %s" % (text.count(before), label))
        text = text.replace(before, after)
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(text)
    (build / "logs" / ("mutation_%s.diff" % label)).write_text("\n".join("--- old\n+++ new\n-%s\n+%s" % p for p in patches))
    sh(["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
        "-cp", str(base_classes) + os.pathsep + str(ANDROID_JAR), "-d", cls, target],
       build / "logs" / ("javac_%s.log" % label))
    return dex(cls, build / ("mutant-%s-dex" % label), build / "logs" / ("d8_%s.log" % label))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=None)
    ap.add_argument("--skip-controls", action="store_true")
    args = ap.parse_args()
    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = Path(args.out) if args.out else HERE / "evidence" / ("run-" + stamp)
    if out.exists() and any(out.iterdir()): raise SystemExit("out dir must be new/empty: %s" % out)
    out.mkdir(parents=True, exist_ok=True)
    build = out / "build"; build.mkdir(parents=True, exist_ok=False)
    (build / "logs").mkdir()
    report = {"lab": "termux-session-contracts", "generated_utc": stamp, "rev": REV,
              "production_baseline": BASELINE, "pr90_compare": PR90,
              "app_process": str(APP), "android_jar": str(ANDROID_JAR), "d8": str(D8)}
    try:
        frozen = freeze(build / "input")
        report["frozen_sha256"] = {str(p.relative_to(build / "input")): sha(p)
                                   for p in frozen.rglob("*.java")}
        probe_src = list((HERE / "src").rglob("*.java"))
        classes = build / "classes"
        javac(list(frozen.rglob("*.java")) + probe_src, classes, build / "logs" / "javac_base.log")
        lib = build_stub(build)
        base_dex = dex(classes, build / "dex", build / "logs" / "d8_base.log")
        report["build"] = {"classes": str(classes), "dex": str(base_dex), "dex_sha256": sha(base_dex),
                           "libtermux_shim": str(lib / "libtermux.so")}
        seq = 1; results = []
        for case in CASES:
            results.append(run_case(case, base_dex, lib, out, seq)); seq += 1
        report["cases"] = results
        report["expectation_ok"] = all(r["protocol_valid"] and r["verdict"] == EXPECT_BASE[r["case"]] for r in results)
        if not args.skip_controls:
            controls = []
            fix_old = [("mClient." + call, "mEmulatorClient." + call) for call in (
                "onTitleChanged(this);", "onCopyTextToClipboard(this, text);",
                "onPasteTextFromClipboard(this);", "onBell(this);", "onColorsChanged(this);")]
            fix_new = None
            try:
                fix_dex = mutant_dex(build, classes, "wrapper-route", fix_old, fix_new)
                controls.append({"control": "wrapper-route-fix", "case": CASES[0],
                                 "expect": "PASS", "result": run_case(CASES[0], fix_dex, lib, out, seq)})
                seq += 1
            except Exception as e:
                controls.append({"control": "wrapper-route-fix", "error": str(e)})
            det_old = """        mLatestFrame = null;
        mFrameSink = new TerminalFrameSink() {
            @Override
            public void publishFrame(TerminalModelFrame frame) {
                // The forced FINISH snapshot has no view consumer. Leave getters
                // on the current emulator rather than reviving an attached cache.
            }

            @Override
            public boolean shouldCaptureSnapshot() {
                return false;
            }
        };
        if (mParserWorker != null) mParserWorker.setFrameSink(mFrameSink);"""
            det_new = """        if (mParserWorker != null) mParserWorker.setFrameSink(mFrameSink);"""
            try:
                det_dex = mutant_dex(build, classes, "detach-noop", det_old, det_new)
                controls.append({"control": "detach-noop", "case": CASES[1],
                                 "expect": "FAIL", "result": run_case(CASES[1], det_dex, lib, out, seq)})
                seq += 1
            except Exception as e:
                controls.append({"control": "detach-noop", "error": str(e)})
            report["controls"] = controls
        controls_ok = args.skip_controls or all(c.get("result", {}).get("protocol_valid") and c["result"]["verdict"] == c["expect"] for c in report.get("controls", []))
        report["status"] = "RAN" if report["expectation_ok"] and controls_ok else "UNEXPECTED"
    except Exception as e:
        report["status"] = "BLOCKED"
        report["error"] = "%s: %s" % (type(e).__name__, e)
    (out / "report.json").write_text(json.dumps(report, indent=2, ensure_ascii=False))
    print(json.dumps({"status": report["status"], "out": str(out),
                      "cases": [(r["case"], r.get("verdict")) for r in report.get("cases", [])]},
                     ensure_ascii=False))
    return 0 if report["status"] == "RAN" else 2

if __name__ == "__main__":
    sys.exit(main())
