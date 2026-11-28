#!/usr/bin/env python3
"""Cross-fork legacy-renderer CPU comparison on the real ART runtime.

Per fork: freeze terminal-emulator sources + TerminalRenderer.java from the
pinned git ref (GIT_NO_LAZY_FETCH=1, hard fail on missing objects), compile with
javac --release 8 + D8, and run ForkRenderBench on /system/bin/app_process64.

Gates: per-fork pixel determinism across passes; at the lab's 80x24/48-frame
shape the input bytes must equal the local-art-render `full` workload SHA-256.

Modes: sequential (default, --passes per call per fork) or --interleave-rounds N
(round-robin one call per fork per round, alternating order — drift-resistant
cross-process comparison on a shared device).
"""
import argparse, hashlib, json, os, re, subprocess, time
from pathlib import Path

HERE = Path(__file__).resolve().parent
HOME = Path.home()
ANDROID = HOME / 'android-sdk/platforms/android-36/android.jar'
D8 = HOME / 'android-sdk/build-tools/35.0.0/lib/d8.jar'
ANN = next((HOME / '.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation/1.3.0').rglob('*.jar'))
LAB_FULL_SHA256 = '61f1d347615ae52158fe6dcc8e7bb1d0ff095af3d7e6a38d3414a31c00bc633b'
EMU_DIR = 'terminal-emulator/src/main/java/com/termux/terminal'
RENDERER = 'terminal-view/src/main/java/com/termux/view/TerminalRenderer.java'

FORKS = {
    'official': ('/data/data/com.termux/files/home/terminal-race-audit-20261102/third-party/repos/_upstream',
                 '8629e632fcb95da272221be327db653fb24befe9'),
    'nik': ('/data/data/com.termux/files/home/terminal-race-audit-20261102/third-party/repos/NIK2703__termux-enhanced',
            '854a290bf0b24ce4a0a4c76650ca4874f6d5ce40'),
    'enhanced-classic': ('/data/data/com.termux/files/home/terminal-race-audit-20261102/third-party/extra-repos/gr1ksdev__TermuxEnhancedGhostty',
                         '63d428e355d7e802b010d0846faae2150705df67'),
    'hwd': ('/data/data/com.termux/files/home/terminal-race-thread-tests-20261102/hwd/repo',
            '8b99d7c72c30e30b990af2ee635733eb634e5182'),
    'ours': ('/data/data/com.termux/files/home/fix/termux-beta-local-art',
             '0b5e92864888b5c960b013d6a72bf48b7353d157'),
}
OURS_EXTRA_VIEW = [
    'terminal-view/src/main/java/com/termux/view/TerminalRenderFrame.java',
    'terminal-view/src/main/java/com/termux/view/TerminalRowSkipPolicy.java',
    'terminal-view/src/main/java/com/termux/view/TerminalRenderStepMetrics.java',
]


def digest(p): return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def git(repo, *args):
    env = dict(os.environ, GIT_NO_LAZY_FETCH='1')
    return subprocess.check_output(['git', '-C', repo, *args], env=env)


def mock_output_source(terminal_output_src):
    methods = re.findall(r'public abstract [\w<>\[\], ]+? (\w+)\(([^)]*)\)', terminal_output_src)
    lines = ['package com.termux.terminal;', 'public class MockOutput extends TerminalOutput {']
    for name, params in methods:
        ptypes = [p.strip().split()[-2] + ' ' + p.strip().split()[-1] for p in params.split(',') if p.strip()]
        lines.append(f'    @Override public void {name}({", ".join(ptypes)}) {{ }}')
    lines.append('}')
    return '\n'.join(lines) + '\n'


