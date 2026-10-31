#!/usr/bin/env python3
"""Headless Canvas/Bitmap differential lab for the real Termux TerminalRenderer.

What this builds
----------------
* Freezes the real terminal-emulator sources and the rendering subset of
  terminal-view (TerminalRenderer, TerminalRenderFrame, TerminalRowSkipPolicy,
  TerminalRenderStepMetrics) from a pinned git commit with ``git show`` — the
  hot worktree is never read as source.
* Compiles them with javac --release 8 and dexes with D8 (min-api 26).
* Builds a JNI clock_gettime(CLOCK_PROCESS_CPUTIME_ID) helper.
* Runs the harness on the real ART/framework runtime via
  ``/system/bin/app_process64`` with ambient environment minus LD_PRELOAD and
  LD_LIBRARY_PATH, and CLASSPATH pointing at the lab DEX.

Two workloads, two render legs
------------------------------
* full:  every frame rewrites all 80x24 cells with per-cell truecolor SGR.
* mixed: frame 0 fills the screen, later frames rewrite only rows [4,20).
Leg A = render(frame, canvas) full redraw.
Leg B = render(frame, canvas, true, previousFrame) clean-row skip.

Gates
-----
* equivalence: A and B render every frame into two retained same-size bitmaps;
  ``getPixels`` arrays are compared with exact ``Arrays.equals``. Any differing
  pixel fails the run (rc=3).
* negative control: an isolated copy of TerminalRowSkipPolicy (never the
  worktree) unconditionally skips the middle row; the same gate must report a
  mismatch. The run fails if the mutation is not detected.
* measurement: ABBA blocks, >=2 rounds, process CPU + wall + render-step
  counters per block. All blocks must end with the same 128-bit pixel
  fingerprint, and every command's rc/stdout/stderr is preserved.
* paired cross-check (``--mode paired``): both legs render each frame
  back-to-back into their own retained bitmaps (alternating which goes first)
  and are timed individually, so they share the same thermal/frequency state.

Boundary: CPU rasterization on a software Bitmap. Not GPU, RenderThread, real
view frame pacing, or input-to-present latency. No root, no APK install, no
device/app state changes.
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
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
DEFAULT_REV = "0b5e92864888b5c960b013d6a72bf48b7353d157"
EMU_DIR = "terminal-emulator/src/main/java/com/termux/terminal"
VIEW_FILES = [
    "terminal-view/src/main/java/com/termux/view/TerminalRenderer.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRenderFrame.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRowSkipPolicy.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRenderStepMetrics.java",
]
MAIN_CLASS = "com.termux.terminal.LocalArtRender"
APP_PROCESS = "/system/bin/app_process64"
SCRATCH_BASE = Path.home() / ".hermes" / "cache" / "scratch" / "termux-art-render"
D8 = Path.home() / "android-sdk" / "build-tools" / "35.0.0" / "lib" / "d8.jar"
ANDROID_JAR = Path.home() / "android-sdk" / "platforms" / "android-36" / "android.jar"
ANNOTATION_JAR = (Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1"
                  / "androidx.annotation" / "annotation" / "1.3.0")


class UsageError(Exception):
    pass


class StageError(Exception):
    pass


def utc_stamp():
    return datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def run(argv, cwd=None, timeout=900):
    started = time.time()
    proc = subprocess.run([str(a) for a in argv], cwd=str(cwd) if cwd else None,
                          stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=timeout, check=False)
    return proc.returncode, proc.stdout.decode("utf-8", "replace"), \
        proc.stderr.decode("utf-8", "replace"), time.time() - started


def git(*args):
    rc, out, err, _ = run(["git", "-C", str(REPO)] + list(args), timeout=120)
    if rc != 0:
        raise StageError("git %s rc=%d: %s" % (" ".join(args), rc, err.strip()[:500]))
    return out


def prepare_dir(path, label):
    """Return a fresh directory; refuse to reuse or overwrite anything."""
    path = Path(path).expanduser()
    if path.exists():
        if not path.is_dir():
            raise UsageError("%s exists and is not a directory: %s" % (label, path))
        if any(path.iterdir()):
            raise UsageError("%s must be new or empty; refusing to overwrite %s" % (label, path))
    else:
        path.mkdir(parents=True)
    if not os.access(path, os.W_OK | os.X_OK):
        raise UsageError("%s is not writable: %s" % (label, path))
    return path.resolve()


def find_annotation_jar():
    if ANNOTATION_JAR.is_dir():
        for p in ANNOTATION_JAR.rglob("*.jar"):
            return p
    return None


def find_java_home():
    javac = shutil.which("javac")
    if not javac:
        raise StageError("javac not found")
    home = Path(os.path.realpath(javac)).parents[1]
    if not (home / "include" / "jni.h").exists():
        raise StageError("JAVA_HOME with include/jni.h not found at %s" % home)
    return home


# --------------------------------------------------------------------- freeze

def freeze_sources(rev, frozen_root):
    paths = [p for p in git("ls-tree", "-r", "--name-only", rev, EMU_DIR).splitlines()
             if p.endswith(".java")]
    paths.extend(VIEW_FILES)
    manifest = []
    for rel in paths:
        rc, out, err, _ = run(["git", "-C", str(REPO), "show", "%s:%s" % (rev, rel)])
        if rc != 0 or not out:
            raise StageError("git show %s:%s failed rc=%d: %s" % (rev, rel, rc, err.strip()[:300]))
        dest = frozen_root / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(out.encode("utf-8"))
        os.chmod(dest, 0o444)
        manifest.append({"path": rel, "bytes": len(out.encode("utf-8")),
                         "sha256": hashlib.sha256(out.encode("utf-8")).hexdigest()})
    return manifest


def build_compile(src_root, classes_dir, extra_sources, log_path):
    sources = sorted(str(p) for p in src_root.rglob("*.java"))
    sources += [str(p) for p in extra_sources]
    annotation = find_annotation_jar()
    cp = str(ANDROID_JAR) + ((os.pathsep + str(annotation)) if annotation else "")
    classes_dir.mkdir(parents=True, exist_ok=True)
    cmd = ["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
           "-cp", cp, "-d", str(classes_dir)] + sources
    rc, out, err, secs = run(cmd, cwd=REPO)
    log_path.write_text("$ %s\nrc=%d\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                        % (" ".join(cmd), rc, out, err))
    if rc != 0:
        raise StageError("javac failed rc=%d (see %s): %s" % (rc, log_path, err[-1500:]))
    return {"rc": rc, "sources": len(sources), "seconds": secs,
            "annotation_jar": str(annotation) if annotation else None}


def build_dex(classes_dir, dex_dir, log_path):
    dex_dir.mkdir(parents=True, exist_ok=True)
    classes = sorted(str(p) for p in classes_dir.rglob("*.class"))
    cmd = ["java", "-cp", str(D8), "com.android.tools.r8.D8", "--min-api", "26",
           "--lib", str(ANDROID_JAR), "--output", str(dex_dir)] + classes
    rc, out, err, secs = run(cmd, cwd=REPO)
    log_path.write_text("$ %s\nrc=%d\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                        % (" ".join(cmd), rc, out, err))
    if rc != 0:
        raise StageError("D8 failed rc=%d (see %s): %s" % (rc, log_path, err[-1500:]))
    dex = dex_dir / "classes.dex"
    if not dex.exists():
        raise StageError("D8 produced no classes.dex in %s" % dex_dir)
    os.chmod(dex, 0o444)
    return {"rc": rc, "classes": len(classes), "seconds": secs,
            "dex": str(dex), "sha256": sha_file(dex), "bytes": dex.stat().st_size}


def build_jni(build_dir, log_path):
    java_home = find_java_home()
    build_dir.mkdir(parents=True, exist_ok=True)
    lib = build_dir / "libartcpuclock.so"
    cmd = ["clang", "-shared", "-fPIC", "-O2",
           "-I", str(java_home / "include"), "-I", str(java_home / "include" / "linux"),
           str(HERE / "jni" / "art_cpu_clock.c"), "-o", str(lib)]
    rc, out, err, secs = run(cmd, cwd=REPO)
    log_path.write_text("$ %s\nrc=%d\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                        % (" ".join(cmd), rc, out, err))
    if rc != 0 or not lib.exists():
        raise StageError("clang failed rc=%d (see %s): %s" % (rc, log_path, err[-1500:]))
    return {"rc": rc, "seconds": secs, "path": str(lib), "sha256": sha_file(lib)}


# ------------------------------------------------------------------ mutation

def write_mutated_policy(frozen_policy, dest):
    text = frozen_policy.read_text()
    needle = "        if (current == null) return false;"
    if text.count(needle) != 1:
        raise StageError("mutation anchor not unique in %s" % frozen_policy)
    injected = needle + "\n" + (
        "        // NEGATIVE CONTROL (isolated lab copy, never the worktree):\n"
        "        // unconditionally skip the middle row even when it changed.\n"
        "        if (retainedCanvas && previous != null\n"
        "                && row == current.topRow + (current.endRow - current.topRow) / 2) return true;")
    dest.write_text(text.replace(needle, injected))
    os.chmod(dest, 0o444)
    return injected


# ---------------------------------------------------------------------- runs

def run_harness(label, dex, cpu_lib, args, out_dir, seq):
    log = out_dir / "logs" / ("%02d_%s.log" % (seq, label))
    argv = ["env", "-u", "LD_PRELOAD", "-u", "LD_LIBRARY_PATH",
            "CLASSPATH=" + str(dex), APP_PROCESS, "/system/bin", MAIN_CLASS] + args
    rc, stdout, stderr, secs = run(argv, cwd=REPO)
    log.write_text("$ %s\nrc=%d\nseconds=%.3f\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                   % (" ".join(argv), rc, secs, stdout, stderr))
    return {"label": label, "argv": argv, "rc": rc, "seconds": secs,
            "stdout": stdout, "stderr": stderr, "log": str(log)}


def parse_records(text):
    records = []
    for line in text.splitlines():
        parts = line.split("\t")
        if not parts:
            continue
        row = {"_tag": parts[0]}
        for token in parts[1:]:
            if "=" in token:
                k, v = token.split("=", 1)
                row[k] = v
        records.append(row)
    return records


def find_record(run_result, tag, **match):
    for rec in parse_records(run_result["stdout"]):
        if rec["_tag"] != tag:
            continue
        if all(rec.get(k) == v for k, v in match.items()):
            return rec
    return None


# -------------------------------------------------------------------- summary

def to_int(rec, key):
    return int(rec[key])


def summarise_measure(blocks):
    by_workload = {}
    for b in blocks:
        by_workload.setdefault(b["workload"], []).append(b)
    result = {}
    for workload, rows in by_workload.items():
        rounds = {}
        for b in rows:
            rounds.setdefault(int(b["round"]), {"A": [], "B": []})[b["leg"]].append(b)
        per_round = []
        for rnd in sorted(rounds):
            a = rounds[rnd]["A"]
            bb = rounds[rnd]["B"]
            a_cpu = sum(int(x["render_cpu_nanos"]) for x in a) / len(a)
            b_cpu = sum(int(x["render_cpu_nanos"]) for x in bb) / len(bb)
            a_blk = sum(int(x["block_cpu_nanos"]) for x in a) / len(a)
            b_blk = sum(int(x["block_cpu_nanos"]) for x in bb) / len(bb)
            per_round.append({
                "round": rnd,
                "a_blocks": len(a), "b_blocks": len(bb),
                "a_render_cpu_nanos_mean": a_cpu,
                "b_render_cpu_nanos_mean": b_cpu,
                "render_cpu_ratio_b_over_a": b_cpu / a_cpu if a_cpu else None,
                "a_block_cpu_nanos_mean": a_blk,
                "b_block_cpu_nanos_mean": b_blk,
                "block_cpu_ratio_b_over_a": b_blk / a_blk if a_blk else None,
                "a_frames": int(a[0]["frames"]),
                "b_skipped_rows": int(bb[0]["skipped_rows"]),
                "a_final_hash": a[0]["final_pixel_hash"],
                "b_final_hash": bb[0]["final_pixel_hash"],
            })
        result[workload] = {"blocks": rows, "per_round": per_round}
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", default="all", choices=["all", "build", "equiv", "measure", "paired"])
    ap.add_argument("--out", default=None)
    ap.add_argument("--build-dir", default=None)
    ap.add_argument("--rev", default=DEFAULT_REV)
    ap.add_argument("--frames", type=int, default=48)
    ap.add_argument("--rounds", type=int, default=4)
    ap.add_argument("--passes", type=int, default=3)
    args = ap.parse_args()

    stamp = utc_stamp()
    out = Path(args.out).expanduser() if args.out else HERE / "evidence" / ("run-" + stamp)
    build = Path(args.build_dir).expanduser() if args.build_dir else SCRATCH_BASE / ("build-" + stamp)
    out = prepare_dir(out, "--out")
    build = prepare_dir(build, "--build-dir")
    (out / "logs").mkdir()

    commands = []
    record = {"utc": stamp, "out": str(out), "build_dir": str(build),
              "rev_requested": args.rev, "frames": args.frames, "rounds": args.rounds,
              "commands": commands}

    try:
        rev = git("rev-parse", "--verify", args.rev + "^{commit}").strip()
        record["rev"] = rev
        frozen = build / "frozen"
        manifest = freeze_sources(rev, frozen)
        record["sources"] = manifest

        harness_sources = sorted((HERE / "java").rglob("*.java"))
        classes = build / "classes"
        main_build = build_compile(frozen, classes, harness_sources, out / "logs" / "javac_main.log")
        dex = build_dex(classes, build / "dex", out / "logs" / "d8_main.log")
        jni = build_jni(build / "lib", out / "logs" / "clang_jni.log")
        record["build"] = {"javac": main_build, "dex": dex, "jni": jni,
                           "java_home": str(find_java_home())}

        # Isolated negative-control build: same frozen tree, policy body mutated.
        mutant_root = build / "mutant-frozen"
        shutil.copytree(frozen, mutant_root)
        policy_rel = "terminal-view/src/main/java/com/termux/view/TerminalRowSkipPolicy.java"
        mutated = mutant_root / policy_rel
        os.chmod(mutated, 0o644)
        injected = write_mutated_policy(mutated, mutated)
        record["mutation"] = {"file": policy_rel, "injected": injected}
        mutant_classes = build / "mutant-classes"
        mutant_build = build_compile(mutant_root, mutant_classes, harness_sources,
                                     out / "logs" / "javac_mutant.log")
        mutant_dex = build_dex(mutant_classes, build / "mutant-dex", out / "logs" / "d8_mutant.log")
        record["build"]["mutant_javac"] = mutant_build
        record["build"]["mutant_dex"] = mutant_dex

        seq = 0
        if args.mode in ("all", "equiv"):
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("equiv_" + workload, dex["dex"], jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                r["record"] = find_record(r, "EQUIV")
                r["runtime"] = find_record(r, "RUNTIME")
                r["workload_rec"] = find_record(r, "WORKLOAD")
                record.setdefault("equiv", {})[workload] = {
                    "rc": r["rc"], "record": r["record"], "runtime": r["runtime"],
                    "workload_record": r["workload_rec"], "log": r["log"]}
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("negctl_" + workload, mutant_dex["dex"], jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"],
                                 "--mutation", "always-skip-middle"],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                r["record"] = find_record(r, "EQUIV")
                record.setdefault("negctl", {})[workload] = {
                    "rc": r["rc"], "record": r["record"], "log": r["log"]}

        if args.mode in ("all", "measure"):
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("measure_" + workload, dex["dex"], jni["path"],
                                ["--mode", "measure", "--workload", workload,
                                 "--frames", str(args.frames), "--rounds", str(args.rounds),
                                 "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                blocks = [x for x in parse_records(r["stdout"]) if x["_tag"] == "BLOCK"]
                record.setdefault("measure", {})[workload] = {
                    "rc": r["rc"], "blocks": blocks, "log": r["log"],
                    "runtime": find_record(r, "RUNTIME"),
                    "workload_record": find_record(r, "WORKLOAD")}

        if args.mode in ("all", "paired"):
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("paired_" + workload, dex["dex"], jni["path"],
                                ["--mode", "paired", "--workload", workload,
                                 "--frames", str(args.frames), "--passes", str(args.passes),
                                 "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("paired", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAIRED"),
                    "passes": [x for x in parse_records(r["stdout"]) if x["_tag"] == "PAIRED_PASS"],
                    "log": r["log"], "runtime": find_record(r, "RUNTIME")}

    except (UsageError, StageError) as exc:
        record["fatal"] = str(exc)
        (out / "summary.json").write_text(json.dumps(record, indent=2, sort_keys=True))
        print("FATAL\t" + str(exc))
        return 2

    # ------------------------------------------------------------ assertions
    failures = []

    def check(cond, message):
        if not cond:
            failures.append(message)

    for workload, entry in record.get("equiv", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "equiv %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("result") == "OK", "equiv %s result=%s" % (workload, rec.get("result")))
        check(rec.get("differing_frames") == "0", "equiv %s differing_frames=%s" % (workload, rec.get("differing_frames")))

    for workload, entry in record.get("negctl", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "negctl %s rc=%d (mutation not detected)" % (workload, entry["rc"]))
        check(rec.get("result") == "MISMATCH", "negctl %s result=%s" % (workload, rec.get("result")))
        check(int(rec.get("differing_frames", "0")) >= 1, "negctl %s differing_frames=%s" % (workload, rec.get("differing_frames")))

    for workload, entry in record.get("paired", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "paired %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("pixel_match") == "1", "paired %s pixel mismatch" % workload)
        check(int(rec.get("cpu_a_nanos", "0")) > 0, "paired %s cpu_a not positive" % workload)
        check(int(rec.get("cpu_b_nanos", "0")) > 0, "paired %s cpu_b not positive" % workload)
        if workload == "full":
            check(int(rec.get("skipped_rows", "-1")) == 0, "paired full skipped rows")
        else:
            check(int(rec.get("skipped_rows", "-1")) > 0, "paired mixed skipped no rows")

    measure = record.get("measure", {})
    if measure:
        for workload, entry in measure.items():
            check(entry["rc"] == 0, "measure %s rc=%d" % (workload, entry["rc"]))
            blocks = entry["blocks"]
            check(len(blocks) == args.rounds * 4,
                  "measure %s expected %d blocks, got %d" % (workload, args.rounds * 4, len(blocks)))
            hashes = {b["final_pixel_hash"] for b in blocks}
            check(len(hashes) == 1, "measure %s final hashes differ: %s" % (workload, hashes))
            for b in blocks:
                check(int(b["frames"]) == args.frames, "block frames mismatch")
                check(int(b["render_cpu_nanos"]) > 0, "block render_cpu not positive")
                check(int(b["block_cpu_nanos"]) > 0, "block cpu not positive")
                if b["leg"] == "A":
                    check(int(b["skipped_rows"]) == 0, "leg A skipped rows")
            b_skips = [int(b["skipped_rows"]) for b in blocks if b["leg"] == "B"]
            if workload == "full":
                check(all(s == 0 for s in b_skips), "full workload leg B skipped rows: %s" % b_skips)
            else:
                check(all(s > 0 for s in b_skips), "mixed workload leg B skipped no rows: %s" % b_skips)

    record["summary"] = summarise_measure(
        [b for e in measure.values() for b in e["blocks"]]) if measure else {}
    record["failures"] = failures
    record["verdict"] = "PASS" if not failures else "FAIL"
    (out / "summary.json").write_text(json.dumps(record, indent=2, sort_keys=True))

    # ------------------------------------------------------------- report
    print("BUILD\tjavac_rc=%d\tsources=%d\tdex_sha256=%s\tdex_bytes=%d\tjni_sha256=%s"
          % (record["build"]["javac"]["rc"], record["build"]["javac"]["sources"],
             record["build"]["dex"]["sha256"], record["build"]["dex"]["bytes"],
             record["build"]["jni"]["sha256"]))
    for workload, entry in record.get("equiv", {}).items():
        rec = entry.get("record") or {}
        print("EQUIV\t%s\trc=%d\tresult=%s\tdiffering_frames=%s\tskipped_rows=%s\tfinal=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames"),
                 rec.get("skipped_rows"), rec.get("final_pixel_hash")))
    for workload, entry in record.get("negctl", {}).items():
        rec = entry.get("record") or {}
        print("NEGCTL\t%s\trc=%d\tresult=%s\tdiffering_frames=%s\tfirst_frame=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames"),
                 rec.get("first_frame")))
    for workload, entry in record.get("paired", {}).items():
        rec = entry.get("record") or {}
        print("PAIRED\t%s\trc=%d\tratio=%.6f\tskipped_rows=%s\tpixel_match=%s"
              % (workload, entry["rc"], float(rec.get("ratio_b_over_a", "nan")),
                 rec.get("skipped_rows"), rec.get("pixel_match")))
    for workload, entry in record["summary"].items():
        for rnd in entry["per_round"]:
            print("ROUND\t%s\tround=%d\trender_cpu_ratio=%.6f\tblock_cpu_ratio=%.6f"
                  "\tb_skipped_rows=%d\ta_ms=%.3f\tb_ms=%.3f"
                  % (workload, rnd["round"], rnd["render_cpu_ratio_b_over_a"],
                     rnd["block_cpu_ratio_b_over_a"], rnd["b_skipped_rows"],
                     rnd["a_render_cpu_nanos_mean"] / 1e6,
                     rnd["b_render_cpu_nanos_mean"] / 1e6))
    for failure in failures:
        print("FAIL\t" + failure)
    print("VERDICT\t%s\tout=%s" % (record["verdict"], out))
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
