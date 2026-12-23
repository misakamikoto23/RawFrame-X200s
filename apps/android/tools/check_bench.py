"""Check the app's measured frame table against each finished benchmark."""
from pathlib import Path
import json,csv,sys,math

def pct(nums,p):
    return sorted(nums)[max(0,math.ceil(len(nums)*p)-1)]

def verify(path):
    summary=json.loads(path.read_text(encoding="utf-8-sig"))
    table=path.with_suffix(".csv")
    if not table.is_file() and path.name=="take.json":table=path.parent/"frames.csv"
    lens=int(summary.get("physicalId",2))
    assert lens in (2,3)
    with table.open(encoding="utf-8-sig") as f:
        rows=list(csv.DictReader(f))
    n=len(rows)
    assert summary["bench"] and summary["frames"]==n>=2
    assert summary["width"]==4096 and summary["height"]==3072
    fps=summary["nominalFps"]
    stamps=[int(row["sensor_ns"]) for row in rows]
    assert summary["firstNs"]==stamps[0] and summary["lastNs"]==stamps[-1]
    periods=[]
    breaks=0
    for i,r in enumerate(rows):
        assert int(r["index"])==i and int(r["relative_ns"])==stamps[i]-stamps[0]
        assert int(r["nominal_fps"])==fps
        assert r["file"]==summary["reel"]+f"_{i:06d}.dng"
        assert int(r["physical_id"])==lens
        if i:
            dt=stamps[i]-stamps[i-1]
            assert dt==int(r["interval_ns"]) and dt>0
            periods.append(dt)
            breaks+=int(int(r["camera_frame"])!=int(rows[i-1]["camera_frame"])+1)
        assert int(r["bytes"])>4096
        if int(r["mode"])==1:assert int(r["bytes"])==15732736
    assert max(periods)==summary["maxIntervalNs"]
    assert sum(d>1.5e9/fps for d in periods)==summary["longIntervals"]
    assert sum(int(r["mode"])!=summary["codec"] for r in rows)==summary["fallbacks"]
    assert sum(int(r["checked"]) for r in rows)==summary["comparedFrames"]
    for k,key in [("bytes","bytesTotal"),("write_ns","writeNsTotal"),("encode_ns","encodeNsTotal")]:
        assert sum(int(r[k]) for r in rows)==summary[key]
    d=dict(summary)
    actual=(n-1)*1e9/(stamps[-1]-stamps[0])
    assert abs(actual-summary['sensorFps'])<1e-6
    d.update(frame_number_jumps=breaks,avg_MiB=summary['bytesTotal']/n/2**20,MiB_per_sensor_s=actual*summary['bytesTotal']/n/2**20,
        GiB_min_at_target=fps*60*summary['bytesTotal']/n/2**30,
        nominal_16bit_saving=1-summary['bytesTotal']/n/25169920,
        period_99ms=pct(periods,.99)/1e6,over_1_1x=sum(t>1.1e9/fps for t in periods))
    for key in ['encode_ns','write_ns']:
        values=[int(r[key])/1e6 for r in rows]
        d[key[:-3]+'_ms']=dict(mean=sum(values)/n,p50=pct(values,.5),p95=pct(values,.95),
            p99=pct(values,.99),max=max(values),first100=sum(values[:100])/min(100,n),
            last100=sum(values[-100:])/min(100,n))
    d['continuous_30s']=(n>=fps*29.8 and actual>=fps*.995 and breaks==0 and summary['synced']==n and
        not any(summary[k] for k in ['longIntervals','skipped','fallbacks','note']) and summary['comparedFrames']>=5)
    return d
if __name__=="__main__":
    print(json.dumps([verify(Path(x)) for x in sys.argv[1:]],ensure_ascii=False,indent=2))
