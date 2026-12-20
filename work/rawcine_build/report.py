from pathlib import Path
import json,sys,csv,statistics,math
SELF=Path(__file__).resolve().parent
ROOT=SELF.parent.parent
sys.path.insert(0,str(SELF.parent/'rawcine/tools'))
from check_video import per_block
def generate(t,out):
    def read(name):return json.loads((t/name).read_text('utf-8-sig'))
    x=read('checked.json');m=read('movie.json')
    with (t/'frames.csv').open(encoding='utf-8-sig') as file:
        rows=[{k:int(v) for k,v in r.items() if k!='focus_diopters' and v!='null'} for r in csv.DictReader(file)]
    o=m.get('encoder',{});f=m.get('file',{});pp=m['pulses']
    samples=[]
    first=rows[0]['timestamp_ns']
    peaks=[p['tempTenths']/10 for p in pp]+[m['endTempTenths']/10]
    seconds=round(x['duration_s'])
    count=max(1,round(seconds/5))
    pieces=[[] for _ in range(count)]
    for r in rows:
        k=int((r['timestamp_ns']-first)/5e9)
        pieces[min(count-1,k)].append(r)
    for i,part in enumerate(pieces):
        if len(part)<2:continue
        a=per_block(part)
        temp=min(pp,key=lambda p:abs(p['wallMs']-(i*5000+2500)))['tempTenths']/10
        samples.append([i*5,(i+1)*5 if i+1<count else seconds,round(a['avg_ms'],4),round(a['fps'],5),temp,round(a['preview_fps'],4),round(a['p95_ms'],4),int(a['lut']>a['frames']/2)])
    frames=x['frames'];duration=x["duration_s"]; rate=x['fps']
    runtime=f'{duration//60:.0f} 分 {duration%60:04.1f} 秒' if round(duration%60,1)<60 else f'{duration//60+1:.0f} 分 00.0 秒'
    controls=x['controls'];zvals='、'.join(f'{v}%' if v else '关闭' for v in controls['zebra_values'])
    span=f"{duration:.3f} 秒"
    yn=lambda v:'通过' if v else '未确认'
    title='4K30 录到 9 分 40 秒时触发热保护'
    lead=f"10 分钟长测未通过。系统在录制约 {span} 后报告临界热状态，应用停止采集并正常完成封装。传感器、编码器和 MP4 都有 {frames:,} 帧。手机已解码首尾并清理临时文件。"
    monitor_ms=m.get('gpu',{}).get('monitorPushWall',{}).get('meanMs',0)
    cards=[['成片帧率',f"{f.get('fps',0):.3f}",'fps · 读取 MP4 采样表'],
           ['平均处理耗时',f"{x['avg_ms']:.2f} ms",f"P95 为 {x['p95_ms']:.2f} ms"],
           ['文件大小',f"{x['bytes']/1e9:.2f} GB",f"含封装约 {x['bitrate_mbps']:.2f} Mbit/s"],
           ['电池温度峰值',f"{max(peaks):.1f} °C",f"起始 {peaks[0]:.1f} °C · 结束 {peaks[-1]:.1f} °C"]]
    facts=[['编码 / 封装帧数',f"{o.get('frames',0):,} / {o.get('muxedFrames',0):,}"],
           ['帧号跳变 / 长间隔',f"{x['sequence_jumps']} / {x['long_intervals']}"],
           ['传感器至编码器最大时间误差',f"{x['pts_error_us']} µs"],
           ['MP4 最大帧间隔',f"{f.get('maxGapUs',0)/1000:.3f} ms"],
           ['MP4 关键帧',f"{f.get('syncFrames',0)} 帧"],
           ['首帧 / 尾帧解码',yn(f.get('decodedFirst'))+' / '+yn(f.get('decodedLast'))],
           ['10 位全范围',yn(f.get('spsLumaBits')==10 and f.get('spsFullRange')==1)],
           ['监看帧率',f"{x['preview_fps']:.2f} fps"]]
    assert frames==17407 and f['valid'] and m['removed'] and x['sequence_jumps']==0 and x['long_intervals']==1
    explain=(f"第 7 分 47 秒附近，传感器帧间隔达到 66.665 ms，约为正常间隔的两倍。相邻帧号连续，编码器保留了这个间隔。"
             f"处理耗时超过 33.33 ms 的有 {x['over_budget']:,} 帧，队列峰值为 {x['max_queue']} 帧。全程固定 ISO 400、1/60 秒，监看切换 {controls['view_switches']} 次，斑马阈值出现过 {zvals}。")
    footer=f"{m['id']}　·　{m['build']}　·　1.2 实测。自 1.2.1 起，触发临界热保护时会自动释放相机。1.4 尚未复测长录。S-Gamut3.Cine / S-Log3，单视频轨，无音频。图表每 5 秒汇总，横轴单位为分钟。仅包含测量数据。"
    d=dict(heading=title,lead=lead,explain=explain,footer=footer,cards=cards,facts=facts,minutes=x['minutes'],samples=samples)
    data=json.dumps(d,ensure_ascii=False,allow_nan=False,separators=(',',':')).replace('</','<\\/')
    out.write_text((SELF/'chart.html').read_text('utf8').replace('__REPORT__',data),encoding='utf8')
if __name__=='__main__':generate(Path(sys.argv[1]),Path(sys.argv[2]))
