#!/usr/bin/env python3
"""Reproduce a production mailbox accounting interleaving on local JVM and/or ART.
No root, APK installation, application lifecycle operations or production edits.
A REPRODUCED result is a diagnostic race finding, not whole-product acceptance.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
SOURCE_REF = '0b5e92864888b5c960b013d6a72bf48b7353d157'
SOURCES = (
    'terminal-emulator/src/main/java/com/termux/terminal/FrameRevision.java',
    'terminal-view/src/main/java/com/termux/view/RenderFrameMetrics.java',
    'terminal-view/src/main/java/com/termux/view/TerminalRenderMailbox.java',
)


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--runtime', choices=('jvm', 'art', 'both'), default='jvm')
    p.add_argument('--authorize-local-art', action='store_true')
    p.add_argument('--out', type=Path)
    p.add_argument('--ref', default=SOURCE_REF)
    args = p.parse_args()
    if args.runtime != 'jvm' and not args.authorize_local_art:
        p.error('local ART requires --authorize-local-art')
    if args.out:
        out = args.out.expanduser().absolute()
        out.mkdir(parents=True, exist_ok=True)
        if any(out.iterdir()):
            p.error('output must be empty; previous evidence will not be overwritten')
    else:
        out = Path(tempfile.mkdtemp(prefix='termux-mailbox-race-', dir=os.environ.get('TMPDIR')))
    report = {'status': 'INCOMPLETE', 'uid': os.getuid(), 'output': str(out), 'source_ref': args.ref,
              'claim': 'forced production mailbox/metrics interleaving; no PTY, Android UI or present evidence',
              'source_hashes': {}, 'commands': [], 'runs': {}}
    print('OUTPUT=' + str(out), flush=True)

    def call(name, argv, env=None):
        with (out / (name + '.stdout')).open('wb') as so, (out / (name + '.stderr')).open('wb') as se:
            child = subprocess.Popen([str(x) for x in argv], stdout=so, stderr=se, env=env,
                                     cwd=out, start_new_session=True)
            try:
                rc = child.wait(timeout=90)
            except subprocess.TimeoutExpired:
                os.killpg(child.pid, signal.SIGKILL)
                child.wait()
                rc = -999
        report['commands'].append({'phase': name, 'argv': [str(x) for x in argv], 'returncode': rc})
        (out / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        if rc:
            raise RuntimeError(f'{name}: rc={rc}; see {out / (name + ".stderr")}')
        return (out / (name + '.stdout')).read_text()

    try:
        ref = subprocess.run(['git', '-C', str(ROOT), 'rev-parse', '--verify', args.ref + '^{commit}'],
                             check=True, capture_output=True, text=True).stdout.strip()
        report['source_ref'] = ref
        src = out / 'src'
        src.mkdir()
        inputs = []
        for relative in SOURCES:
            data = subprocess.run(['git', '-C', str(ROOT), 'show', ref + ':' + relative],
                                  check=True, capture_output=True).stdout
            path = src / Path(relative).name
            path.write_bytes(data)
            report['source_hashes'][relative] = sha(data)
            inputs.append(path)
        driver = Path(__file__).with_name('MailboxRaceProbe.java').read_bytes()
        driver_path = src / 'MailboxRaceProbe.java'
        driver_path.write_bytes(driver)
        report['driver_sha256'] = sha(driver)
        inputs.append(driver_path)
        classes = out / 'classes'
        classes.mkdir()
        call('javac', ['javac', '--release', '8', '-encoding', 'UTF-8', '-d', classes] + inputs)
        if args.runtime in ('jvm', 'both'):
            report['runs']['jvm'] = call('jvm', ['java', '-cp', classes, 'com.termux.view.MailboxRaceProbe'])
        if args.runtime in ('art', 'both'):
            sdk = Path(os.environ.get('ANDROID_HOME', str(Path.home() / 'android-sdk')))
            d8 = Path(os.environ.get('D8_JAR', str(sdk / 'build-tools/35.0.0/lib/d8.jar')))
            android = Path(os.environ.get('ANDROID_JAR', str(sdk / 'platforms/android-36/android.jar')))
            dex = out / 'dex'
            dex.mkdir()
            call('d8', ['java', '-cp', d8, 'com.android.tools.r8.D8', '--min-api', '26', '--lib', android,
                        '--output', dex] + sorted(classes.rglob('*.class')))
            dexfile = dex / 'classes.dex'
            dexfile.chmod(0o444)
            report['dex_sha256'] = sha(dexfile.read_bytes())
            data = out / 'android-data'
            (data / 'dalvik-cache').mkdir(parents=True)
            tmp = out / 'tmp'
            tmp.mkdir()
            env = os.environ.copy()
            for key in ('LD_PRELOAD', 'LD_LIBRARY_PATH'):
                env.pop(key, None)
            env['ANDROID_DATA'] = str(data)
            env['TMPDIR'] = str(tmp)
            boot = [Path('/apex/com.android.art/javalib') / name for name in
                    ('core-oj.jar', 'core-libart.jar', 'okhttp.jar', 'bouncycastle.jar', 'apache-xml.jar')]
            boot += [Path('/apex/com.android.i18n/javalib/core-icu4j.jar'),
                     Path('/system/framework/framework.jar'), Path('/system/framework/framework-graphics.jar'),
                     Path('/system/framework/ext.jar')]
            if any(not path.is_file() for path in boot):
                raise RuntimeError('missing required bootclasspath member')
            report['art_bootclasspath'] = [str(path) for path in boot]
            argv = ['/apex/com.android.art/bin/dalvikvm64', '-Xallowinmemorycompilation',
                    '-Xbootclasspath:' + ':'.join(map(str, boot)), '-Xusejit:false', '-Xnoimage-dex2oat',
                    '-Djava.io.tmpdir=' + str(tmp), '-cp', dexfile, 'com.termux.view.MailboxRaceProbe']
            report['runs']['art'] = call('art', argv, env)
        for runtime, stdout in report['runs'].items():
            if 'FINDING\tmailbox-slot-before-publish-metrics\tREPRODUCED' not in stdout:
                raise RuntimeError('missing exact finding marker: ' + runtime)
            if 'CONTROL\tsettled\tpublished=1\tdrawn=1\tlastPublished=7\tlastAcked=7\tconsistent=true' not in stdout:
                raise RuntimeError('missing healthy settled control: ' + runtime)
            runtime_lines = [line for line in stdout.splitlines() if line.startswith('RUNTIME\t')]
            if len(runtime_lines) != 1 or (runtime == 'art' and '\tDalvik\t' not in runtime_lines[0]):
                raise RuntimeError('wrong runtime identity: ' + runtime)
        report['status'] = 'DIAGNOSTIC_RACE_REPRODUCED'
    except Exception as e:
        report['error'] = str(e)
        raise
    finally:
        (out / 'report.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
        print(json.dumps(report, ensure_ascii=False, indent=2), flush=True)


if __name__ == '__main__':
    main()
