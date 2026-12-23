import json
import sys
import subprocess
import time
from pathlib import Path

base=Path(__file__).resolve().parent
adb=base/"sdk/adb/platform-tools/adb.exe"
def phone(*args):
    value=subprocess.run([str(adb),"-d",*args],stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=12)
    return value.stdout.strip().decode("utf-8","replace")
if phone("shell","getprop","ro.product.model")!="V2458A":
    sys.exit("X200s not connected")
for attempt in range(1+int(sys.argv[1] if len(sys.argv)>1 else 0)):
    raw=phone("exec-out","run-as","lab.x200s.probe","cat","files/report.json")
    if raw.startswith("{"):
        data=json.loads(raw)
        assert data["camera"]["model"]=="V2458A"
        (base/"phone.json").write_text(json.dumps(data,ensure_ascii=False,indent=2),encoding="utf-8")
        print("OK",data["firmware"],data["camera"]["cameraIds"],"trials",len(data["trials"]),flush=True)
        if len(data["trials"])>=15: break
    else:
        print("Waiting:",raw[:140], "app pid:", phone("shell","pidof","lab.x200s.probe"),flush=True)
    if len(sys.argv)>1:time.sleep(4)
