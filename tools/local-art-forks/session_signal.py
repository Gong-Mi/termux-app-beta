#!/usr/bin/env python3
"""Execute a frozen Session's signal-admission decision on ART, NEVER kill().

Only Os.kill at the declared callsite is replaced by a typed recording sink.
No native fork, installed App, actual signal or synthetic API response is used.
"""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tarfile

HERE=Path(__file__).resolve().parent
SDK=Path.home()/'android-sdk'
ANDROID=SDK/'platforms/android-36/android.jar'
D8=SDK/'build-tools/35.0.0/lib/d8.jar'
ANN=next((Path.home()/'.gradle/caches/modules-2/files-2.1/androidx.annotation/annotation/1.3.0').rglob('*.jar'))
CASES=['not-started-must-not-signal','positive-pid-still-admitted','completed-must-not-signal']

def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--repo',type=Path,required=True);p.add_argument('--sha',required=True);p.add_argument('--out',type=Path,required=True);a=p.parse_args()
    out=a.out.resolve();out.mkdir(parents=True,exist_ok=False)
    r={'schema':'terminal-session-signal-decision/1','source_repo':str(a.repo),'source_sha':a.sha,'status':'RUNNING','runs':[],
       'scope':'frozen production Java admission branch; Os.kill replaced only by explicit recording sink; actual signals/fork=0'}
    def save():(out/'result.json').write_text(json.dumps(r,indent=2)+'\n')
    def run(argv,name,env=None,timeout=90):
        argv=list(map(str,argv));cp=subprocess.run(argv,capture_output=True,env=env,timeout=timeout)
        (out/(name+'.stdout')).write_bytes(cp.stdout);(out/(name+'.stderr')).write_bytes(cp.stderr)
        return cp.returncode,cp.stdout.decode('utf-8','replace')
    save()
    try:
        resolved=subprocess.check_output(['git','-C',str(a.repo),'rev-parse',a.sha],text=True).strip()
        if resolved!=a.sha or not re.fullmatch('[0-9a-f]{40}',a.sha):raise RuntimeError('require exact full SHA')
        archived=subprocess.check_output(['git','-C',str(a.repo),'archive',a.sha,'terminal-emulator/src/main/java'])
        original=out/'original';original.mkdir()
        with tarfile.open(fileobj=io.BytesIO(archived)) as tf:tf.extractall(original,filter='data')
        r['source_bindings']={str(p.relative_to(original)):sha(p) for p in original.rglob('*.java')}
        signal='Os.kill(mShellPid, OsConstants.SIGKILL);'
        guard='''    public void finishIfRunning() {
        if (isRunning()) {'''
        patched_guard=guard.replace('if (isRunning())','if (isRunning() && mShellPid > 0)')
        for variant in ['baseline','positive-pid-guard']:
            work=out/variant;source=work/'sources';shutil.copytree(original,source)
            session=source/'terminal-emulator/src/main/java/com/termux/terminal/TerminalSession.java'
            text=session.read_text();assert text.count(signal)==1
            text=text.replace(signal,'SessionSignalContract.SignalSpy.kill(mShellPid, OsConstants.SIGKILL);')
            if variant!='baseline':
                assert text.count(guard)==1;text=text.replace(guard,patched_guard)
            session.write_text(text)
            driver=work/'SessionSignalContract.java';shutil.copyfile(HERE/'SessionSignalContract.java',driver)
            classes=work/'classes';dex=work/'dex';classes.mkdir();dex.mkdir()
            code,_=run(['javac','--release','8','-encoding','UTF-8','-cp',str(ANDROID)+os.pathsep+str(ANN),'-d',classes,*sorted(source.rglob('*.java')),driver],variant+'-javac')
            if code:raise RuntimeError('javac failed '+variant)
            code,_=run(['java','-cp',D8,'com.android.tools.r8.D8','--min-api','26','--lib',ANDROID,'--classpath',ANN,'--output',dex,*sorted(classes.rglob('*.class'))],variant+'-d8')
            if code:raise RuntimeError('D8 failed '+variant)
            (dex/'classes.dex').chmod(0o444);(work/'android-data/dalvik-cache').mkdir(parents=True);(work/'tmp').mkdir()
            env=dict(os.environ)
            for key in ['LD_PRELOAD','LD_LIBRARY_PATH','CLASSPATH']:env.pop(key,None)
            env.update(CLASSPATH=str(dex/'classes.dex'),ANDROID_DATA=str(work/'android-data'),TMPDIR=str(work/'tmp'))
            argv=['/system/bin/app_process64','-Djava.io.tmpdir='+str(work/'tmp'),'/system/bin','com.termux.terminal.SessionSignalContract']
            code,text=run(argv,variant+'-art',env,30)
            results=re.findall(r'^RESULT (\S+) (PASS|FAIL)$',text,re.M)
            verdicts=[v for _,v in results];failed=verdicts.count('FAIL')
            valid=([k for k,_ in results]==CASES and re.findall(r'^CASE (.+)$',text,re.M)==CASES
                   and len(re.findall(r'^RUNTIME .*vm.name=Dalvik.*$',text,re.M))==1
                   and re.findall(r'^SUMMARY total=(\d+) pass=(\d+) fail=(\d+)$',text,re.M)==[('3',str(3-failed),str(failed))]
                   and code==(1 if failed else 0) and 'actual_signal_syscalls=0' in text)
            rec={'variant':variant,'valid':valid,'rc':code,'results':[dict(case=k,verdict=v) for k,v in results],
                 'observations':re.findall(r'^OBS (.+)$',text,re.M),'argv':argv,'dex_sha256':sha(dex/'classes.dex'),
                 'compiled_session_sha256':sha(session),'driver_sha256':sha(driver)}
            r['runs'].append(rec);save()
            if not valid:raise RuntimeError('invalid ART protocol '+variant)
        r['mechanism_control_valid']=([x['verdict'] for x in r['runs'][0]['results']]==['FAIL','PASS','PASS']
                                      and all(x['verdict']=='PASS' for x in r['runs'][1]['results']))
        if not r['mechanism_control_valid']:raise RuntimeError('decision control did not discriminate')
        r['status']='REPRODUCED_SIGNAL_ADMISSION_DEFECT';save();print(json.dumps(r['runs']));print(out/'result.json')
    except Exception as e:r.update(status='BLOCKED',error=repr(e));save();raise

if __name__=='__main__':main()