def build_fork(name, repo, ref, out):
    fdir = out / name; fdir.mkdir()
    frozen = fdir / 'frozen'; frozen.mkdir()
    manifest = {}
    paths = git(repo, 'ls-tree', '-r', '--name-only', ref, '--', EMU_DIR).decode().splitlines()
    paths = [p for p in paths if p.endswith('.java')] + [RENDERER]
    if name == 'ours':
        paths += OURS_EXTRA_VIEW
    for rel in paths:
        data = git(repo, 'show', f'{ref}:{rel}')
        q = frozen / rel; q.parent.mkdir(parents=True, exist_ok=True); q.write_bytes(data)
        manifest[rel] = hashlib.sha256(data).hexdigest()
    to_src = (frozen / EMU_DIR / 'TerminalOutput.java').read_text()
    mock = fdir / 'MockOutput.java'; mock.write_text(mock_output_source(to_src))
    harness_dir = fdir / 'harness'; harness_dir.mkdir()
    for extra in ('ForkRenderBench.java', 'ProcCpu.java'):
        (harness_dir / extra).write_bytes((HERE / 'java/com/termux/terminal' / extra).read_bytes())
    classes = fdir / 'classes'; classes.mkdir()
    sources = sorted(frozen.rglob('*.java')) + [mock, harness_dir / 'ForkRenderBench.java', harness_dir / 'ProcCpu.java']
    rc = subprocess.call(['javac', '--release', '8', '-encoding', 'UTF-8',
                          '-cp', str(ANDROID) + os.pathsep + str(ANN), '-d', str(classes), *map(str, sources)],
                         stdout=(fdir / 'javac.stdout').open('wb'), stderr=(fdir / 'javac.stderr').open('wb'))
    if rc != 0:
        return {'status': 'COMPILE_FAILED', 'stderr': (fdir / 'javac.stderr').read_text()[-2000:]}
    dex = fdir / 'dex'; dex.mkdir()
    rc = subprocess.call(['java', '-cp', str(D8), 'com.android.tools.r8.D8', '--min-api', '26',
                          '--lib', str(ANDROID), '--output', str(dex), *map(str, sorted(classes.rglob('*.class')))],
                         stdout=(fdir / 'd8.stdout').open('wb'), stderr=(fdir / 'd8.stderr').open('wb'))
    assert rc == 0, name + ' d8 failed'
    dexfile = dex / 'classes.dex'; dexfile.chmod(0o444)
    return {'status': 'BUILT', 'dexfile': dexfile, 'fdir': fdir,
            'source_manifest': manifest, 'dex_sha256': digest(dexfile)}


