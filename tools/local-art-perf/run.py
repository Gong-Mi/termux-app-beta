#!/usr/bin/env python3
"""Local (bare ART, non-root) cache/throughput harness for the Termux beta terminal pipeline.

What it does
------------
1. Extracts the *frozen* terminal-emulator sources plus the two real mailbox
   classes from a pinned git revision with `git show` (never reads the working
   tree), compiles them with javac --release 8, dexes with D8 (min-api 26).
2. Builds a tiny JNI helper for clock_gettime(CLOCK_PROCESS_CPUTIME_ID).
3. Generates a deterministic workload file (fixed bytes + SHA-256).
4. Runs the harness on the bare ART runtime (/apex/com.android.art/bin/dalvikvm64,
   non-root) with an exclusive ANDROID_DATA / TMPDIR, passing environment only
   to the child process.

Modes (all serial, never two performance paths at once)
-------------------------------------------------------
  build      compile + dex + JNI only
  calibrate  one bounded A run, one bounded B run, one C cache check
             (default; explicitly labelled formal_measurement=false)
  measure    ABBA + AA placebo blocks for the parent to run after all
             sub-lines are done (formal numbers)

Layers
------
  A  TerminalEmulator.append(byte[], int) only
  B  producer -> real ByteQueue -> real TerminalParserWorker -> real
     TerminalModelFrame -> real terminal-view TerminalRenderMailbox consumer
  C  TerminalScreenSnapshot full-copy vs dirty-journal row reuse, with
     structural copy counts and content/immutability assertions

Timing labels: process_cpu_nanos is process-wide CPU (JNI
CLOCK_PROCESS_CPUTIME_ID, or /proc/self/stat ticks as a labelled fallback).
Every *_nanos_wall field is System.nanoTime() wall clock, including the numbers
copied from production TerminalParserMetrics.

Bound: each measured segment defaults to 1 MiB / 256 frames; calibrate keeps the
whole invocation well under ~30 s of measured work.
"""

import argparse
import hashlib
import json
import os
import random
import shutil
import subprocess
import sys
import time
import tempfile
import signal

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_DEFAULT = os.path.dirname(os.path.dirname(HERE))
DEFAULT_REV = "HEAD"
SCRATCH = os.path.join(os.path.expanduser("~"), ".hermes", "cache", "scratch", "termux-art-perf")
DEFAULT_BUILD = os.path.join(SCRATCH, "build")
DALVIKVM = "/apex/com.android.art/bin/dalvikvm64"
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
TERMINAL_DIR = "terminal-emulator/src/main/java/com/termux/terminal"
MAILBOX_FILES = [
    "terminal-view/src/main/java/com/termux/view/TerminalRenderMailbox.java",
    "terminal-view/src/main/java/com/termux/view/RenderFrameMetrics.java",
]


# --------------------------------------------------------------------- helpers

def run(cmd, cwd=None, timeout=600, env=None):
    started = time.time()
    proc = subprocess.Popen(cmd, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            stdin=subprocess.DEVNULL, start_new_session=True)
    try:
        stdout, stderr = proc.communicate(timeout=timeout)
        rc = proc.returncode
    except subprocess.TimeoutExpired:
        os.killpg(proc.pid, signal.SIGKILL)
        stdout, stderr = proc.communicate()
        rc = -999
    return rc, stdout.decode("utf-8", "replace"), stderr.decode("utf-8", "replace"), time.time() - started


def git(repo, *args):
    rc, out, err, _ = run(["git", "-C", repo] + list(args))
    if rc != 0:
        raise RuntimeError("git %s failed rc=%d: %s" % (" ".join(args), rc, err.strip()[:800]))
    return out


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def find_android_jar():
    sdk = os.environ.get("ANDROID_HOME") or os.path.join(os.path.expanduser("~"), "android-sdk")
    candidates = sorted(
        [os.path.join(sdk, "platforms", d, "android.jar")
         for d in os.listdir(os.path.join(sdk, "platforms")) if d.startswith("android-")],
        key=lambda p: int(p.rsplit("-", 1)[-1].split(".")[0]) if p.rsplit("-", 1)[-1].split(".")[0].isdigit() else -1,
    )
    if not candidates:
        raise SystemExit("android.jar not found under %s/platforms" % sdk)
    return candidates[-1]


