from pathlib import Path
import subprocess as sp
base=Path(__file__).resolve().parent
adb=[str(base/'sdk/adb/platform-tools/adb.exe'),'-d','exec-out']
if sp.check_output(adb+['getprop','ro.product.model']).strip()!=b'V2458A':raise RuntimeError('wrong target')
b=sp.check_output(adb+['run-as','lab.x200s.probe','cat','files/log-ramp.hevc'])
assert b[:3]==bytes(3) or b[:3]==b'\x00\x00\x01'
print('ramp size',len(b))
(base/'log-ramp.hevc').write_bytes(b)
