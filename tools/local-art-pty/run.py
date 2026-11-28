#!/usr/bin/env python3
"""Run frozen real TerminalSession + production native PTY in an owned ART child.
No App install, root, current session, foreground or system package operations.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import time

HERE = Path(__file__).resolve().parent
REPO = Path(__file__).resolve().parents[2]
REF = '0b5e92864888b5c960b013d6a72bf48b7353d157'
SDK = Path.home() / 'android-sdk'
ANDROID = SDK / 'platforms/android-36/android.jar'
D8 = SDK / 'build-tools/35.0.0/lib/d8.jar'
ANNOTATION = next((Path.home() / '.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation/1.3.0').rglob('*.jar'))
CASES = ['normal-pty-tail-close', 'real-pty-writer-exit-paste', 'real-pty-backpressure-resume',
         'injected-writer-error-then-exit', 'descriptor-ownership']


def sha(p): return hashlib.sha256(Path(p).read_bytes()).hexdigest()


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--out', type=Path, required=True)
    ap.add_argument('--variant', choices=['base', 'writer-close'], default='base')
    ap.add_argument('--case', choices=CASES + ['all'], default='all')
    a = ap.parse_args()
    out = a.out.expanduser().resolve()
    out.mkdir(parents=True, exist_ok=False)
    rec = dict(schema='terminal-real-pty-contracts/1', status='STARTED', source_ref=REF,
               variant=a.variant, uid=os.getuid(), steps=[], cases=[], source_bindings={},
               scope='real ART/Looper/TerminalSession/production JNI/owned PTY; no installed App, View or GPU')
    def save(): (out / 'result.json').write_text(json.dumps(rec, indent=2) + '\n')
    def run(argv, name, env=None, timeout=90, expected=None):
        argv = list(map(str, argv))
        start = time.monotonic()
        p = subprocess.Popen(argv, cwd=out, env=env, stdin=subprocess.DEVNULL,
                             stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        timed_out = False
        try:
            stdout, stderr = p.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
            os.killpg(p.pid, signal.SIGKILL)
            stdout, stderr = p.communicate()
        so, se = out / (name + '.stdout'), out / (name + '.stderr')
        so.write_bytes(stdout); se.write_bytes(stderr)
        step = dict(argv=argv, rc=p.returncode, timed_out=timed_out,
                    seconds=time.monotonic()-start, stdout=str(so), stderr=str(se))
        rec['steps'].append(step); save()
        if timed_out or (expected is not None and p.returncode != expected):
            raise RuntimeError('command failed: ' + name + ': ' + str(step))
        return step, stdout.decode('utf-8', 'replace')
    save()
    try:
        roster = subprocess.check_output(['git', '-C', str(REPO), 'ls-tree', '-r', '--name-only', REF,
                                          'terminal-emulator/src/main/java', 'terminal-emulator/src/main/jni/termux.c'], text=True).splitlines()
        for rel in roster:
            if not rel.endswith(('.java', '.c')): continue
            blob = subprocess.check_output(['git', '-C', str(REPO), 'show', REF + ':' + rel])
            dest = out / 'frozen' / rel
            dest.parent.mkdir(parents=True, exist_ok=True); dest.write_bytes(blob)
            rec['source_bindings'][rel] = sha(dest)
        java = out / 'frozen/terminal-emulator/src/main/java'
        if a.variant == 'writer-close':
            target = java / 'com/termux/terminal/TerminalSession.java'
            old = '                } finally {\n                    synchronized (mPtyStreamLock) {\n                        if (mTerminalOutputStream == termOut) mTerminalOutputStream = null;'
            new = '                } finally {\n                    mTerminalToProcessIOQueue.close(); // candidate: writer owns queue sealing\n                    synchronized (mPtyStreamLock) {\n                        if (mTerminalOutputStream == termOut) mTerminalOutputStream = null;'
            text = target.read_text(); assert text.count(old) == 1; target.write_text(text.replace(old, new))
            target = java / 'com/termux/terminal/ByteQueue.java'
            old = '    public synchronized void close() {\n        mOpen = false;\n        notify();\n    }'
            new = old.replace('notify();', 'notifyAll();')
            text = target.read_text(); assert text.count(old) == 1; target.write_text(text.replace(old, new))
        rec['compiled_bindings'] = {str(p.relative_to(out)):sha(p) for p in (out/'frozen').rglob('*') if p.is_file()}
        for src in [HERE/'pty_child.c', *sorted((HERE/'src').rglob('*.java')), Path(__file__).resolve()]:
            rel = src.relative_to(HERE); dest = out/'driver'/rel
            dest.parent.mkdir(parents=True, exist_ok=True); shutil.copyfile(src, dest)
        rec['driver_bindings'] = {str(p.relative_to(out)):sha(p) for p in (out/'driver').rglob('*') if p.is_file()}
        save()
        classes, dex, lib = out/'classes', out/'dex', out/'lib'
        for p in (classes, dex, lib): p.mkdir()
        jhome = Path(shutil.which('javac')).resolve().parents[1]
        env = dict(os.environ, LLVM_PROFILE_FILE=os.devnull)
        run(['clang', '-std=gnu11', '-O2', '-fPIC', '-shared', '-Wl,--no-undefined',
             '-I'+str(jhome/'include'), '-I'+str(jhome/'include/linux'),
             out/'frozen/terminal-emulator/src/main/jni/termux.c', '-o', lib/'libtermux.so'], 'clang-jni', env, expected=0)
        run(['clang', '-std=gnu11', '-O2', '-Wall', '-Wextra', '-Werror',
             out/'driver/pty_child.c', '-o', out/'pty-child'], 'clang-peer', env, expected=0)
        run(['javac', '--release', '8', '-encoding', 'UTF-8', '-cp', str(ANDROID)+os.pathsep+str(ANNOTATION),
             '-d', classes, *sorted(java.rglob('*.java')), *sorted((out/'driver/src').rglob('*.java'))], 'javac', expected=0)
        run(['java', '-cp', D8, 'com.android.tools.r8.D8', '--min-api', '26', '--lib', ANDROID,
             '--classpath', ANNOTATION, '--output', dex, *sorted(classes.rglob('*.class'))], 'd8', expected=0)
        (dex/'classes.dex').chmod(0o444)
        rec['artifacts'] = {str(p.relative_to(out)):sha(p) for p in [lib/'libtermux.so', out/'pty-child', dex/'classes.dex']}
        names = CASES if a.case == 'all' else [a.case]
        for name in names:
            control = out/name
            control.mkdir(); (control/'android-data/dalvik-cache').mkdir(parents=True); (control/'tmp').mkdir()
            art = dict(os.environ)
            for key in ('LD_PRELOAD', 'LD_LIBRARY_PATH', 'CLASSPATH'): art.pop(key, None)
            art.update(CLASSPATH=str(dex/'classes.dex'), ANDROID_DATA=str(control/'android-data'), TMPDIR=str(control/'tmp'))
            step, text = run(['/system/bin/app_process64', '-Djava.library.path='+str(lib),
                              '-Djava.io.tmpdir='+str(control/'tmp'), '/system/bin',
                              'com.termux.terminal.PtySessionContracts', name, out/'pty-child', control],
                             name, art, timeout=28)
            runtime = re.findall(r'^RUNTIME (.+)$', text, re.M)
            cases = re.findall(r'^CASE (.+)$', text, re.M)
            results = re.findall(r'^RESULT (\S+) (PASS|FAIL)$', text, re.M)
            summaries = re.findall(r'^SUMMARY total=(\d+) pass=(\d+) fail=(\d+)$', text, re.M)
            verdict = results[0][1] if len(results) == 1 else None
            want_summary = [('1', '1', '0')] if verdict == 'PASS' else [('1', '0', '1')]
            valid = (len(runtime) == 1 and 'vm.name=Dalvik' in runtime[0]
                     and cases == [name] and len(results) == 1 and results[0][0] == name
                     and summaries == want_summary and step['rc'] == (0 if verdict == 'PASS' else 1))
            observations = dict(re.findall(r'^OBS '+re.escape(name)+r' ([^=]+)=(.*)$', text, re.M))
            rec['cases'].append(dict(name=name, protocol_valid=bool(valid), verdict=results[0][1] if results else None,
                                     observations=observations, runtime=runtime, step=step))
            save()
            if not valid: raise RuntimeError('invalid ART result protocol: '+name)
            print(name, results[0][1], json.dumps(observations), flush=True)
        rec['status'] = 'SEMANTIC_FAIL_PRESENT' if any(c['verdict']=='FAIL' for c in rec['cases']) else 'ALL_PASS'
        rec['inputs_unchanged'] = all(sha(out/k)==v for k,v in rec['compiled_bindings'].items()) and all(sha(out/k)==v for k,v in rec['driver_bindings'].items())
        assert rec['inputs_unchanged']
        save(); print('RESULT',out/'result.json',rec['status'])
    except Exception as exc:
        rec.update(status='INFRA_FAILED', error=repr(exc)); save(); raise

if __name__ == '__main__': main()