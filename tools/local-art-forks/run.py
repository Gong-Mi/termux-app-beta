#!/usr/bin/env python3
"""Cross-fork two-producer ByteQueue close contract, real ART and candidate control."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import time

HERE = Path(__file__).resolve().parent
HOME = Path.home()
ANDROID = HOME/'android-sdk/platforms/android-36/android.jar'
D8 = HOME/'android-sdk/build-tools/35.0.0/lib/d8.jar'
BOOT = ['/apex/com.android.art/javalib/'+x+'.jar' for x in ['core-oj','core-libart','okhttp','bouncycastle','apache-xml']]
BOOT += ['/apex/com.android.i18n/javalib/core-icu4j.jar']
BOOT += ['/system/framework/'+x+'.jar' for x in ['framework','framework-graphics','ext']]
CASES = ['single-producer-close', 'multi-producer-close']


def digest(data): return hashlib.sha256(data).hexdigest()


def parse(text, rc):
    runtime = re.findall(r'^RUNTIME (.+)$', text, re.M)
    cases = re.findall(r'^CASE (.+)$', text, re.M)
    results = re.findall(r'^RESULT (\S+) (PASS|FAIL)$', text, re.M)
    totals = re.findall(r'^SUMMARY total=(\d+) pass=(\d+) fail=(\d+)$', text, re.M)
    passes = sum(x[1] == 'PASS' for x in results)
    fails = len(results) - passes
    valid = (len(runtime) == 1 and 'vm.name=Dalvik' in runtime[0] and cases == CASES
             and [x[0] for x in results] == CASES and totals == [(str(len(CASES)), str(passes), str(fails))]
             and rc == (1 if fails else 0))
    return dict(valid=valid, runtime=runtime, results=[dict(case=k, verdict=v) for k,v in results],
                observations={name:dict(re.findall(r'^OBS '+name+r' ([^=]+)=(.*)$', text, re.M)) for name in CASES})


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--source', type=Path, required=True)
    p.add_argument('--identity', required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('--with-notifyall-control', action='store_true')
    a = p.parse_args()
    out = a.out.resolve(); out.mkdir(parents=True, exist_ok=False)
    data = a.source.read_bytes()
    rec = dict(schema='cross-fork-bytequeue/1', identity=a.identity, source=str(a.source.resolve()),
               source_sha256=digest(data), uid=os.getuid(), driver_sha256=digest((HERE/'CrossForkQueueContract.java').read_bytes()),
               status='STARTED', runs=[], steps=[])
    def save(): (out/'result.json').write_text(json.dumps(rec, indent=2)+'\n')
    def run(argv, name, env=None, timeout=90):
        argv = list(map(str,argv)); st=time.monotonic()
        child = subprocess.Popen(argv, cwd=out, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                                 stderr=subprocess.PIPE, start_new_session=True)
        timed_out=False
        try: so,se=child.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out=True; os.killpg(child.pid,signal.SIGKILL); so,se=child.communicate()
        (out/(name+'.stdout')).write_bytes(so); (out/(name+'.stderr')).write_bytes(se)
        step=dict(name=name,argv=argv,rc=child.returncode,timed_out=timed_out,seconds=time.monotonic()-st)
        rec['steps'].append(step);save()
        if timed_out: raise RuntimeError('timeout is not semantic evidence: '+name)
        return child.returncode,so.decode('utf-8','replace')
    save()
    try:
        variants=[('base',data)]
        if a.with_notifyall_control:
            # Limit the repair to close(), not unrelated transition notifications.
            text=data.decode(); old='mOpen = false;\n        notify();'
            if text.count(old)!=1: raise RuntimeError('notifyAll control anchor absent or ambiguous')
            variants.append(('notifyall-control',text.replace(old,'mOpen = false;\n        notifyAll();').encode()))
        for name,source in variants:
            folder=out/name; folder.mkdir()
            java=folder/'ByteQueue.java'; java.write_bytes(source)
            driver=folder/'CrossForkQueueContract.java'; driver.write_bytes((HERE/'CrossForkQueueContract.java').read_bytes())
            classes=folder/'classes';dex=folder/'dex';classes.mkdir();dex.mkdir()
            rc,_=run(['javac','--release','8','-encoding','UTF-8','-cp',ANDROID,'-d',classes,java,driver],name+'-javac')
            if rc:raise RuntimeError('compile failure: '+name)
            rc,_=run(['java','-cp',D8,'com.android.tools.r8.D8','--min-api','26','--lib',ANDROID,'--output',dex,*sorted(classes.rglob('*.class'))],name+'-d8')
            if rc:raise RuntimeError('dex failure: '+name)
            dexfile=dex/'classes.dex';dexfile.chmod(0o444)
            (folder/'android-data/dalvik-cache').mkdir(parents=True);(folder/'tmp').mkdir()
            env=dict(os.environ)
            for key in ['LD_PRELOAD','LD_LIBRARY_PATH','CLASSPATH','BOOTCLASSPATH','DEX2OATBOOTCLASSPATH']:env.pop(key,None)
            env.update(ANDROID_DATA=str(folder/'android-data'),TMPDIR=str(folder/'tmp'))
            rc,text=run(['/apex/com.android.art/bin/dalvikvm64','-Xallowinmemorycompilation','-Xbootclasspath:'+':'.join(BOOT),
                         '-Xusejit:false','-Xnoimage-dex2oat','-Djava.io.tmpdir='+str(folder/'tmp'),'-cp',dexfile,
                         'com.termux.terminal.CrossForkQueueContract'],name+'-art',env,20)
            parsed=parse(text,rc);parsed.update(variant=name,compiled_source_sha256=digest(source),dex_sha256=digest(dexfile.read_bytes()))
            rec['runs'].append(parsed);save()
            if not parsed['valid']:raise RuntimeError('invalid ART protocol: '+name)
        if a.with_notifyall_control:
            base,fix=rec['runs']
            rec['mechanism_control_valid']=(base['results']==[dict(case=CASES[0],verdict='PASS'),dict(case=CASES[1],verdict='FAIL')]
                                            and all(x['verdict']=='PASS' for x in fix['results']))
            if not rec['mechanism_control_valid']:raise RuntimeError('notifyAll mechanism did not discriminate')
        rec['source_unchanged']=digest(a.source.read_bytes())==rec['source_sha256'];assert rec['source_unchanged']
        rec['status']='REPRODUCED' if any(x['verdict']=='FAIL' for x in rec['runs'][0]['results']) else 'ALL_PASS'
        save();print(json.dumps({'identity':a.identity,'status':rec['status'],'runs':rec['runs'],'result':str(out/'result.json')}))
    except Exception as exc:
        rec.update(status='INFRA_FAILED',error=repr(exc));save();raise

if __name__=='__main__':main()