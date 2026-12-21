"""Generate a synthetic RF-Log v1 signal and verify Java MP4 tagging and LUT output.

Run with a new output directory, JDK 17, ffmpeg with libx265, and ffprobe.
The chart uses no footage or device. Requires only the Python standard library.
"""
from pathlib import Path
import json
import os
import struct
import subprocess as sp
import sys
import monitor_lut as lut

HERE = Path(__file__).resolve().parent
JAVA_SRC = HERE.parent / "src/lab/x200s/raw"
GRAY = (0, .005, .01, .02, .045, .09, .18, .36, .72, .90, 1., 2.50)
COLORS = ((.72,.02,.02), (.72,.72,.02), (.02,.72,.02), (.02,.72,.72), (.02,.02,.72),
          (.72,.02,.72), (.63,.32,.21), (.31,.13,.08), (.08,.22,.04), (.04,.15,.55),
          (.80,.33,.05), (.18,.18,.18))
TO2020 = ((.627403895935,.329283038378,.043313065687),
          (.069097289358,.919540395075,.011362315566),
          (.016391438875,.088013307877,.895595253248))
W, H = 3840, 2160


def yuv(rgb):
    r,g,b = [lut.encode(sum(x*y for x,y in zip(rgb,row)),'RFLOG') for row in TO2020]
    y = .2627*r+.678*g+.0593*b
    return tuple(round(v) for v in (y,512+(b-y)/1.8814,512+(r-y)/1.4746))


def frame():
    bars = [[yuv((v,)*3) for v in GRAY], [yuv(rgb) for rgb in COLORS]]
    assert [bars[0][i][0] for i in (0,6,9)] == [64,401,659]
    planes = []
    for p,sub in enumerate((1,2,2)):
        line = lambda t: b''.join(struct.pack('<H',v[p])*(W//12//sub) for v in t)
        ramp = [round(64+850*i/(W-1)) if not p else 512 for i in range(W//sub)]
        planes.append(line(bars[0])*(720//sub)+line(bars[1])*(720//sub)
                      +struct.pack('<%dH'%len(ramp),*ramp)*(720//sub))
    return b''.join(planes)


def main(folder):
    folder.mkdir(parents=True,exist_ok=False)
    os.chdir(folder)
    def tool(t):
        return str(Path(os.environ['JAVA_HOME'])/'bin'/t) if os.getenv('JAVA_HOME') else t
    sp.run([tool('javac'),'-encoding','UTF-8','-d','classes',
            *[JAVA_SRC/(n+'.java') for n in ('LogMetadata','LogProfile','LogPayload','Mp4Color')],
            HERE/'LogMetadataTest.java',HERE/'Mp4ColorTest.java',HERE/'RFLogTest.java'],check=True)
    java = [tool('java'),'-cp','classes']
    sp.run(java+['lab.x200s.raw.RFLogTest','RFLOG.json'],check=True)
    original, tagged = 'base.mp4','RF-Log-test.mp4'
    ff = ['ffmpeg','-v','error','-nostdin']
    opts = 'pools=4:frame-threads=2:log-level=error:lossless=1:bframes=0:keyint=30'
    opts += ':range=full:colorprim=9:transfer=2:colormatrix=9'
    sp.run(ff+['-f','rawvideo','-pixel_format','yuv420p10le','-video_size','3840x2160',
               '-framerate','30','-color_range','pc','-colorspace','bt2020nc',
               '-color_primaries','bt2020','-color_trc','unknown','-i','pipe:0',
               '-vf','setparams=range=full:color_primaries=bt2020:colorspace=bt2020nc,loop=loop=29:size=1:start=0,setpts=N/(30*TB)',
               '-frames:v','30','-an','-c:v','libx265','-preset','ultrafast','-pix_fmt','yuv420p10le',
               '-x265-params',opts,'-tag:v','hvc1','-color_range','pc','-colorspace','bt2020nc',
               '-color_primaries','bt2020','-color_trc','unknown','-movflags','+faststart+write_colr',
               original],input=frame(),check=True)
    # Match the app's write order. The HEVC stream is generated with known VUI tags.
    fixed = 'color-checked.mp4'
    sp.run(java+['lab.x200s.raw.Mp4ColorTest',original,fixed],check=True)
    sp.run(java+['lab.x200s.raw.LogMetadataTest',fixed,tagged,'RFLOG.json'],check=True)
    assert Path(tagged).read_bytes().startswith(Path(fixed).read_bytes())
    assert b'colrnclx\0\x09\0\x02\0\x09\x80' in Path(fixed).read_bytes()
    sp.run([sys.executable,'-B',HERE/'resolve/RawFrame_RFLog.py','--inspect',tagged],check=True)
    fields = dict(profile='Main 10',width=W,height=H,pix_fmt='yuv420p10le',color_range='pc',
                  color_space='bt2020nc',color_primaries='bt2020',r_frame_rate='30/1',nb_frames='30')
    stream=json.loads(sp.check_output(['ffprobe','-v','error','-select_streams','v:0','-show_entries',
        'stream='+','.join(fields)+',color_transfer','-of','json',tagged]))['streams'][0]
    print(stream,flush=True)
    assert all(stream.get(k)==v for k,v in fields.items())
    assert stream.get('color_transfer','unknown')=='unknown'
    def hashes(path):
        return sp.check_output(ff+['-i',path,'-map','0:v','-f','framemd5','-'])
    assert hashes(original)==hashes(tagged)
    print('All 30 decoded frame checksums match after tagging')
    raw = sp.check_output(ff+['-i',tagged,'-frames:v','1','-pix_fmt','yuv420p10le','-f','rawvideo','pipe:1'])
    assert raw==frame(), 'YUV samples changed from source pattern'
    cube = 'RawFrame_RFLOG_Soft709.cube'
    sp.run([sys.executable,'-B',HERE/'monitor_lut.py',cube,'--profile','RFLOG'],check=True)
    vf = 'scale=in_color_matrix=bt2020:in_range=full:out_range=full,format=gbrp16le,'
    vf += 'lut3d=file='+cube+':interp=tetrahedral,format=rgb48le'
    pixels = sp.check_output(ff+['-i',tagged,'-vf',vf,'-frames:v','1','-f','rawvideo','pipe:1'])
    for j,refs in enumerate(([ (v,)*3 for v in GRAY ],COLORS)):
        err=0.
        for i,rgb in enumerate(refs):
            got=struct.unpack_from('<3H',pixels,6*((360+720*j)*W+160+320*i))
            err=max(err,max(abs(u/65535-lut.oetf(v)) for u,v in zip(got,rgb)))
        print(('Gray','Color')[j],'max RGB error in 10-bit units',round(err*1023,3))
        assert err*1023 < (5 if not j else 16)


if __name__=='__main__':
    main(Path(sys.argv[1]).resolve())
