#!/usr/bin/env python3
"""Offscreen HardwareRenderer/GPU pixel-readback contract for the real Termux TerminalRenderer.

Builds, from a pinned git revision and without touching the worktree:

  * the terminal-emulator sources + the terminal-view rendering subset
    (TerminalRenderer / TerminalRenderFrame / TerminalRowSkipPolicy /
    TerminalRenderStepMetrics),
  * the harness GpuTerminalContract + the tiny GpuPilot smoke,
  * one DEX (javac --release 8 -> D8 --min-api 26, chmod 0444).

then runs it on the real ART/framework runtime via /system/bin/app_process64
with the ambient environment minus LD_PRELOAD/LD_LIBRARY_PATH.

No Activity, no ViewRootImpl, no SurfaceControl, no APK install, no root, and no
interaction with a running com.termux process. The only output surface is an
ImageReader's producer Surface; nothing is presented to the display.

Usage:
    ./run.py                 # full contract, writes result.json
    ./run.py --frames 3      # frame count for the production frame set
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
REPO = Path(__file__).resolve().parents[2]
HEAD_REV = "4e29b7f9"
PROD_REF = "0b5e92864888b5c960b013d6a72bf48b7353d157"
EMU_DIR = "terminal-emulator/src/main/java/com/termux/terminal"
VIEW_FILES = [
    "terminal-view/src/main/java/com/termux/view/TerminalRenderer.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRenderFrame.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRowSkipPolicy.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRenderStepMetrics.java",
]
APP_PROCESS = "/system/bin/app_process64"
HARNESS = "com.termux.terminal.GpuTerminalContract"
PILOT = "com.termux.terminal.GpuPilot"
D8 = Path.home() / "android-sdk" / "build-tools" / "35.0.0" / "lib" / "d8.jar"
ANDROID_JAR = Path.home() / "android-sdk" / "platforms" / "android-36" / "android.jar"
ANNOTATION_JAR = (Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1"
                  / "androidx.annotation" / "annotation" / "1.3.0")


def run(cmd, cwd=None, timeout=600):
    t0 = time.time()
    p = subprocess.run(cmd, cwd=str(cwd) if cwd else None, stdout=subprocess.PIPE,
                       stderr=subprocess.PIPE, timeout=timeout)
    return (p.returncode, p.stdout.decode("utf-8", "replace"),
            p.stderr.decode("utf-8", "replace"), time.time() - t0)


def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def git(*args):
    rc, out, err, _ = run(["git", "-C", str(REPO)] + list(args))
    if rc != 0:
        raise SystemExit("git %s failed: %s" % (" ".join(args), err.strip()[:400]))
    return out


def freeze(rev, dest_root):
    paths = [p for p in git("ls-tree", "-r", "--name-only", rev, EMU_DIR).splitlines()
             if p.endswith(".java")]
    paths.extend(VIEW_FILES)
    manifest = []
    for rel in paths:
        rc, out, err, _ = run(["git", "-C", str(REPO), "show", "%s:%s" % (rev, rel)])
        if rc != 0 or not out:
            raise SystemExit("git show %s:%s failed: %s" % (rev, rel, err.strip()[:300]))
        dst = dest_root / rel
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_text(out)
        os.chmod(dst, 0o444)
        manifest.append({"path": rel, "bytes": len(out.encode()),
                         "sha256": hashlib.sha256(out.encode()).hexdigest()})
    return manifest


def build(out):
    build_dir = out / "build"
    build_dir.mkdir(parents=True, exist_ok=False)
    frozen = build_dir / "frozen"
    manifest = freeze(PROD_REF, frozen)
    (out / "frozen-manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")

    classes = build_dir / "classes"
    classes.mkdir(parents=True, exist_ok=True)
    sources = sorted(str(p) for p in frozen.rglob("*.java"))
    driver = build_dir / "driver"
    shutil.copytree(HERE / "java", driver)
    sources += sorted(str(p) for p in driver.rglob("*.java"))
    (out / "driver-bindings.json").write_text(json.dumps({str(p.relative_to(driver)): sha_file(p) for p in driver.rglob("*.java")}, indent=2) + "\n")
    cp = str(ANDROID_JAR)
    if ANNOTATION_JAR.is_dir():
        jars = list(ANNOTATION_JAR.rglob("*.jar"))
        if jars:
            cp += os.pathsep + str(jars[0])
    cmd = ["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
           "-cp", cp, "-d", str(classes)] + sources
    rc, so, se, secs = run(cmd)
    (out / "javac.log").write_text("$ %s\nrc=%d\n%s\n%s\n" % (" ".join(cmd), rc, so, se))
    if rc != 0:
        raise SystemExit("javac failed rc=%d:\n%s" % (rc, se[-3000:]))

    dex_dir = build_dir / "dex"
    dex_dir.mkdir(parents=True, exist_ok=True)
    class_files = sorted(str(p) for p in classes.rglob("*.class"))
    cmd = ["java", "-cp", str(D8), "com.android.tools.r8.D8", "--min-api", "26",
           "--lib", str(ANDROID_JAR), "--output", str(dex_dir)] + class_files
    rc, so, se, secs = run(cmd)
    (out / "d8.log").write_text("$ %s\nrc=%d\n%s\n%s\n" % (" ".join(cmd), rc, so, se))
    if rc != 0:
        raise SystemExit("D8 failed rc=%d:\n%s" % (rc, se[-3000:]))
    dex = dex_dir / "classes.dex"
    os.chmod(dex, 0o444)
    return {
        "frozen_rev": PROD_REF,
        "frozen_files": len(manifest),
        "javac_sources": len(sources),
        "javac_seconds": round(secs, 2),
        "dex": str(dex),
        "dex_sha256": sha_file(dex),
        "dex_bytes": dex.stat().st_size,
        "android_jar": str(ANDROID_JAR),
        "d8": str(D8),
    }


def harness(dex, args, label, out):
    runtime_dir = out / ("runtime-" + label)
    (runtime_dir / "android-data/dalvik-cache").mkdir(parents=True)
    (runtime_dir / "tmp").mkdir()
    env = dict(os.environ)
    for key in ("LD_PRELOAD", "LD_LIBRARY_PATH", "CLASSPATH"):
        env.pop(key, None)
    env.update(CLASSPATH=str(dex), ANDROID_DATA=str(runtime_dir / "android-data"), TMPDIR=str(runtime_dir / "tmp"))
    argv = [APP_PROCESS, "-Djava.io.tmpdir=" + str(runtime_dir / "tmp"), "/system/bin"] + args
    t0 = time.monotonic()
    p = subprocess.run(argv, cwd=REPO, env=env, stdin=subprocess.DEVNULL, capture_output=True, timeout=60)
    rc, so, se, secs = p.returncode, p.stdout.decode("utf-8", "replace"), p.stderr.decode("utf-8", "replace"), time.monotonic() - t0
    log = out / (label + ".log")
    log.write_text("$ %s\nrc=%d\nseconds=%.3f\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                   % (" ".join(argv), rc, secs, so, se))
    return {"label": label, "argv": argv, "rc": rc, "seconds": round(secs, 3),
            "stdout": so, "stderr": se, "log": str(log)}


def records(text):
    rows = []
    for line in text.splitlines():
        parts = line.split("\t")
        if not parts:
            continue
        row = {"_tag": parts[0]}
        for tok in parts[1:]:
            if "=" in tok:
                k, v = tok.split("=", 1)
                row[k] = v
            else:
                row.setdefault("_args", []).append(tok)
        rows.append(row)
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--frames", type=int, default=3)
    ap.add_argument("--out", default=None)
    ap.add_argument("--no-glinfo", action="store_true")
    args = ap.parse_args()

    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = Path(args.out) if args.out else (HERE / "evidence" / stamp)
    out.mkdir(parents=True, exist_ok=False)

    head = git("rev-parse", "HEAD").strip()
    prod = git("rev-parse", PROD_REF).strip()
    renderer_blob = git("rev-parse", PROD_REF + ":" + VIEW_FILES[0]).strip()
    head_blob = git("rev-parse", head + ":" + VIEW_FILES[0]).strip()

    build_rec = build(out)
    identity = harness(build_rec["dex"], [PILOT, "runtime"], "00_identity", out)
    gl = None
    if not args.no_glinfo:
        gl = harness(build_rec["dex"], [PILOT, "glinfo"], "01_glinfo", out)
    pilot = harness(build_rec["dex"], [PILOT, "pilot"], "02_pilot", out)
    contract = harness(build_rec["dex"], [HARNESS, "--frames", str(args.frames)],
                      "03_contract", out)

    gates = []
    for line in contract["stdout"].splitlines():
        if line.startswith("GATE\t"):
            d = {}
            for tok in line.split("\t")[1:]:
                if "=" in tok:
                    k, v = tok.split("=", 1)
                    d[k] = v
            gates.append(d)
    blocked = [l for l in contract["stdout"].splitlines() if l.startswith("BLOCKED\t")]

    expected = ['hw_surface_available', 'recording_canvas_hardware', 'sync_and_draw_ok', 'production_renderer_executed', 'production_ink_present', 'production_glyph_marker', 'negctl_production_glyph_absence', 'glyph_oracle_selftest', 'redraw_same_frame_identical', 'held_snapshot_immutable', 'selection_overlay_scoped', 'cursor_overlay_scoped', 'negctl_blank_frame_rejected', 'pilot_glyph_ink', 'negctl_no_draw_rejected', 'size_change_100x30', 'surface_replacement', 'post_switch_redraw', 'old_reader_close_isolated', 'imagereader_stride']
    complete = ([g.get("name") for g in gates] == expected
                and len(set(g.get("name") for g in gates)) == len(expected)
                and contract["stdout"].count("RESULT\tPASS") == 1
                and "GATES\tfailures=0" in contract["stdout"]
                and sum(line.startswith("RUNTIME\t") for line in contract["stdout"].splitlines()) == 1
                and identity["rc"] == 0 and pilot["rc"] == 0)

    result = {
        "schema": "termux-gpu-offscreen-contract/1",
        "generated_utc": stamp,
        "scope": {
            "what": "Offscreen HardwareRenderer(RenderNode) -> ImageReader.Surface -> GPU readback "
                    "driving the real TerminalRenderer.render(TerminalRenderFrame, Canvas).",
            "not": ["software Bitmap canvas", "present-to-screen / vsync", "com.termux app install or attach",
                    "root", "SurfaceControl", "performance claim", "race-freedom claim"],
            "display_side_effects": "none: producer surface of an ImageReader only",
        },
        "repo": {
            "path": str(REPO),
            "head": head,
            "head_matches_expected": head.startswith(HEAD_REV),
            "production_ref": prod,
            "renderer_blob_prod": renderer_blob,
            "renderer_blob_head": head_blob,
            "renderer_blob_equal": renderer_blob == head_blob,
        },
        "build": build_rec,
        "runs": {
            "identity": {"rc": identity["rc"], "log": identity["log"]},
            "glinfo": None if gl is None else {"rc": gl["rc"], "log": gl["log"]},
            "pilot": {"rc": pilot["rc"], "log": pilot["log"]},
            "contract": {"rc": contract["rc"], "seconds": contract["seconds"],
                         "log": contract["log"]},
        },
        "identity_records": records(identity["stdout"]),
        "gl_records": records(gl["stdout"]) if gl else [],
        "pilot_records": records(pilot["stdout"]),
        "contract_records": records(contract["stdout"]),
        "gates": gates,
        "complete_roster": complete,
        "expected_gates": expected,
        "gate_summary": {
            "total": len(gates),
            "passed": sum(1 for g in gates if g.get("result") == "PASS"),
            "failed": sum(1 for g in gates if g.get("result") == "FAIL"),
        },
        "blocked": blocked,
        "verdict": ("BLOCKED" if contract["rc"] == 5 else
                    ("PASS" if complete and contract["rc"] == 0 and gates and
                     all(g.get("result") == "PASS" for g in gates) else "FAIL")),
        "exit_codes": {"identity": identity["rc"], "pilot": pilot["rc"],
                       "glinfo": None if gl is None else gl["rc"], "contract": contract["rc"]},
    }
    (out / "result.json").write_text(json.dumps(result, indent=2) + "\n")

    print("VERDICT\t%s" % result["verdict"])
    print("BUILD\tdex=%s\tbytes=%d\tsources=%d" %
          (build_rec["dex_sha256"][:16], build_rec["dex_bytes"], build_rec["javac_sources"]))
    print("HEAD\t%s\tprod=%s\trenderer_blob_equal=%s" %
          (head[:12], prod[:12], result["repo"]["renderer_blob_equal"]))
    for g in gates:
        print("GATE\t%s\t%s\t%s" % (g.get("name"), g.get("result"), g.get("_args", "")))
    for b in blocked:
        print(b)
    print("EVIDENCE\t%s" % out)
    return 0 if result["verdict"] == "PASS" else (5 if result["verdict"] == "BLOCKED" else 3)


if __name__ == "__main__":
    sys.exit(main())
