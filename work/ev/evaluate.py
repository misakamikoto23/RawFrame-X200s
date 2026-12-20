"""Evaluate the last exposure test in an exported 1.4 diagnostic JSON."""
import sys, csv,json,math,statistics as st
from pathlib import Path

def med(values):
    values=[x for x in values if isinstance(x,(int,float))]
    return st.median(values) if values else None
def fmt(x):
    return '-' if x is None else ('%.3f'%x).rstrip('0').rstrip('.')
def delta(v,b):
    return math.log2(v/b) if v and b else None
def main(path):
    doc=json.loads(path.read_text(encoding='utf-8-sig'))
    if 'trials' in doc:doc=[r for r in doc['trials'] if r.get('test')=='exposure'][-1]
    print(doc.get('capabilities'),doc.get('compEv'),doc.get('cameraIds'),doc.get('concurrent'))
    for i in ['id0','id2','id4']:
        print(i,{k:v for k,v in doc[i].items() if k!='publicRequestKeyNames'})
    out=[];ref={}
    for t in doc['phases']:
        data=t['read']['frames']
        valid=data[20:]
        mode=t['stage']
        tags=['A','B'] if 'requestB' in t else [mode]
        for tag in tags:
            f=[x for x in valid if x['tag']==tag]
            r=dict(stage=mode,tag=tag,caption=t['title'],error=t.get("error"),completed=t['read']['completed'],failures=t['read']['failures'],n=len(f))
            for p in ['main','wide']:
                pts=t[p+'PtsUs']
                key=t.get(p+'Key',{})
                match=[g for g in data if key.get('keyPtsUs') and g.get(p+'TimestampNs') and abs(g[p+'TimestampNs']-key['keyPtsUs']*1000)<2000]
                row={k:med(x.get(p+k) for x in f) for k in ['Iso','Compensation','AeMode','AeState','Boost','FocalLengthMm','RollingSkewNs']}
                es=[x.get(p+'ExposureNs') for x in f if x.get(p+'ExposureNs')]
                tm=med(es)
                values=[g[p+'ExposureNs']*g[p+'Iso'] for g in f if g.get(p+'Iso') and g.get(p+'ExposureNs')]
                value=med(values)
                if mode in ('meter','reset','reset2','autoEnd') and value:
                    ref[p]=(value,tm)
                rv,rt=ref.get(p,(None,None))
                ok=sum(int(any(abs(pt*1000-x[p+'TimestampNs'])<=2000 for pt in pts)) for x in f if x.get(p+'TimestampNs'))
                r[p+'Ms']=tm/1e6 if tm else None
                r.update({p+k:v for k,v in row.items()})
                r[p+'ExpEV']=delta(value,rv)
                r[p+'TimeEV']=delta(tm,rt)
                r[p+'PtsMatched']=ok
                r[p+'FrameCount']=len(pts)
                r[p+'Fps']=(len(pts)-1)*1e6/(pts[-1]-pts[0]) if len(pts)>1 and pts[-1]>pts[0] else None
                r[p+'KeyTag']=match[0]['tag'] if match else None
                r[p+'KeyFrame']=match[0]['frameNumber'] if match else None
                for k in ['meanY','p50Y','p90Y','p99Y','p999Y','at235Fraction','at250Fraction','error']:
                    r[p+'_'+k]=key.get(k) if not match or match[0]['tag']==tag else None
            def both(k):return '/'.join(fmt(r[p+k]) for p in ('main','wide'))
            print(mode.ljust(14),tag if len(tags)>1 else ' ',len(f),both('Ms'),both('Iso'),both('Compensation'),both('ExpEV'),both('PtsMatched'),both('Fps'),both('_meanY'),both('_p99Y'),r['error'] or '')
            out.append(r)
    if out:
        with path.with_suffix('.csv').open('w',encoding='utf-8-sig',newline='') as f:
            w=csv.DictWriter(f,fieldnames=list(out[0]));w.writeheader();w.writerows(out)
if __name__=='__main__':
    main(Path(sys.argv[1]))
