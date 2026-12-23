"""Read a log.json array or an exported Camera2 report. Print a CSV timing audit to stdout."""
import json,sys,csv
from pathlib import Path
from collections import Counter
def rows(file):
    batch=json.loads(Path(file).read_text(encoding='utf-8-sig'))
    if isinstance(batch,dict):batch=batch.get('trials',[])
    for r in batch:
        if 'method' not in r or 'input' not in r:continue
        s=r['input'];o=r.get('output',{});g=r.get('gpu',{})
        times=s.get('timestampsNs',[])
        pts=o.get('presentationTimeUs',[])
        if len(times)<2:continue
        ns=[b-a for a,b in zip(times,times[1:])]
        rate=r['fpsTarget'];period=1e9/rate
        diff=[abs((a-times[0])//1000-(b-pts[0])) for a,b in zip(times,pts)]
        yield {
         'version':r['appVersion'],'trial':r['method'],'physical':s.get('activePhysicalId'),
         'yuv':s.get('additionalYuv',False),'target':rate,'input':len(times),'encoded':len(pts),
         'source_fps':round((len(times)-1)*1e9/(times[-1]-times[0]),4),
         'encoded_fps':round(o['fps'],4) if pts else '',
         'duration_ms':round((times[-1]-times[0])/1e6,2),
         'max_interval_ms':round(max(ns)/1e6,3),'above_1.5x':sum(x>1.5*period for x in ns),
         'max_pts_error_us':max(diff) if diff else '',
         'timeline_ok':bool(diff and max(diff)<=1 and len(pts)==len(times) and min(ns)>0),
         'source_failures':s.get('captureFailures'),'lost_buffers':s.get('buffersLost',''),
         'sps_main10':o.get('main10',''),'luma_bits':o.get('spsLumaBits',''),
         'chroma_bits':o.get('spsChromaBits',''),'transfer':o.get('spsTransfer',''),
         'capture_ms_per_frame':round(s.get('avgProcessMs',s.get('sinkMeanMs',0)),3),
         'wall_input_fps':round(s['wallFps'],3),'wall_output_fps':round(o.get('deliveryFps',0),3),
         'low_bits_nonzero':g.get('outputSample16',{}).get('lowTwoBitsNonzero',''),
         'pts_order_errors':o.get('nonIncreasingPts',''),
         'gap_histogram_ms':json.dumps(dict(sorted(Counter(round(t/1e6,1) for t in ns).items())))}
if __name__=='__main__':
    vals=[x for arg in sys.argv[1:] for x in rows(arg)]
    if not vals:raise SystemExit('No sensor timestamps')
    writer=csv.DictWriter(sys.stdout,fieldnames=vals[0]);writer.writeheader();writer.writerows(vals)
