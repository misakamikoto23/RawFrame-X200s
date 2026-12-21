"""Paired natural slanted-edge SFR on unsharpened, linear green planes.

Both frequencies and coordinates use the *single* frame's pixel grid. A point
(x, y) maps to (2*x+.5, 2*y+.5) on the fused grid. Frequencies are not divided
by the larger output dimensions. This measures local edge rendition, not the
optical MTF of a lens or proof of recovered detail above sensor Nyquist.
"""
from collections import Counter
import math

import numpy as np
from scipy.ndimage import gaussian_filter, gaussian_filter1d


def _candidates(a):
    # Detect exclusively on the reference. Selected patches are always read
    # from the original planes; the detection blur never enters the SFR.
    h, w = (n // 32 * 32 for n in a.shape)
    d = a[:h, :w]
    d = (d[0::2, 0::2] + d[1::2, 0::2] + d[0::2, 1::2] + d[1::2, 1::2]) * .25
    gy, gx = np.gradient(gaussian_filter(d, .85))
    mag = np.hypot(gx, gy)
    def tiles(v):
        return v.reshape(h//32, 16, w//32, 16).transpose(0, 2, 1, 3).reshape(-1, 256)
    peak = tiles(mag).argmax(1)
    j, i = np.divmod(np.arange(len(peak)), w//32)
    y, x = j*16 + peak//16, i*16 + peak%16
    # Coherent signed gradients favor a clean edge over repetitive texture.
    sx, sy = tiles(gx).sum(1), tiles(gy).sum(1)
    coherence = np.hypot(sx, sy) / (tiles(mag).sum(1) + 1e-9)
    mx, my = gx[y, x], gy[y, x]
    swap = np.abs(my) > np.abs(mx)
    major, minor = np.where(swap, my, mx), np.where(swap, mx, my)
    slope = -minor / np.where(major != 0, major, 1)
    strength = mag[y, x]
    score = coherence * np.minimum(strength, .09)
    good = (strength > .012) & (coherence > .37) & (np.abs(slope) > .027) & (np.abs(slope) < .65)
    for k in np.argsort(-score, kind="stable"):
        if not good[k]:
            continue
        cx, cy = int(2*x[k]), int(2*y[k])
        if 34 <= cx < w-34 and 34 <= cy < h-34:
            yield cx, cy, bool(swap[k]), float(slope[k]), 1 if major[k] > 0 else -1


class _Reject(Exception):
    pass


def _sfr(dist, values, scale):
    # Four bins per native pixel, in physical units. Uneven phase coverage
    # (including rational slopes that leave gaps) must not be interpolated.
    rate = scale * 4
    bins = rate * 16
    k = np.floor(dist.ravel() * rate).astype(np.int32) + bins//2
    mask = (k >= 0) & (k < bins)
    k = k[mask]
    n = np.bincount(k, minlength=bins)
    if n.min() < 3:
        raise _Reject("phase_coverage")
    esf = np.bincount(k, weights=values.ravel()[mask], minlength=bins) / n
    if esf.max() > 1.055 or esf.min() < -.055:
        raise _Reject("overshoot_or_noise")
    # Central derivative, Tukey window and finite-difference correction.
    # A flat central half avoids artificially narrowing moderately soft edges.
    # No deconvolution, sharpening, resampling or extrapolation past Nyquist.
    lsf = (esf[2:] - esf[:-2]) * .5
    t = np.abs(np.linspace(-1, 1, len(lsf)))
    lsf *= .5 + .5*np.cos(np.pi*np.maximum(2*t-1, 0))
    if lsf.sum() < .62:
        raise _Reject("weak_edge")
    mag = np.abs(np.fft.rfft(lsf, n=512*rate))[:256*scale+1]
    freq = np.arange(len(mag)) / 512.
    mag /= mag[0] * np.sinc(2*freq/rate)
    if mag.max() > 1.075:
        raise _Reject("peaking")
    cross = np.flatnonzero(mag <= .5)
    if not len(cross):
        raise _Reject("no_crossing_before_nyquist")
    i = cross[0]
    if i < 35 or mag[i:].max() > .59:
        raise _Reject("unstable_sfr")
    return float((i-1 + (mag[i-1]-.5)/(mag[i-1]-mag[i]))/512)


def _edge(a, scale, x, y, slope, sign):
    # A strip spanning 41 original rows. Coordinates of each native sample
    # stay exact, including the half-pixel offset between the two grids.
    offset = (scale-1)*.5
    rows = np.arange((y-20)*scale, (y+21)*scale)
    t = (rows-offset)/scale-y
    cols = np.rint((x+slope*t)*scale+offset).astype(int)[:, None]
    cols = cols + np.arange(-13*scale, 13*scale+1)
    u = (cols-offset)/scale-x
    v = a[rows[:, None], cols].astype(np.float64)
    if not np.isfinite(v).all() or np.mean((v < .002) | (v > .96)) > .015:
        raise _Reject("clipped")
    ends = np.stack((v[:, :4*scale], v[:, -4*scale:]))
    dark, light = med = np.median(ends, axis=(1, 2))
    contrast = light-dark
    if sign * contrast < .055:
        raise _Reject("contrast")
    err = np.abs((ends-med[:, None, None])/contrast)
    if np.median(err) > .032 or np.mean(err > .10) > .045:
        raise _Reject("texture_or_noise")
    v = (v-dark)/contrast
    # Estimate the line independently on each plane using mildly smoothed
    # half-level crossings. Measure using all original, unsmoothed samples.
    g = gaussian_filter1d(v, .8*scale, axis=1)
    hit = (g[:, :-1] < .5) & (g[:, 1:] >= .5)
    good = hit.sum(1) == 1
    if good.mean() < .95:
        raise _Reject("multiple_edges")
    j = np.flatnonzero(good)
    i = hit[j].argmax(1)
    mid = u[j, i] + (.5-g[j, i]) / (scale*(g[j, i+1]-g[j, i]))
    r = t[j]
    m = (r-r.mean()) @ mid / ((r-r.mean()) @ r)
    b = mid.mean()-r.mean()*m
    error = mid-b-m*r
    if abs(b) > 3 or np.mean(error**2) > .17**2 or np.max(abs(error)) > .50:
        raise _Reject("curved_or_noisy")
    if not .045 < abs(m) < .60:
        raise _Reject("angle")
    dist = (u-b-t[:, None]*m) / math.hypot(1, m)
    if np.any(np.min(dist, axis=1) > -8) or np.any(np.max(dist, axis=1) < 8):
        raise _Reject("strip")
    return float(m), float(b), med, _sfr(dist, v, scale)


def measure(single, fused):
    """Return JSON-safe paired MTF50 measurements on linear green, clip ~1.

    Inputs are unrotated single (H,W) and fused (2H,2W) float arrays, with
    the same field of view and nominal photometric scale. Samples give matched
    edge centers, signed line angle from the stated axis and cycles per single
    pixel. Summary values are medians, ratio is the median of paired ratios.
    Fewer than three separate edges leaves summary fields null.
    """
    if single.ndim != 2 or fused.shape != tuple(2*n for n in single.shape) or min(single.shape) < 80:
        raise ValueError("Expected matched single and 2x fused 2D green planes")
    rejected = Counter()
    samples = []
    attempts = 0
    for x, y, swap, slope, sign in _candidates(single):
        if len(samples) >= 48 or attempts >= 1200:
            break
        if any((x-p["x"])**2 + (y-p["y"])**2 < 96**2 for p in samples):
            continue
        attempts += 1
        u, v = (y, x) if swap else (x, y)
        try:
            m, b, levels, f = _edge(single.T if swap else single, 1, u, v, slope, sign)
            n, c, other, g = _edge(fused.T if swap else fused, 2, u, v, m, sign)
            if abs(m-n) > .012 or abs(b-c) > .48:
                raise _Reject("motion")
            if np.max(abs(levels-other)) > .12*abs(levels[1]-levels[0])+.008:
                raise _Reject("brightness_change")
        except _Reject as exc:
            rejected[str(exc)] += 1
            continue
        axis = "x" if swap else "y"
        angle = math.degrees(math.atan(m))
        # Avoid treating many crops along one long straight line as several
        # independent edges. Compare positions on the fitted line.
        if any(p["axis"] == axis and abs(p["angle_deg"]-angle) < 1.2 and
               abs(u+b-p["y" if swap else "x"]-m*(v-p[axis])) < 4 for p in samples):
            rejected["same_edge"] += 1
            continue
        samples.append(dict(x=x if swap else x+b, y=y+b if swap else y,
                            fused_x=2*(x if swap else x+c)+.5, fused_y=2*(y+c if swap else y)+.5,
                            angle_deg=angle, axis=axis, single_mtf50_cy_per_px=f,
                            fused_mtf50_cy_per_px=g, ratio=g/f))
    result = dict(status="insufficient", reason="fewer_than_three_matched_edges",
                  count=len(samples), attempts=attempts, rejected=dict(rejected),
                  single_mtf50_cy_per_px=None, fused_mtf50_cy_per_px=None,
                  ratio=None, ratio_iqr=None, samples=samples)
    if len(samples) >= 3:
        result.update(status="ok", reason=None)
        for key in ("single_mtf50_cy_per_px", "fused_mtf50_cy_per_px", "ratio"):
            result[key] = float(np.median([p[key] for p in samples]))
        result["ratio_iqr"] = np.percentile([p["ratio"] for p in samples], [25, 75]).tolist()
    return result


def _selftest():
    """In-memory analytic edge profiles only. No capture, decoding or files."""
    import json
    from scipy.special import ndtr

    def plane(scale, sigma, *, noise=.002, shift=0., halo=0., contrast=.5):
        x = (np.arange(256*scale, dtype=np.float32)-(scale-1)*.5)/scale-128
        y = (np.arange(640*scale, dtype=np.float32)-(scale-1)*.5)/scale-320
        strips = []
        for m in (.128, -.113, .196, .079):
            dist = (x-m*y[:, None]-shift)/math.hypot(1, m)
            edge = ndtr(dist/sigma)
            edge += halo*(edge-ndtr(dist/(3*sigma)))
            strips.append(.12+contrast*edge)
        a = np.hstack(strips)
        a += np.random.default_rng(43+scale).normal(0, noise, a.shape)
        return a

    a, b = plane(1, 1.15), plane(2, .85)
    same = measure(a, plane(2, 1.15))
    assert same["status"] == "ok" and abs(same["ratio"]-1) < .02
    expected = math.sqrt(math.log(2)/2)/math.pi
    for ref, src in ((a, b), (a.T, b.T)):
        r = measure(ref, src)
        assert r["status"] == "ok" and r["count"] == 4
        assert abs(r["single_mtf50_cy_per_px"]-expected/1.15) < .003
        assert abs(r["fused_mtf50_cy_per_px"]-expected/.85) < .003
        assert abs(r["ratio"]-1.15/.85) < .02
        json.dumps(r, allow_nan=False)
    bad = [plane(2, .85, shift=1), plane(2, .85, halo=1), np.minimum(2*b, 1),
           plane(2, .85, contrast=.02), plane(2, .85, noise=.05)]
    for src in bad:
        assert measure(a, src)["status"] == "insufficient"
    assert measure(a[:, :256], b[:, :512])["status"] == "insufficient"
    print("Paired slanted-edge checks passed, matched ratio %.4f, equal blur %.4f" %
          (r["ratio"], same["ratio"]))


if __name__ == "__main__":
    _selftest()
