from dual_analysis import *
from collections import Counter
ts=[t for t in json.loads(Path('work/dual.json').read_text('utf8'))['trials'] if t.get('appVersion')=='1.3']
for t in ts:
 r=analyse(t)
 def f(l):
    p=lambda a:r[l+'_'+a]
    return ' '.join([fmt(p("fps"))+'→'+fmt(p("post5_fps")),str(p("frames")),fmt(p("post5_max_gap_ms"),1),
        fmt(p("key_mean" if t.get("kind")=="video" else "yuv_grid_mean"),1)+'±'+fmt(p("key_std" if t.get("kind")=="video" else "yuv_grid_std"),1),
        fmt(p('exposure_ms'),1)+'/'+fmt(p('iso'),0)])
 print(t['index'],t['taskId'],t.get('route'),t['status'],f('main'),'|',f('wide'),r["output_pairs"],fmt(r["mid_median_us"],1),t.get("error",""),(r['main_decode_error'] or ''),Counter(a.get('activeId') for a in t.get('stats',{}).get('frames',[])))
