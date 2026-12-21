"""Cross-check RawFrame 1.2+ test timestamps, exposure, HEVC and MP4 scans.
Usage: python check_video.py MovieReports/RFTEST_... [--save]
Only summary .json and timing .csv files are required. No video is read here.
At 18 fps sensor frames are selected onto a constant playback grid. Each CSV
planned_skips is the number intentionally skipped since the previous kept frame.
Legacy 24/30 fps reports without either extra timing column are still supported.
"""
import argparse,csv,json,math,statistics
from pathlib import Path

def quantile(values,p):
    seq=sorted(values)
    return seq[max(0,math.ceil(p*len(seq))-1)]

def per_block(rows,fps=30):
    ticks=[r['timestamp_ns'] for r in rows]
    spans=[r['process_ns']/1e6 for r in rows]
    duration=(ticks[-1]-ticks[0])/1e9
    mean=statistics.fmean(spans)
    return dict(frames=len(rows),fps=(len(rows)-1)/duration if duration else 0,
                avg_ms=mean,p50_ms=quantile(spans,.5),p95_ms=quantile(spans,.95),
                p99_ms=quantile(spans,.99),max_ms=max(spans),
                max_gap_ms=max(r['delta_ns'] for r in rows)/1e6,
                over_budget=sum(r['process_ns']*fps>1000000000 for r in rows),
                max_queue=max(r['depth'] for r in rows),
                preview_fps=(rows[-1]['monitor_frames']-rows[0]['monitor_frames'])/duration if duration else 0.,
                max_thermal=max(r['thermal'] for r in rows),
                wave=sum(r['wave'] for r in rows),lut=sum(bool(r['view_mode']) for r in rows))

