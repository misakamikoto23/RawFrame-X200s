import sys, json, subprocess, time
from pathlib import Path
root=Path(__file__).parent
adb=root/'sdk/adb/platform-tools/adb.exe'
def run(*args):
    r=subprocess.run([str(adb),'-d',*args],stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=25)
    return r.stdout.decode('utf-8','replace').strip()
if run('shell','getprop','ro.product.model')!='V2458A':sys.exit("V2458A not connected")
def appfile(name):
    raw=run('exec-out','run-as','lab.x200s.probe','cat','files/'+name)
    if raw.startswith('{'):return json.loads(raw)
    return {}
count=int(sys.argv[1]) if len(sys.argv)>1 else 0
seen=None
for i in range(count):
    p=appfile('progress.json')
    if p.get('step')!=seen:
        print(p,flush=True)
        seen=p.get('step')
    if p and (p['step']==p['total'] or p['status']=='cancelled'):break
    if not run('shell','pidof','lab.x200s.probe'):break
    time.sleep(4)
d=appfile('report.json')
if not d:sys.exit("App has not written report.json yet")
assert d['camera']['model']=='V2458A'
print('Version',d['version'],'caps',d.get('dualCapabilities'))
rows=[t for t in d['trials'] if t.get('dual')]
if rows:
    batch=rows[-1]['batch'];subset=[t for t in rows if t['batch']==batch]
    for t in subset:
        print(t.get('index'), t.get('name'),t.get('status'),t.get('summary','').replace('\n',' / ')[:160])
    print('Progress',len(subset),'/',rows[-1]['total'])
    for path in [root/'dual.json',root/('dual-'+str(batch)+'.json')]:
        path.write_text(json.dumps(d,ensure_ascii=False),encoding='utf-8')
else:
    print('No dual records yet. App pid:',run('shell','pidof','lab.x200s.probe'))