def find_d8():
    sdk = os.environ.get("ANDROID_HOME") or os.path.join(os.path.expanduser("~"), "android-sdk")
    builds = sorted(os.listdir(os.path.join(sdk, "build-tools")), reverse=True)
    for b in builds:
        jar = os.path.join(sdk, "build-tools", b, "lib", "d8.jar")
        if os.path.exists(jar):
            return jar
    raise SystemExit("d8.jar not found under %s/build-tools" % sdk)


def find_annotation_jar():
    root = os.path.join(os.path.expanduser("~"), ".gradle", "caches", "modules-2", "files-2.1",
                        "androidx.annotation", "annotation")
    if not os.path.isdir(root):
        return None
    for dirpath, _, files in os.walk(root):
        for name in files:
            if name == "annotation-1.3.0.jar" or (name.startswith("annotation-") and name.endswith(".jar")):
                return os.path.join(dirpath, name)
    return None


def find_java_home():
    home = os.environ.get("JAVA_HOME")
    if home and os.path.exists(os.path.join(home, "include", "jni.h")):
        return home
    javac = shutil.which("javac")
    if javac:
        home = os.path.dirname(os.path.dirname(os.path.realpath(javac)))
        if os.path.exists(os.path.join(home, "include", "jni.h")):
            return home
    raise SystemExit("JAVA_HOME with include/jni.h not found")


def ensure_dir(path):
    os.makedirs(path, exist_ok=True)
    return path


# ----------------------------------------------------------------------- build

