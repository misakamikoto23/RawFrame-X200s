"""Scene-specific tests for a RAW exposure and a linear Shift DNG.

Run this file directly for deterministic synthetic checks. No file I/O or device
connection. The two RGB images must share the same linear scale, WB and primaries.
"""
import math
import numpy as np


def _blocks(a, n):
    h, w = a.shape
    return a[:h//n*n, :w//n*n].reshape(h//n, n, w//n, n).transpose(0, 2, 1, 3)


def _y(rgb):
    return .2126*rgb[..., 0] + .7152*rgb[..., 1] + .0722*rgb[..., 2]


def _flat_stats(p):
    # Per-patch high-pass residual. The normalization gives unit RMS for
    # independent white noise. Demosaicing and fusion change its spectrum.
    center = p[:, 1:-1, 1:-1]
    hp = (center - .25*(p[:, :-2, 1:-1] + p[:, 2:, 1:-1]
                        + p[:, 1:-1, :-2] + p[:, 1:-1, 2:])) / math.sqrt(1.25)
    hp = hp.reshape(len(p), 900)
    hp -= np.median(hp, axis=1)[:, None]
    sigma = np.median(np.abs(hp), axis=1) * 1.4826022
    level = p.mean((1, 2))
    # A smooth gradient, edge or low-frequency texture can also have a tiny
    # high-pass median. Reject using the spread of sixteen 8x8 means.
    coarse = p.reshape(-1, 4, 8, 4, 8).mean((2, 4))
    flat = (np.ptp(coarse, axis=(1, 2)) < np.maximum(.07*level, sigma))
    flat &= (np.abs(hp) > 4.5*sigma[:, None]).sum(1) <= 4
    flat &= (p <= 0).sum((1, 2)) < 10
    flat &= sigma > 1e-6
    # Strong periodic fine texture (or a Bayer artifact) can disappear on
    # downsampling. Reject it even if only one of the images still has it.
    band = hp.reshape(-1, 30, 30)
    for axis in (1, 2):
        first, last = np.split(band, 2, axis=axis)
        dot = (first*last).sum((1, 2))
        power = (first*first).sum((1, 2))*(last*last).sum((1, 2))
        flat &= np.abs(dot) < .4*np.sqrt(power)
    return hp, sigma, flat


def _shadows(a, b, sensor):
    pa, pb = _blocks(a, 32), _blocks(b, 32)
    sa, sb = pa.mean((2, 3)), pb.mean((2, 3))
    dark = (sa >= .005) & (sa <= .09)
    matched = dark & (np.abs(sa-sb) <= .07*sa) & (_blocks(sensor, 32).max((2, 3)) < .98)
    if not matched.any():
        return int(dark.sum()), 0, np.empty((0, 3))
    ha, na, fa = _flat_stats(pa[matched])
    hb, nb, fb = _flat_stats(pb[matched])
    # A shared pattern is likely real detail, fixed noise or a fallback to the
    # reference. None is reliable evidence of independent noise reduction.
    cross = (ha*hb).sum(1)
    keep = fa & fb & (np.abs(cross) < .6*np.sqrt((ha*ha).sum(1)*(hb*hb).sum(1)))
    ratio = (na[keep]/sa[matched][keep]) / (nb[keep]/sb[matched][keep])
    return int(dark.sum()), int(matched.sum()), np.column_stack((na[keep], nb[keep], ratio))


def measure(single, fused, sensor, short=None):
    """Compare float arrays in place on their original alignment, in strips.

    single and optional warped short are H x W x 3 linear Rec.709, normalized
    to the reference exposure. fused is 2H x 2W x 3 with 8192 DNG codes already
    divided out. sensor is H x W normalized Bayer before WB. Invalid warped
    borders may be NaN. Return JSON-safe Python scalars, with None for unknowns.
    """
    if sensor.ndim != 2:
        raise ValueError("sensor must be a 2D normalized mosaic")
    h, w = sensor.shape
    if min(h, w) < 4 or single.shape != (h, w, 3) or fused.shape != (2*h, 2*w, 3):
        raise ValueError("expected sensor HxW, reference HxWx3 and DNG 2Hx2Wx3")
    if short is not None and short.shape != single.shape:
        raise ValueError("short exposure must be warped to the reference grid")
    clipped = partial = full = cells = blocks = recovered = count_dark = count_matched = 0
    finite_sites = dng_clipped = 0
    gains, patches, calibration, differences = [], [], [], []
    # Avoid constructing another full-resolution float RGB copy of a 50 MP DNG.
    with np.errstate(invalid='ignore', divide='ignore'):
        for y in range(0, h, 128):
            raw = np.asarray(sensor[y:y+128], np.float32)
            src = np.asarray(single[y:y+128], np.float32)
            hi = np.asarray(fused[2*y:2*y+256], np.float32)
            # Box-filter 2x2 OUTPUT pixels onto each reference sensor site.
            a = _y(src)
            b = _blocks(_y(hi), 2).mean((2, 3))
            valid = np.isfinite(raw)
            sat = valid & (raw >= .999)
            clipped += int(sat.sum())
            finite_sites += int(valid.sum())
            n = _blocks(sat, 2).sum((2, 3))
            cells += n.size
            full += int((n == 4).sum())
            partial += int(((n > 0) & (n < 4)).sum())
            # 4x4 sites = four completely saturated Bayer cells. A bright
            # post-WB channel or a white-looking JPEG alone is not clipping.
            core = _blocks(sat, 4).all((2, 3))
            blocks += int(core.sum())
            ceiling = _blocks((hi >= 65534/8192).any(2), 8).any((2, 3))
            dng_clipped += int((core & ceiling).sum())
            base = _blocks(a, 4).mean((2, 3))
            merged = _blocks(b, 4).mean((2, 3))
            delta = np.log2(merged / base)
            mid = ((base >= .10) & (base <= .40) & np.isfinite(delta)
                   & (_blocks(raw, 4).max((2, 3)) < .85))
            calibration.append(delta[mid])
            candidate = core & ~ceiling & (base > .05) & np.isfinite(delta) & (delta >= .10)
            recovered += int(candidate.sum())
            if short is not None:
                check = _blocks(_y(np.asarray(short[y:y+128], np.float32)), 4).mean((2, 3))
                other = np.log2(check/base)
                candidate &= np.isfinite(other) & (other >= .10) & (np.abs(delta-other) <= .12)
                # Check variation separately. A uniform raised plateau alone
                # does not demonstrate that the merged image retains texture.
                for axis in (0, 1):
                    mask = candidate.swapaxes(0, axis)
                    both = mask[1:] & mask[:-1]
                    d = np.diff(np.log2(check.swapaxes(0, axis)), axis=0)
                    k = both & (np.abs(d) >= .04)
                    m = np.diff(np.log2(merged.swapaxes(0, axis)), axis=0)
                    gain = delta.swapaxes(0, axis)
                    bright = np.maximum(gain[1:], gain[:-1])
                    differences.append(np.column_stack((d[k], m[k], bright[k])))
            gains.append(delta[candidate])
            dark, matched, patch = _shadows(a, b, raw)
            count_dark += dark
            count_matched += matched
            patches.append(patch)

    ev = np.concatenate(gains)
    levels = np.concatenate(calibration)
    mid_ev = float(np.median(levels)) if len(levels) >= 64 else None
    comparable = mid_ev is None or abs(mid_ev) <= .10
    sufficient = comparable and len(ev) >= 16
    edges = np.concatenate(differences) if differences else np.empty((0, 3))
    contrast = detail_ev = None
    if len(edges) >= 32 and comparable:
        # Count only contrasts that agree in sign and roughly in amplitude.
        r = edges[:, 1]/edges[:, 0]
        agrees = (r >= .5) & (r <= 1.5)
        contrast = float(np.mean(agrees))
        if agrees.sum() >= 32 and contrast >= .75:
            detail_ev = float(np.percentile(edges[agrees, 2], 95))
    p = np.concatenate(patches)
    enough = comparable and len(p) >= 8
    ratio = float(np.median(p[:, 2])) if enough else None
    notes = [
        "Scene estimates only. Do not add the highlight and noise metrics into a sensor DR rating.",
        "Headroom measures local luma gain in fully clipped 4x4 cores. Partial clipping is excluded.",
        "Only detail_ev_p95 checks short-exposure contrast. A brighter plateau alone does not establish highlight detail.",
        "Flat-patch luma residuals include processing and blur. Less residual energy need not mean more shadow detail.",
        "Null indicates insufficient comparable evidence, not zero improvement.",
    ]
    if short is None:
        notes.append("No short exposure check. Brightening alone cannot demonstrate recovered detail.")
    else:
        notes.append("The short exposure may contribute to the merge and may itself clip. Registration errors can affect agreement.")
    if not comparable:
        notes.append("Midtones differ by more than 0.10 EV. Verify exposure, WB, color matrix and image alignment.")
    elif mid_ev is None:
        notes.append("Too few midtone blocks to verify the supplied common exposure scale.")
    return {
        "midtones_ev": mid_ev,
        "highlights": {
            "clipped_sites_pct": 100*clipped/finite_sites if finite_sites else None,
            "fully_clipped_cells_pct": 100*full/cells,
            "partially_clipped_cells_pct": 100*partial/cells,
            "clipped_blocks": blocks,
            "dng_ceiling_blocks": dng_clipped,
            "recovered_blocks": recovered,
            "corroborated_blocks": int(len(ev)) if short is not None else None,
            "basis": "short_agreement" if short is not None else "unverified_luma_gain",
            "headroom_ev_p50": float(np.median(ev)) if sufficient else None,
            "headroom_ev_p95": float(np.percentile(ev, 95)) if sufficient else None,
            "contrast_pairs": int(len(edges)) if short is not None else None,
            "contrast_agreement_fraction": contrast,
            "detail_ev_p95": detail_ev,
        },
        "shadows": {
            "dark_patches": count_dark,
            "matched_patches": count_matched,
            "flat_patches": int(len(p)),
            "single_sigma": float(np.median(p[:, 0])) if enough else None,
            "fused_sigma": float(np.median(p[:, 1])) if enough else None,
            "noise_ratio": ratio,
            "noise_ratio_p25": float(np.percentile(p[:, 2], 25)) if enough else None,
            "noise_ratio_p75": float(np.percentile(p[:, 2], 75)) if enough else None,
            "reduction_db": 20*math.log10(ratio) if enough else None,
        },
        "caveats": notes,
    }


def _test():
    import json
    rng = np.random.default_rng(50)
    a = np.full((256, 320), .18, np.float32)
    b = a.copy()
    a[:128] = rng.normal(.035, .002, a[:128].shape)
    b[:128] = rng.normal(.035, .001, b[:128].shape)
    a[128:192] = 1
    b[128:192] = 1.5 + .125*((np.arange(320)//4) % 2)
    mosaic = a.copy()
    mosaic[192::2, ::2] = 1  # WB cannot turn one saturated site into a white core.

    def rgb(x):
        return np.repeat(x[..., None], 3, axis=2)

    def run(short=None):
        result = measure(rgb(a), rgb(b.repeat(2, 0).repeat(2, 1)), mosaic,
                         None if short is None else rgb(short))
        json.dumps(result, allow_nan=False)
        return result['highlights'], result['shadows']

    high, low = run(b)
    assert high['clipped_blocks'] == high['corroborated_blocks'] == 1280
    assert abs(high['headroom_ev_p95'] - math.log2(1.625)) < .001
    assert high['contrast_agreement_fraction'] == 1
    assert abs(high['detail_ev_p95'] - math.log2(1.625)) < .001
    assert 1.8 < low['noise_ratio'] < 2.2 and 5 < low['reduction_db'] < 7
    assert run()[0]['corroborated_blocks'] is None
    assert run(a)[0]['headroom_ev_p95'] is None
    a[:128] = .03 + .01*(np.indices((128, 320)).sum(axis=0) % 2)
    assert run(b)[1]['noise_ratio'] is None
    check = b.copy()
    b[128:192] = 1.5625
    assert run(check)[0]['detail_ev_p95'] is None
    b[128:192] = 1.5
    assert run(b)[0]['contrast_agreement_fraction'] is None
    b[128:192] = 65535/8192
    assert run(b)[0]['recovered_blocks'] == 0
    mosaic[:] = .18
    assert run()[0]['headroom_ev_p95'] is None
    print("Synthetic range checks passed", high, low)


if __name__ == '__main__':
    _test()
