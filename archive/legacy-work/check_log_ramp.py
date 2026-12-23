"""Evaluate 3 bands of the test-only GPU ramp. Decode native HEVC 10-bit Y without SDR conversion."""
from pathlib import Path
import json, subprocess as sp, sys
import numpy as np
def run(p):
    meta=json.loads(sp.check_output(['ffprobe','-loglevel','error','-show_entries','stream=codec_name,profile,width,height,pix_fmt,color_range,color_primaries,color_space,color_transfer','-of','json',str(p)]))['streams'][0]
    assert meta['pix_fmt']=='yuv420p10le' and meta['width']==3840 and meta['height']==2160
    y=np.frombuffer(sp.check_output(['ffmpeg','-v','error','-nostdin','-i',str(p),'-frames:v','1','-vf','extractplanes=y','-f','rawvideo','-pix_fmt','gray10le','pipe:1']),np.dtype('<u2')).reshape((2160,3840))
    t=np.arange(960)/959.
    lin=np.where(t<.5,t*t/3,(np.exp((t-.55991073)/.17883277)+.28466892)/12)
    curves={'linear':t,'HLG-Log':np.log1p(255*lin)/np.log(256),'RAW-Log':np.log1p(255*t*.25)/np.log(256)}
    r={'file':p.name,'stream':meta,'data':{}}
    for i,row in enumerate((360,1080,1800)):
        samples=np.median(y[row-140:row+140],axis=0).reshape((-1,4))
        v=np.median(samples[:,1:3],axis=1)
        errs={k:abs(v-(64+876*q)) for k,q in curves.items()}
        best=min(errs,key=lambda k:np.mean(errs[k]))
        e=errs[best]
        ref=curves[best]*876+64
        r['data'][best]={'row':row,'distinctRounded':int(len(np.unique(np.round(v)))),'idealDistinct':int(len(np.unique(np.round(ref)))),'min':v.min(),'max':v.max(),'meanAbsErrorCodes':float(np.mean(e)),'p95ErrorCodes':float(np.percentile(e,95)),'maxAbsErrorCodes':float(np.max(e)),'reversalsGt2':int(np.sum(np.diff(v)<-2))}
    print(json.dumps(r,ensure_ascii=False))
    p.with_suffix('.json').write_text(json.dumps(r,indent=2,ensure_ascii=False),encoding='utf8')
if __name__=='__main__':
    for name in sys.argv[1:]:run(Path(name))