def extract_sources(repo, rev, gen_dir):
    if os.path.isdir(gen_dir):
        shutil.rmtree(gen_dir)
    ensure_dir(gen_dir)
    paths = []
    for line in git(repo, "ls-tree", "-r", "--name-only", rev, TERMINAL_DIR).splitlines():
        if line.endswith(".java"):
            paths.append(line)
    paths.extend(MAILBOX_FILES)
    for path in paths:
        content = subprocess.run(["git", "-C", repo, "show", "%s:%s" % (rev, path)],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout
        dest = os.path.join(gen_dir, path)
        ensure_dir(os.path.dirname(dest))
        with open(dest, "wb") as f:
            f.write(content)
    return paths


def build(args):
    build_dir = ensure_dir(args.build_dir)
    gen_dir = ensure_dir(os.path.join(build_dir, "gen"))
    classes_dir = os.path.join(build_dir, "classes")
    dex_dir = ensure_dir(os.path.join(build_dir, "dex"))
    lib_dir = ensure_dir(os.path.join(build_dir, "lib"))
    if os.path.isdir(classes_dir):
        shutil.rmtree(classes_dir)
    ensure_dir(classes_dir)

    android_jar = find_android_jar()
    d8_jar = find_d8()
    annotation_jar = find_annotation_jar()
    java_home = find_java_home()

    frozen = extract_sources(args.repo, args.rev, gen_dir)
    java_sources = []
    for dirpath, _, files in os.walk(os.path.join(HERE, "java")):
        for name in files:
            if name.endswith(".java"):
                java_sources.append(os.path.join(dirpath, name))

    cp = android_jar + (os.pathsep + annotation_jar if annotation_jar else "")
    cmd = ["javac", "--release", "8", "-nowarn", "-Xlint:none", "-encoding", "UTF-8",
           "-cp", cp, "-d", classes_dir]
    cmd += [os.path.join(gen_dir, p) for p in frozen]
    cmd += sorted(java_sources)
    rc, out, err, secs = run(cmd)
    print("BUILD\tjavac\trc=%d\tsecs=%.2f\tsources=%d\tfrozen=%d\tharness=%d"
          % (rc, secs, len(frozen) + len(java_sources), len(frozen), len(java_sources)))
    if rc != 0:
        sys.stderr.write(err[-4000:])
        raise SystemExit("javac failed")

    class_files = []
    for dirpath, _, files in os.walk(classes_dir):
        for name in files:
            if name.endswith(".class"):
                class_files.append(os.path.join(dirpath, name))
    class_files.sort()
    dex_cmd = ["java", "-cp", d8_jar, "com.android.tools.r8.D8", "--min-api", "26",
               "--lib", android_jar]
    if annotation_jar:
        dex_cmd += ["--lib", annotation_jar]
    dex_cmd += ["--output", dex_dir] + class_files
    rc, out, err, secs = run(dex_cmd)
    print("BUILD\td8\trc=%d\tsecs=%.2f\tclasses=%d" % (rc, secs, len(class_files)))
    if rc != 0:
        sys.stderr.write((err or out)[-4000:])
        raise SystemExit("d8 failed")
    dex = os.path.join(dex_dir, "classes.dex")
    os.chmod(dex, 0o444)
    print("BUILD\tdex=%s\tbytes=%d\tsha256=%s" % (dex, os.path.getsize(dex), sha256(dex)[:16]))

    jni_src = os.path.join(HERE, "jni", "art_cpu_clock.c")
    so = os.path.join(lib_dir, "libartcpuclock.so")
    cmd = ["clang", "-shared", "-fPIC", "-O2", "-I", os.path.join(java_home, "include"),
           "-I", os.path.join(java_home, "include", "linux"), "-o", so, jni_src]
    rc, out, err, secs = run(cmd)
    print("BUILD\tclang\trc=%d\tsecs=%.2f\tso=%s" % (rc, secs, so))
    if rc != 0:
        sys.stderr.write(err[-4000:])
        raise SystemExit("clang failed")
    # Current ART refuses System.load() for writable files, same as the DEX input above.
    os.chmod(so, 0o444)

    with open(os.path.join(build_dir, "build.json"), "w") as f:
        json.dump({"repo": args.repo, "rev": args.rev, "frozen_sources": frozen,
                   "android_jar": android_jar, "d8_jar": d8_jar, "annotation_jar": annotation_jar,
                   "java_home": java_home, "dex": dex, "dex_sha256": sha256(dex),
                   "jni_so": so, "jni_so_sha256": sha256(so),
                   "frozen_source_sha256": {p: sha256(os.path.join(gen_dir, p)) for p in frozen},
                   "harness_source_sha256": {os.path.relpath(p, HERE): sha256(p) for p in java_sources},
                   "jni_source_sha256": sha256(jni_src)}, f, indent=2)
    return build_dir


# -------------------------------------------------------------------- workload

def build_workload(total_bytes, seed):
    rnd = random.Random(seed)
    out = bytearray()

    def text(n):
        return "".join(chr(32 + rnd.randrange(95)) for _ in range(n))

    while len(out) < total_bytes:
        roll = rnd.randrange(100)
        if roll < 52:
            piece = (text(rnd.randint(8, 60)) + "\r\n")
        elif roll < 72:
            piece = "\x1b[%dm%s\x1b[0m" % (31 + rnd.randrange(7), text(rnd.randint(4, 24)))
        elif roll < 82:
            piece = "\x1b[%d;%dH%s" % (rnd.randint(1, 24), rnd.randint(1, 80), text(rnd.randint(2, 16)))
        elif roll < 90:
            piece = "\x1b[%d;%dH\x1b[2K%s" % (rnd.randint(1, 24), 1, text(rnd.randint(2, 20)))
        elif roll < 96:
            piece = "".join(chr(0x4E00 + rnd.randrange(200)) for _ in range(rnd.randint(2, 8)))
        else:
            piece = "\r\n"
        encoded = piece.encode("utf-8")
        if len(out) + len(encoded) > total_bytes:
            break
        out += encoded
    out += b" " * (total_bytes - len(out))
    return bytes(out)


def ensure_workload(build_dir, name, total_bytes, seed):
    path = os.path.join(build_dir, name)
    data = build_workload(total_bytes, seed)
    if os.path.exists(path) and os.path.getsize(path) == total_bytes:
        with open(path, "rb") as f:
            if f.read() == data:
                return path, hashlib.sha256(data).hexdigest()
    with open(path, "wb") as f:
        f.write(data)
    return path, hashlib.sha256(data).hexdigest()


# ------------------------------------------------------------------------- run

def art_env(build_dir):
    env = {k: v for k, v in os.environ.items()
           if k not in ("LD_PRELOAD", "LD_LIBRARY_PATH", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "CLASSPATH")}
    env.update({
        "ANDROID_DATA": os.path.join(build_dir, "artdata"),
        "ANDROID_ROOT": "/system",
        "ANDROID_ART_ROOT": "/apex/com.android.art",
        "ANDROID_I18N_ROOT": "/apex/com.android.i18n",
        "ANDROID_TZDATA_ROOT": "/apex/com.android.tzdata",
        "TMPDIR": os.path.join(build_dir, "tmp"),
    })
    ensure_dir(os.path.join(build_dir, "artdata", "dalvik-cache"))
    ensure_dir(os.path.join(build_dir, "tmp"))
    return env


def run_art(args, build_dir, harness_args, timeout):
    dex = os.path.join(build_dir, "dex", "classes.dex")
    cmd = [DALVIKVM, "-Xnoimage-dex2oat", "-Xallowinmemorycompilation",
           "-Xbootclasspath:" + ":".join(BOOT_JARS),
           "-Djava.io.tmpdir=" + os.path.join(build_dir, "tmp"), "-cp", dex,
           "com.termux.terminal.LocalArtPerf"] + harness_args
    if not args.jit:
        cmd.insert(1, "-Xusejit:false")
    rc, out, err, secs = run(cmd, timeout=timeout, env=art_env(build_dir))
    result = None
    result_count = 0
    non_json = []
    for line in out.splitlines():
        if line.startswith("RESULT_JSON\t"):
            result = json.loads(line.split("\t", 1)[1])
            result_count += 1
        else:
            non_json.append(line)
    return {"rc": rc, "secs": secs, "result": result, "result_count": result_count, "stdout": non_json,
            "stdout_raw": out, "stderr_raw": err,
            "stderr_tail": err.strip()[-2000:], "argv": cmd}


def _runtime_result(rec):
    if rec.get("rc") != 0 or rec.get("result_count") != 1 or not isinstance(rec.get("result"), dict):
        raise ValueError("run failed or did not emit exactly one RESULT_JSON")
    if "java=Dalvik " not in rec.get("stdout_raw", ""):
        raise ValueError("missing actual ART runtime identity")
    return rec["result"]


def validate_bench(rec, layer, args, expected_sha):
    r = _runtime_result(rec)
    if r.get("layer") != layer or r.get("workload_sha256") != expected_sha or r.get("workload_bytes") != args.workload_bytes:
        raise ValueError("wrong layer or workload identity")
    for key in ("process_cpu_nanos", "wall_nanos"):
        if not isinstance(r.get(key), (int, float)) or r[key] <= 0:
            raise ValueError("missing positive " + key)
    if r.get("cpu_source") != "jni:clock_gettime(CLOCK_PROCESS_CPUTIME_ID)":
        raise ValueError("formal CPU comparison requires the checked JNI process clock")
    digest = r.get("transcript_sha256", "")
    if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
        raise ValueError("missing final transcript digest")
    if layer == "B" and (r.get("metrics_input_bytes") != args.workload_bytes or
                         r.get("published_frames", 0) <= 0 or r.get("frames_consumed", 0) <= 0):
        raise ValueError("worker did not account for all bytes and consume real frames")


def validate_cache(rec):
    r = _runtime_result(rec)
    rows = r.get("rows")
    if not isinstance(rows, int) or rows <= 0 or r.get("kind") != "cache_check":
        raise ValueError("wrong cache geometry or result kind")
    expected = [("baseline-full-copy", rows), ("idle-nochange", 0), ("sparse-single-row", 1),
                ("full-fill", rows), ("scroll-rotate", rows), ("viewport-pan-up", 1),
                ("viewport-pan-back", 1), ("block-copy-3-rows", 3), ("resize-full-dirty", rows)]
    scenarios = r.get("scenarios", [])
    if [s.get("name") for s in scenarios] != [name for name, _ in expected]:
        raise ValueError("cache scenario roster is missing, duplicated, unknown or reordered")
    for s, (name, new) in zip(scenarios, expected):
        if s.get("new_rows") != new or s.get("expected_new_rows") != new or s.get("reused_rows") != rows-new:
            raise ValueError("cache row identity obligation failed: " + name)
        for key in ("expect_ok", "content_matches_fresh_copy", "snapshot_stable_after_later_mutations"):
            if s.get(key) is not True:
                raise ValueError("cache contract failed: " + name + ":" + key)
    if (r.get("all_content_matches_fresh_copy") is not True or r.get("all_expectations_ok") is not True or
            r.get("immutability_mismatches") != 0 or
            r.get("total_new_rows") != sum(n for _, n in expected) or
            r.get("total_reused_rows") != sum(rows-n for _, n in expected)):
        raise ValueError("cache summary contradicts row-level obligations")


def record(path, entry):
    with open(path, "a") as f:
        f.write(json.dumps(entry, sort_keys=True) + "\n")


def print_run(tag, rec):
    r = rec.get("result")
    if not r:
        print("%s\tNO_RESULT\trc=%s\tstderr=%s" % (tag, rec["rc"], rec["stderr_tail"][:400]))
        return
    print("%s\tlayer=%s\tbytes=%d\tcpu_ms=%.1f\twall_ms=%.1f\tMBps_cpu=%.2f\tappend=%s\tpublished=%s"
          "\tsnapshot_ms=%s\tread_ms=%s\tappend_ms=%s\tsha=%s"
          % (tag, r.get("layer"), r.get("workload_bytes", 0),
             (r.get("process_cpu_nanos") or 0) / 1e6, (r.get("wall_nanos") or 0) / 1e6,
             (r.get("bytes_per_cpu_second") or 0) / 1e6, r.get("append_commands"),
             r.get("published_frames"), fmt_ns(r.get("metrics_snapshot_nanos_wall")),
             fmt_ns(r.get("metrics_read_nanos_wall")), fmt_ns(r.get("metrics_append_nanos_wall")),
             (r.get("transcript_sha256") or "")[:12]))


def fmt_ns(v):
    if v is None or v < 0:
        return "n/a"
    return "%.2f" % (v / 1e6)


def run_block(args, build_dir, jsonl, meta, sequence, workload, warmup):
    """Run one serial block; returns the list of bench results."""
    results = []
    for idx, layer in enumerate(sequence):
        run_index = len(meta["runs"])
        harness_args = ["mode=" + layer, "label=%s-%d" % (meta["tag"], run_index),
                        "workload=" + workload, "warmup=" + warmup,
                        "cpuLib=" + os.path.join(build_dir, "lib", "libartcpuclock.so"),
                        "frameBytes=" + str(args.frame_bytes),
                        "columns=" + str(args.columns), "rows=" + str(args.rows),
                        "transcriptRows=" + str(args.transcript_rows),
                        "jit=" + ("true" if args.jit else "false")]
        rec = run_art(args, build_dir, harness_args, args.timeout)
        rec.update({"run_index": run_index, "layer": layer, "started_at": time.time()})
        meta["runs"].append({"run_index": run_index, "layer": layer, "rc": rec["rc"],
                             "secs": rec["secs"], "argv": rec["argv"]})
        record(jsonl, {"kind": "bench", "meta": meta["header"], "run": rec})
        print_run("%s#%d" % (layer, run_index), rec)
        if rec["rc"] != 0 or rec["result"] is None:
            raise SystemExit("ART run failed (layer %s rc=%d): %s" % (layer, rec["rc"], rec["stderr_tail"][:800]))
        validate_bench(rec, layer, args, meta["header"]["workload_sha256"])
        results.append(rec["result"])
    return results


def run_cache(args, build_dir, jsonl, meta, label):
    rec = run_art(args, build_dir, ["mode=C", "label=" + label,
                                    "columns=" + str(args.columns), "rows=" + str(args.rows),
                                    "transcriptRows=" + str(args.transcript_rows)], args.timeout)
    record(jsonl, {"kind": "cache", "meta": meta["header"], "run": rec})
    r = rec["result"]
    if rec["rc"] != 0 or r is None:
        raise SystemExit("cache check failed rc=%d: %s" % (rec["rc"], rec["stderr_tail"][:800]))
    print("C\t%s\treused=%d\tnew=%d\tcopied_utf16=%d\tcopied_bytes=%d\tcontent_match=%s\texpect_ok=%s\timmutability_mismatches=%d"
          % (label, r["total_reused_rows"], r["total_new_rows"], r["total_copied_utf16_chars"],
             r["total_copied_bytes"], r["all_content_matches_fresh_copy"], r["all_expectations_ok"],
             r["immutability_mismatches"]))
    validate_cache(rec)
    for s in r["scenarios"]:
        print("C.scenario\t%-20s\treused=%2d\tnew=%2d\texpected_new=%2d\tutf16=%5d\tstyleB=%5d\tstartsB=%5d\t"
              "reuse_ns=%7d\tfresh_ns=%7d\tmatch=%s\tok=%s"
              % (s["name"], s["reused_rows"], s["new_rows"], s["expected_new_rows"],
                 s["copied_utf16_chars"], s["copied_style_bytes"], s["copied_column_starts_bytes"],
                 s["reuse_capture_nanos_wall"], s["fresh_copy_nanos_wall"],
                 s["content_matches_fresh_copy"], s["expect_ok"]))
    return r


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--repo", default=REPO_DEFAULT)
    ap.add_argument("--rev", default=DEFAULT_REV)
    ap.add_argument("--build-dir", default=None, help="new/empty owned output; default unique TMPDIR directory")
    ap.add_argument("--mode", choices=["build", "calibrate", "measure"], default="calibrate")
    ap.add_argument("--workload-bytes", type=int, default=1 << 20)
    ap.add_argument("--warmup-bytes", type=int, default=64 << 10)
    ap.add_argument("--frame-bytes", type=int, default=4096)
    ap.add_argument("--columns", type=int, default=80)
    ap.add_argument("--rows", type=int, default=24)
    ap.add_argument("--transcript-rows", type=int, default=2000)
    ap.add_argument("--jit", action="store_true", help="enable JIT (default: -Xusejit:false)")
    ap.add_argument("--blocks", type=int, default=1, help="ABBA+AA blocks for --mode measure")
    ap.add_argument("--timeout", type=int, default=180, help="per-ART-process timeout seconds")
    args = ap.parse_args()

    if args.workload_bytes > (2 << 20) and args.mode != "measure":
        raise SystemExit("refusing >2 MiB in %s mode; use --mode measure for formal runs" % args.mode)

    if args.blocks < 1 or args.frame_bytes < 1 or args.workload_bytes < 1 or args.warmup_bytes < 1:
        raise SystemExit("blocks and byte lengths must be positive")
    rev_requested = args.rev
    rev_resolved = git(args.repo, "rev-parse", "--verify", args.rev + "^{commit}").strip()
    args.rev = rev_resolved
    if args.build_dir is None:
        args.build_dir = tempfile.mkdtemp(prefix="termux-art-perf-", dir=os.environ.get("TMPDIR"))
    else:
        args.build_dir = os.path.abspath(os.path.expanduser(args.build_dir))
        if os.path.islink(args.build_dir) or (os.path.exists(args.build_dir) and
                (not os.path.isdir(args.build_dir) or os.listdir(args.build_dir))):
            raise SystemExit("build-dir must be new or empty; old evidence is never overwritten")
    print("OUTPUT=" + args.build_dir, flush=True)
    build_dir = build(args)
    work, work_sha = ensure_workload(build_dir, "workload.bin", args.workload_bytes, 20261031)
    warm, warm_sha = ensure_workload(build_dir, "warmup.bin", args.warmup_bytes, 20261032)

    header = {
        "formal_measurement": args.mode == "measure",
        "mode": args.mode,
        "repo": args.repo,
        "rev_requested": rev_requested,
        "rev_resolved": rev_resolved,
        "art": DALVIKVM,
        "art_args": ("-Xusejit:false " if not args.jit else "") + "-Xnoimage-dex2oat -Xallowinmemorycompilation",
        "jit": args.jit,
        "boot_jars": BOOT_JARS,
        "workload": work,
        "workload_sha256": work_sha,
        "workload_bytes": args.workload_bytes,
        "warmup": warm,
        "warmup_sha256": warm_sha,
        "frame_bytes": args.frame_bytes,
        "worker_queue_bytes": 65536, "worker_batch_bytes": 32768, "worker_receive_bytes": 65536,
        "columns": args.columns,
        "rows": args.rows,
        "transcript_rows": args.transcript_rows,
        "dex_sha256": sha256(os.path.join(build_dir, "dex", "classes.dex")),
        "note": ("bare ART with JIT disabled and -Xnoimage-dex2oat: not an installed-app AOT/JIT "
                 "form; do not extrapolate online/device speed from these numbers"),
    }
    tag = time.strftime("%Y%m%d-%H%M%S")
    jsonl = os.path.join(build_dir, "runs-%s-%s.jsonl" % (args.mode, tag))
    meta = {"header": header, "tag": args.mode, "runs": []}

    print("META\trev=%s\tsha=%s\tbytes=%d\tframes=%d\tjit=%s"
          % (rev_resolved[:12], work_sha[:16], args.workload_bytes,
             (args.workload_bytes + args.frame_bytes - 1) // args.frame_bytes, args.jit))

    if args.mode == "build":
        print("BUILD_ONLY\trev=%s\tdex=%s" % (rev_resolved[:12], os.path.join(build_dir, "dex", "classes.dex")))
        return

    if args.mode == "calibrate":
        a = run_block(args, build_dir, jsonl, meta, ["A"], work, warm)
        b = run_block(args, build_dir, jsonl, meta, ["B"], work, warm)
        cache = run_cache(args, build_dir, jsonl, meta, "calibrate-C")
        checks = {
            "transcript_A_eq_B": a[0]["transcript_sha256"] == b[0]["transcript_sha256"],
            "B_input_bytes_complete": b[0]["metrics_input_bytes"] == args.workload_bytes,
            "B_published_frames_positive": b[0]["published_frames"] > 0,
            "B_consumed_frames_positive": b[0]["frames_consumed"] > 0,
            "cpu_clock_is_jni": str(b[0]["cpu_source"]).startswith("jni:"),
            "cache_content_match": cache["all_content_matches_fresh_copy"],
            "cache_expectations_ok": cache["all_expectations_ok"],
            "cache_immutability_ok": cache["immutability_mismatches"] == 0,
        }
        for k, v in checks.items():
            print("CHECK\t%s\t%s" % (k, "PASS" if v else "FAIL"))
        meta["checks"] = checks
        meta["calibration_label"] = "NOT a formal measurement (single bounded pass)"
        print("CALIBRATION_ONLY\tform this run is functional calibration, not formal throughput measurement")
        print("JSONL\t" + jsonl)
        if not all(checks.values()):
            raise SystemExit("calibration checks failed")
        return

    # measure: ABBA + AA placebo, strictly serial, several blocks.
    blocks = []
    for block in range(args.blocks):
        seq = ["A", "B", "B", "A", "A", "A"]
        res = run_block(args, build_dir, jsonl, meta, seq, work, warm)
        block_rec = {"block": block, "sequence": seq,
                     "cpu_nanos": [r["process_cpu_nanos"] for r in res],
                     "wall_nanos": [r["wall_nanos"] for r in res],
                     "transcript_sha_equal": len({r["transcript_sha256"] for r in res}) == 1}
        if not block_rec["transcript_sha_equal"]:
            raise SystemExit("ABBA/AA block produced different final transcripts")
        blocks.append(block_rec)
        print("BLOCK\t%d\t%s\tsha_equal=%s" % (block, seq, block_rec["transcript_sha_equal"]))
    run_cache(args, build_dir, jsonl, meta, "measure-C")
    meta["blocks"] = blocks
    record(jsonl, {"kind": "meta", "meta": header, "blocks": blocks})
    print("JSONL\t" + jsonl)


if __name__ == "__main__":
    main()
