#!/usr/bin/env python3
"""Parser candidate lab: baseline vs bulk-ASCII TerminalEmulatorCand on real ART.

Freeze terminal-emulator sources at the pinned rev, build a dex containing the
baseline plus the renamed candidate copy, and run ParserLegs on app_process64.
Gates: transcript + cursor + full production step-counter snapshot must match
between implementations (equiv), then ABBA process-CPU of append (measure).
"""
import argparse, hashlib, json, os, re, subprocess, time
from pathlib import Path

import candidate_parser

HERE = Path(__file__).resolve().parent
RENDER_LAB = HERE.parent / 'local-art-render'
HOME = Path.home()
ANDROID = HOME / 'android-sdk/platforms/android-36/android.jar'
D8 = HOME / 'android-sdk/build-tools/35.0.0/lib/d8.jar'
ANN = next((HOME / '.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation/1.3.0').rglob('*.jar'))
DEFAULT_REV = '0b5e92864888b5c960b013d6a72bf48b7353d157'
EMU_DIR = 'terminal-emulator/src/main/java/com/termux/terminal'
EMU_REL = EMU_DIR + '/TerminalEmulator.java'


def git(repo, *args):
    env = dict(os.environ, GIT_NO_LAZY_FETCH='1')
    return subprocess.check_output(['git', '-C', repo, *args], env=env)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--out', type=Path, required=True)
    ap.add_argument('--rev', default=DEFAULT_REV)
    ap.add_argument('--mb', type=int, default=4)
    ap.add_argument('--rounds', type=int, default=4)
    a = ap.parse_args()
    out = a.out.resolve(); out.mkdir(parents=True, exist_ok=False)
    repo = str(HERE.parents[1])

    # JNI clock, same source as the render lab.
    libdir = out / 'lib'; libdir.mkdir()
    lib = libdir / 'libartcpuclock.so'
    jdk = Path(os.environ.get('JAVA_HOME', '/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk'))
    rc = subprocess.call(['clang', '-shared', '-fPIC', '-O2', '-I' + str(jdk / 'include'),
                          '-I' + str(jdk / 'include/linux'), str(RENDER_LAB / 'jni/art_cpu_clock.c'),
                          '-o', str(lib)])
    assert rc == 0 and lib.exists(), 'jni clock build failed'

    frozen = out / 'frozen'; frozen.mkdir()
    manifest = {}
    paths = git(repo, 'ls-tree', '-r', '--name-only', a.rev, '--', EMU_DIR).decode().splitlines()
    for rel in [p for p in paths if p.endswith('.java')]:
        data = git(repo, 'show', f'{a.rev}:{rel}')
        q = frozen / rel; q.parent.mkdir(parents=True, exist_ok=True); q.write_bytes(data)
        manifest[rel] = hashlib.sha256(data).hexdigest()
    # Candidate copy: renamed TerminalEmulator with the bulk fast path.
    base_src = (frozen / EMU_REL).read_text()
    cand_src, cand_steps = candidate_parser.apply_bulk_ascii(base_src, 'TerminalEmulatorCand')
    broken_src, _ = candidate_parser.apply_bulk_ascii(base_src, 'TerminalEmulatorCandBroken')
    broken_src, broken_steps = candidate_parser.break_counter_parity(broken_src)
    for name, body in (('TerminalEmulatorCand', cand_src), ('TerminalEmulatorCandBroken', broken_src)):
        q = frozen / EMU_DIR / (name + '.java'); q.write_text(body)
        manifest[EMU_DIR + '/' + name + '.java'] = hashlib.sha256(body.encode()).hexdigest()
        (out / 'logs').mkdir(exist_ok=True)
        (out / 'logs' / (name + '.java')).write_text(body)
    (out / 'SOURCE-MANIFEST.json').write_text(json.dumps({'rev': a.rev, 'files': manifest,
        'candidate_steps': cand_steps, 'broken_steps': broken_steps}, indent=1) + '\n')

    harness = out / 'harness'; harness.mkdir()
    for extra in ('ParserLegs.java', 'ProcCpu.java'):
        src = (HERE / 'java/com/termux/terminal' / extra) if (HERE / 'java/com/termux/terminal' / extra).exists() \
            else RENDER_LAB / 'java/com/termux/terminal/ProcCpu.java'
        (harness / extra).write_bytes(src.read_bytes())

    classes = out / 'classes'; classes.mkdir()
    sources = sorted(str(p) for p in frozen.rglob('*.java')) + sorted(str(p) for p in harness.rglob('*.java'))
    r = subprocess.run(['javac', '--release', '8', '-encoding', 'UTF-8',
                        '-cp', str(ANDROID) + os.pathsep + str(ANN), '-d', str(classes), *sources],
                       capture_output=True, text=True)
    (out / 'javac.log').write_text(r.stdout + r.stderr)
    if r.returncode: raise SystemExit('javac failed, see ' + str(out / 'javac.log'))
    dex = out / 'dex'; dex.mkdir()
    r = subprocess.run(['java', '-cp', str(D8), 'com.android.tools.r8.D8', '--min-api', '26',
                        '--lib', str(ANDROID), '--classpath', str(ANN), '--output', str(dex),
                        *sorted(str(p) for p in classes.rglob('*.class'))], capture_output=True, text=True)
    (out / 'd8.log').write_text(r.stdout + r.stderr)
    if r.returncode: raise SystemExit('d8 failed, see ' + str(out / 'd8.log'))
    dexfile = dex / 'classes.dex'; dexfile.chmod(0o444)

    env = dict(os.environ)
    for k in ('LD_PRELOAD', 'LD_LIBRARY_PATH', 'CLASSPATH'): env.pop(k, None)
    env['CLASSPATH'] = str(dexfile)
    env.setdefault('ANDROID_DATA', '/data/data/com.termux/files')
    results = {}
    for workload in ('ascii', 'cjk', 'csi'):
        for mode in ('equiv', 'measure'):
            argv = ['/system/bin/app_process64', '/system/bin', 'com.termux.terminal.ParserLegs',
                    mode, workload, str(a.mb), str(a.rounds), str(lib)]
            st = time.monotonic()
            p = subprocess.run(argv, env=env, capture_output=True, text=True, timeout=300)
            logname = f'{mode}_{workload}'
            (out / 'logs').mkdir(exist_ok=True)
            (out / 'logs' / (logname + '.log')).write_text(p.stdout + ('\n--- stderr ---\n' + p.stderr if p.stderr else ''))
            results[logname] = {'rc': p.returncode, 'seconds': round(time.monotonic() - st, 2),
                                'stdout_tail': p.stdout.splitlines()[-6:]}
            print(logname, 'rc', p.returncode, flush=True)

    summary = {'schema': 'local-art-parser/1', 'rev': a.rev, 'mb': a.mb, 'rounds': a.rounds,
               'dex_sha256': hashlib.sha256(dexfile.read_bytes()).hexdigest(), 'results': results,
               'boundary': 'bare ART, real framework; not installed-App or performance acceptance'}
    (out / 'SUMMARY.json').write_text(json.dumps(summary, ensure_ascii=False, indent=1) + '\n')
    print(json.dumps({'summary': str(out / 'SUMMARY.json')}))


if __name__ == '__main__':
    main()