def run_fork(built, name, lib, frames, passes, cols, rows, suffix):
    fdir = built['fdir']
    env = dict(os.environ)
    for k in ('LD_PRELOAD', 'LD_LIBRARY_PATH', 'CLASSPATH'):
        env.pop(k, None)
    env['CLASSPATH'] = str(built['dexfile'])
    argv = ['/system/bin/app_process64', '/system/bin', 'com.termux.terminal.ForkRenderBench',
            '--frames', str(frames), '--passes', str(passes), '--cpu-lib', str(lib)]
    if cols: argv += ['--cols', str(cols)]
    if rows: argv += ['--rows', str(rows)]
    st = time.monotonic()
    p = subprocess.run(argv, env=env, text=True, capture_output=True, timeout=240)
    (fdir / f'art{suffix}.stdout').write_text(p.stdout); (fdir / f'art{suffix}.stderr').write_text(p.stderr)
    rec = {'rc': p.returncode, 'seconds': time.monotonic() - st}
    m = re.search(r'^WORKLOAD frames=(\d+) bytes=(\d+) sha256=(\w+)$', p.stdout, re.M)
    if m:
        rec['workload'] = {'frames': int(m.group(1)), 'bytes': int(m.group(2)), 'sha256': m.group(3),
                           'input_matches_lab_full': m.group(3) == LAB_FULL_SHA256}
    for line in p.stdout.splitlines():
        if line.startswith('OBS '):
            k, _, v = line[4:].partition('=')
            rec.setdefault('obs', {})[k] = v
        elif line.startswith('GATE determinism='):
            rec['determinism'] = 'PASS' in line
        elif line.startswith('RESULT '):
            rec['result'] = line.split()[-1]
    m = re.search(r'median_render_only_nanos=(\d+)', p.stdout)
    if m:
        rec['render_only_nanos'] = int(m.group(1))
    return rec


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--out', type=Path, required=True)
    ap.add_argument('--frames', type=int, default=48)
    ap.add_argument('--passes', type=int, default=3)
    ap.add_argument('--cols', type=int, default=None)
    ap.add_argument('--rows', type=int, default=None)
    ap.add_argument('--only', default=None)
    ap.add_argument('--interleave-rounds', type=int, default=0)
    a = ap.parse_args()
    out = a.out.resolve(); out.mkdir(parents=True, exist_ok=False)

    libdir = out / 'lib'; libdir.mkdir()
    lib = libdir / 'libforkcpu.so'
    jdk = Path(os.environ.get('JAVA_HOME', '/data/data/com.termux/files/usr/lib/jvm/java-21-openjdk'))
    rc = subprocess.call(['clang', '-shared', '-fPIC', '-O2', '-I' + str(jdk / 'include'),
                          '-I' + str(jdk / 'include/linux'), str(HERE / 'art_cpu_clock.c'), '-o', str(lib)],
                         stdout=(out / 'clang.stdout').open('wb'), stderr=(out / 'clang.stderr').open('wb'))
    assert rc == 0 and lib.exists(), 'jni clock build failed'

    wanted = [n for n in FORKS if not a.only or n in a.only.split(',')]
    built = {}
    results = {}
    for name in wanted:
        b = build_fork(name, *FORKS[name], out)
        if b['status'] != 'BUILT':
            results[name] = b
            continue
        built[name] = b
        results[name] = {k: b[k] for k in ('source_manifest', 'dex_sha256')}
        results[name]['status'] = 'BUILT'
        print('built', name, flush=True)

    if a.interleave_rounds > 0:
        rounds = []
        for r in range(a.interleave_rounds):
            order = list(built) if r % 2 == 0 else list(reversed(list(built)))
            row = {}
            for name in order:
                rec = run_fork(built[name], name, lib, a.frames, a.passes, a.cols, a.rows, f'.r{r}')
                results[name].setdefault('runs', []).append(rec)
                row[name] = rec.get('render_only_nanos')
                print('round', r, name, rec.get('result'), rec.get('render_only_nanos'), flush=True)
            rounds.append(row)
        ratios = {}
        for name in wanted:
            if name == 'official' or 'official' not in built: continue
            per_round = [rd[name] / rd['official'] for rd in rounds if rd.get(name) and rd.get('official')]
            ratios[name] = {'per_round_vs_official': per_round,
                            'median_vs_official': sorted(per_round)[len(per_round) // 2] if per_round else None}
        results['_interleave'] = {'rounds': rounds, 'ratios': ratios,
                                  'note': 'render_only_nanos per call (1 pass); same-round ratio resists drift'}
    else:
        for name in wanted:
            if name not in built: continue
            rec = run_fork(built[name], name, lib, a.frames, a.passes, a.cols, a.rows, '')
            results[name].update(rec)
            print(name, rec.get('result'), 'rc=' + str(rec['rc']),
                  'input_matches_lab=' + str(rec.get('workload', {}).get('input_matches_lab')), flush=True)

    report = {'schema': 'fork-render-compare/2', 'out': str(out), 'frames': a.frames, 'passes': a.passes,
              'cols': a.cols, 'rows': a.rows, 'interleave_rounds': a.interleave_rounds,
              'lab_full_sha256': LAB_FULL_SHA256, 'results': results,
              'boundary': 'legacy render(emulator, canvas, topRow, ...) full redraw on software Bitmap; not GPU/RenderThread/real view; ours uses the new frame API and is measured by tools/local-art-render instead'}
    (out / 'SUMMARY.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps({'summary': str(out / 'SUMMARY.json')}))


if __name__ == '__main__':
    main()