def check(folder):
    m=json.loads((folder/'movie.json').read_text(encoding='utf-8-sig'))
    with (folder/'frames.csv').open(encoding='utf-8-sig',newline='') as f:
        reader=csv.DictReader(f)
        columns=set(reader.fieldnames or ())
        rows=[{k:int(v) for k,v in r.items() if k!='focus_diopters' and v not in (None,'','null')} for r in reader]
    if len(rows)<2: raise ValueError('Missing processed frames')
    er=[]
    def test(condition,label):
        if not condition: er.append(label)
    n=len(rows)
    enc,mp,gpu=m.get('encoder',{}),m.get('file',{}),m.get('gpu',{})
    bench=m.get('benchmark')
    fps=m['targetFps']
    if fps not in (18,24,30): raise ValueError('Expected 18, 24 or 30 fps')
    fps=int(fps)
    pts=enc.get('presentationTimeUs',[])
    stamps=[r['timestamp_ns'] for r in rows]
    span=(stamps[-1]-stamps[0])*1e-9
    test(all(r['index']==i and r['delta_ns']==(stamps[i]-stamps[i-1] if i else 0)
             and (not i or r['delta_ns']>0) for i,r in enumerate(rows)), 'invalid time series')
    lens=int(m.get('physicalId',2))
    test(lens in (2,3) and all(r.get('physical_id')==lens for r in rows),'physical ID not confirmed')
    iso=[r.get('iso',0) for r in rows]
    exposure=[r.get('exposure_ns',0) for r in rows]
    test(min(iso)>0 and min(exposure)>0,'missing or invalid per-frame ISO / exposure metadata')
    # Allow line-time rounding, but flag a reported shutter longer than a whole frame.
    test(max(exposure)<=math.ceil(1e9/fps)+1000000,'exposure exceeds frame period')
    test(m.get('count')==n==len(pts)==enc.get('submittedFrames')==enc.get('frames')
          ==enc.get('muxedFrames')==gpu.get('frames'),'frame count differs between stages')
    rel_ns=[v-stamps[0] for v in stamps]
    planned=[r.get('planned_skips',0) for r in rows]
    has_timing=bool({'playback_us','planned_skips'} & columns)
    if fps==18 or has_timing:
        test(all('playback_us' in r and 'planned_skips' in r for r in rows),
             'playback_us and planned_skips are required on every frame')
    test(planned[0]==0 and min(planned)>=0,'invalid planned source-frame skips')
    missing=duplicates=0
    if fps==18:
        # Derive slots from sensor time, independently of both CSV playback and encoder PTS.
        # A 20 Hz source can have a legitimate 100 ms gap between retained frames.
        slots=[(dt*18+500000000)//1000000000 for dt in rel_ns]
        steps=[b-a for a,b in zip(slots,slots[1:])]
        duplicates=sum(step==0 for step in steps)
        missing=sum(max(0,step-1) for step in steps)
        gaps=sum(step>1 for step in steps)
        test(slots[0]==0 and all(step>0 for step in steps),'duplicate or reversed 18 fps slot')
        test(missing==0,'missing 18 fps playback slots')
        expected=[(slot*1000000+9)//18 for slot in slots]
        # Frames skipped after the last accepted slot have no subsequent CSV row.
        trailing=m.get('trailingSkips',0)
        test(isinstance(trailing,int) and trailing>=0,'invalid trailing skips')
        if not isinstance(trailing,int) or trailing<0: trailing=0
        total_planned=sum(planned)+trailing
        if 'plannedSkips' in m:
            test(total_planned==m['plannedSkips'],'source skip total and timeline differ')
        if 'sourceFrames' in m:
            test(n+total_planned==m['sourceFrames'],'source frame total and timeline differ')
    else:
        trailing=total_planned=0
        test(not any(planned),'unexpected planned skips at native frame rate')
        expected=[dt//1000 for dt in rel_ns]
        gaps=sum(r['delta_ns']>1500000000//fps for r in rows)
    if fps==18 or has_timing:
        test(all(r.get('playback_us')==t for r,t in zip(rows,expected)),
             'CSV playback_us differs from independently calculated timeline')
    error=max((abs(t-(p-pts[0])) for t,p in zip(expected,pts)),default=-1)
    test(error==0,'encoder timestamps differ from playback grid' if fps==18 else 'encoder timestamps differ from sensor')
    test(all(a<b for a,b in zip(pts,pts[1:])),'non-increasing encoder PTS')
    if 'fileTimestampBaseUs' in enc:
        test(pts and pts[0]==enc['fileTimestampBaseUs'],'MP4 timestamp base and encoder differ')
    jumps=sum(b['frame_number']!=a['frame_number']+1+(planned[i] if fps==18 else 0)
              for i,(a,b) in enumerate(zip(rows,rows[1:]),1))
    test(jumps==m.get('missed')==m.get('frameJumps')==0,'capture number jumps or rejected frames')
    test(gaps==m.get('gaps')==0,'device playback gaps' if fps==18 else 'sensor interval over 1.5x nominal period')
    test(m.get('finalized') and enc.get('valid') and enc.get('eos') and enc.get('muxFinalized'),'muxer / encoder status')
    rf=m.get('profile')=='RFLOG'
    test(enc.get('spsLumaBits')==enc.get('spsChromaBits')==10 and enc.get('spsProfileIdc')==2
         and enc.get('spsFullRange')==1 and enc.get('spsMatrix')==(9 if rf else 1) and not enc.get('hdrTagged'),'colour or Main10 signaling')
    if rf:
        test(enc.get('spsPrimaries')==9 and enc.get('spsTransfer')==2 and enc.get('spsChromaFormatIdc')==1,'RF-Log v1 CICP')
    if rf or 'embeddedLogVerified' in m:
        tag=m.get('logMetadata') or {}
        test(m.get('embeddedLogVerified') and tag.get('schema')=='org.rawframe.log/1'
             and tag.get('profile')==m.get('profile') and tag.get('range')=='full','in-file Log metadata')
    test(enc.get('spsWidth')==3840 and enc.get('spsHeight')==2160,'coded dimensions')
    test(enc.get('inputType')=='P010' and not enc.get('nonIncreasingPts'),'encoder input or PTS order')
    test(not enc.get('gapCount'),'encoder PTS interval over 1.5x nominal period')
    if bench:
        test(pts and mp.get('frames')==n and mp.get('valid') and mp.get('sampleTableValid')
             and mp.get('width')==3840 and mp.get('height')==2160,'MP4 sample table or playback')
        test(mp.get('decodedFirst') and mp.get('decodedLast'),'decoder head/tail')
        test(mp.get('nonIncreasing')==0,'MP4 timestamp order')
        test(mp.get('gapCount')==0,'MP4 interval over 1.5x nominal period')
        test(mp.get('bytes')==m.get('bytes') and mp.get('bytes',0)>0,'movie file size')
        test(mp.get('spsLumaBits')==mp.get('spsChromaBits')==10,'MP4 Main10')
        test(abs(mp.get('spanUs',0)-expected[-1])<1000,'MP4 and expected playback duration drift')
        target_ms=m.get('targetMs') or 600000
        test(abs(mp.get('durationUs',0)-target_ms*1000)<=1000000 and abs(mp.get('fps',0)-fps)<.15,
             'benchmark duration or target frame rate')
        test(not m.get('published') and m.get('removed'),'automatic test cleanup')
    else:
        test(m.get('published'),'normal movie not published')
    test(not m.get('note'),'device stop reason: '+str(m.get('note','')))
    duration=mp.get('durationUs',expected[-1]+1e6/fps)/1e6
    blocks={}
    for r in rows:
        idx=min(9,(r['timestamp_ns']-stamps[0])//60000000000) if bench else (r['timestamp_ns']-stamps[0])//60000000000
        blocks.setdefault(idx,[]).append(r)
    table=[]
    pulses=m.get('pulses',[])
    for k,chunk in blocks.items():
        temp=[p['tempTenths']/10 for p in pulses if p['wallMs']//60000==k and p['tempTenths']>=0]
        table.append(dict(minute=int(k)+1,**per_block(chunk,fps),peak_battery_c=max(temp) if temp else None))
    gray=sum(not r['view_mode'] for r in rows)
    aids=dict(zebra_values=sorted({r['zebra'] for r in rows}),wave_frames=sum(r['wave'] for r in rows),
              view_switches=sum(a['view_mode']!=b['view_mode'] for a,b in zip(rows,rows[1:])),
              manual_400_frames=sum(abs(v-400)<10 for v in iso),
              manual_60_frames=sum(abs(v-1e9/60)<150000 for v in exposure))
    if bench:
        test(aids['wave_frames']>0 and max(aids['zebra_values'])>0 and min(aids['manual_60_frames'],
             aids['manual_400_frames'])>0 and 0<gray<n,'expected monitoring / exposure controls not exercised')
        aids['differences_from_start_preset']=[]
        for match, name in [(aids['wave_frames']==n,'waveform'),(aids['zebra_values']==[70],'zebra 70%'),
                            (aids['manual_60_frames']==n,'1/60 s'),(aids['manual_400_frames']==n,'ISO 400'),
                            (aids['view_switches']==2 and rows[0]['view_mode']==rows[-1]['view_mode']==0,'two preview switches')]:
            if not match:aids['differences_from_start_preset'].append(name)
    res=dict(id=m['id'],issues=er,controls=aids,**per_block(rows,fps),duration_s=duration,pts_error_us=error,sequence_jumps=jumps,
             target_fps=fps,planned_skips=total_planned,trailing_skips=trailing,
             source_fps=m.get('sourceFps'),missing_slots=missing,duplicate_slots=duplicates,
             playback_fps=(len(pts)-1)*1e6/(pts[-1]-pts[0]) if len(pts)>1 and pts[-1]>pts[0] else 0,
             sensor_span_s=span,max_retime_us=max(abs(t*1000-dt) for t,dt in zip(expected,rel_ns))/1000,
             long_intervals=gaps,overhead_frames=m.get('missed'),gray=gray,bitrate_mbps=8e-6*m['bytes']/duration if duration>0 else 0.,
             bytes=m['bytes'],thermal_start=m.get('thermalStart'),thermal_peak=max(m.get('thermalPeak',0),m.get('thermalEnd',0)),
             min_iso=min(iso),max_iso=max(iso),
             min_exposure_ns=min(exposure),max_exposure_ns=max(exposure),
             minutes=table)
    return res

if __name__=='__main__':
    ap=argparse.ArgumentParser()
    ap.add_argument('folder',type=Path)
    ap.add_argument('--save',action='store_true')
    opts=ap.parse_args()
    result=check(opts.folder)
    if opts.save:
        (opts.folder/'checked.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf8')
        with (opts.folder/'minutes.csv').open('w',newline='',encoding='utf-8-sig') as out:
            w=csv.DictWriter(out,fieldnames=result['minutes'][0].keys());w.writeheader();w.writerows(result['minutes'])
    print(json.dumps({k:v for k,v in result.items() if k!='minutes'},ensure_ascii=False,indent=2))
    raise SystemExit(1 if result['issues'] else 0)
