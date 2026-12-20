from pathlib import Path
import re, subprocess, json
base = Path(__file__).resolve().parent
adb = str(base/'sdk/adb/platform-tools/adb.exe')
def get(*cmd):
    return subprocess.check_output([adb,'-d','exec-out',*cmd])
if get("getprop","ro.product.model").strip()!=b"V2458A":
    raise RuntimeError("Unexpected model")
def cat(path):
    return get("run-as","lab.x200s.duet","cat",path)
report=json.loads(cat('files/fusion_check.json'))
folder=report['folder']
assert re.fullmatch('verify_[0-9]{13}',folder)
out=base/folder
out.mkdir(exist_ok=True)
(out/"fusion_check.json").write_text(json.dumps(report,indent=2,ensure_ascii=False),encoding='utf8')
for name in ('chart','clip'):
    if name not in report:continue
    assert (name=='chart' and report[name]['synthetic']) or (name=='clip' and report[name]['source'] in ['Take_20261221_011324_073','Take_20261221_013949_239'])
    for filename in (['main','ultra','fusion'] if name=='chart' else ['fusion']):
        data=cat(f'cache/{folder}/{name}/{filename}.mp4')
        if data[4:8]!=b'ftyp':raise RuntimeError('Read failed')
        if filename=='fusion':assert len(data)==report[name]['bytes']
        (out/(name+'_'+filename+'.mp4')).write_bytes(data)
        print(folder,name,filename,len(data))
