"""Cross-check RAW -> S-Log3 measurements with a separate double precision reference.
Python 3.9+, no dependencies. Reads slog3.json or the exported camera report.
With no argument prints a theoretical calibration table.
"""
import json
import math
import sys
from pathlib import Path


def solve(matrix, rhs):
    """3x3 linear solve with partial pivoting."""
    aug = [list(row) + [val] for row, val in zip(matrix, rhs)]
    for i in range(3):
        pivot = max(range(i,3), key=lambda r: abs(aug[r][i]))
        aug[i], aug[pivot] = aug[pivot], aug[i]
        aug[i] = [x / aug[i][i] for x in aug[i]]
        for j in range(3):
            if j != i:
                aug[j] = [a - aug[j][i] * b for a,b in zip(aug[j], aug[i])]
    return [line[-1] for line in aug]


def xyz(primaries):
    p = list(zip(*[(x,y,1-x-y) for x,y in primaries]))
    scale = solve(p, [0.3127/0.329,1.0,0.3583/0.329])
    return [[v * s for v,s in zip(row,scale)] for row in p]


SRGB = xyz([(.64,.33),(.30,.60),(.15,.06)])
CINE = xyz([(.766,.275),(.225,.800),(.089,-.087)])
M = [list(r) for r in zip(*(solve(CINE, p) for p in zip(*SRGB)))]


def cv(x):
    """Sony S-Log3 OETF, 10-bit full range."""
    if x < .01125:
        value = x * (171.2102946929 - 95) / .01125 + 95
    else:
        value = 420 + 261.5 * math.log10((x + .01)/.19)
    return max(0, min(value,1023))


def quant(x):
    return int(max(0,min(1023,math.floor(x+.5))))


def p010(rgb):
    r,g,b = [cv(sum(v*x for v,x in zip(row,rgb))) for row in M]
    y = .2126*r + .7152*g + .0722*b
    return [quant(y),quant(512+(b-y)/1.8556),quant(512+(r-y)/1.5748)]


def reference():
    table = [(x,quant(cv(x))) for x in (0,.01125,.18,.9,1,2,4,8,16,32)]
    if [c for _,c in table] != [95,171,420,598,610,688,766,845,924,1002]:
        raise ValueError("reference code mismatch")
    return dict(srgb_to_sgamut3cine=M, gray_X_and_code=table)


def inspect(trial):
    require = []
    if 'output' not in trial:
        raise ValueError(trial.get('error',trial.get('summary','no output')))
    inp, gpu, out = (trial[k] for k in ('input','gpu','output'))
    def check(name, passed):
        if not passed:
            require.append(name)
    given = gpu['linearSrgbToSGamut3CineRowMajor']
    mmax = max(abs(v-w) for v,w in zip(given,sum(M,[])))
    check('color matrix', len(given)==9 and mmax<1e-8)
    anchors = gpu['anchors']['points']
    check('synthetic sample counts', len(anchors)==16 and gpu['ramp']['samples']==1024)
    cv_max = max(abs(a-b) for pt in anchors for a,b in zip(pt['gpuYUV'],p010(pt['linearRGB'])))
    check('code value accuracy', cv_max<=1 and gpu['ramp']['maxErrorIn10BitCodes']<=1)
    codes = [pt['gpuYUV'][0] for pt in anchors[:10]]
    check('S-Log3 reference grays', codes==[n for _,n in reference()['gray_X_and_code']])
    check('ramp continuity', gpu['ramp']['reversals']==0)
    check('P010 alignment', all(gpu[k].get('invalidPadding',1)==0
                                for k in ('ramp','anchors','outputSample0','outputSample16')))
    check('Main10', out.get('main10') and out.get('spsLumaBits')==out.get('spsChromaBits')==10
          and (out.get('spsWidth'),out.get('spsHeight'))==(3840,2160))
    check('transport VUI', out.get('spsFullRange')==1 and out.get('spsMatrix')==1 and not out.get('hdrTagged'))
    times,pts=inp['timestampsNs'],out['presentationTimeUs']
    n=len(times)
    check('same frame counts', n==len(pts)==out['submittedFrames']==gpu['frames']==inp['frames']==out['frames'])
    check('camera calibration metadata',gpu['wbFrames']==gpu['matrixFrames']==n)
    check('camera ID and size',inp['activePhysicalId']=='2' and inp['verifiedMainFrames']==n and
          (inp['width'],inp['height'])==(4096,3072))
    check('camera failures', all(inp[k]==0 for k in ('captureFailures','buffersLost','unmatched',
          'skippedFrameNumbers','missingTimestamps','duplicateResults','nonIncreasing','evictedResults')))
    delta=[b-a for a,b in zip(times,times[1:])]
    off=max(abs((a-times[0])//1000-(b-pts[0])) for a,b in zip(times,pts))
    fps = (n-1)*1e9/(times[-1]-times[0])
    check('capture cadence', n>=870 and min(delta)>0 and max(delta)<=50000000 and abs(fps-30)<=.3)
    check('wall throughput', inp['wallFps']>=29.4 and out['deliveryFps']>=29.4)
    check('timeline',off<=1 and out['gapCount']==out['nonIncreasingPts']==0)
    return dict(issues=require,frames=n,fps=fps,target_fps=30,sensor_max_gap_ms=max(delta)/1e6,
        pts_max_abs_error_us=off,mean_process_ms=trial['processWall']['meanMs'],
        p95_process_ms=trial['processWall']['p95Ms'],gpu_draw=gpu['gpuDrawTimer'],
        matrix_error_max=mmax,anchors_error_max=cv_max,gray_codes=codes,
        rate_megabits_s=out['encodedBytes']*8*fps/n/1e6,sps_transfer=out.get('spsTransfer'),
        note='S-Gamut3.Cine + S-Log3 require manual interpretation. Code values tested before lossy HEVC.')


if __name__=='__main__':
    if len(sys.argv)==1:
        print(json.dumps(reference(),indent=2))
    else:
        result=[]
        for arg in sys.argv[1:]:
            data=json.loads(Path(arg).read_text(encoding='utf-8-sig'))
            if isinstance(data,dict):
                data=data.get('trials',[data])
            for trial in data:
                if trial.get('method')=='RAW-SLog3-30p-30s':
                    result.append(inspect(trial))
        if not result:
            raise SystemExit('No S-Log3 trial found')
        print(json.dumps(result,indent=2))
        sys.exit(int(any(r['issues'] for r in result)))
