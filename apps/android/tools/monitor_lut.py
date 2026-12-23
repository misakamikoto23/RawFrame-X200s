"""Export the stock RawFrame log-to-Rec.709 soft-monitor LUTs.

python monitor_lut.py output.cube                    # original S-Log3 CLI
python monitor_lut.py output.cube --profile LOGC3    # one selected curve
python monitor_lut.py --all luts                      # RF-Log 65^3, four 33^3

A cube expects full-range RGB channel values, before other color transforms.
The phone uses 8-bit nodes at min(32*i,1023). Desktop software interpolates
floating values at equally spaced normalized lattice points including 1.
No third-party packages are required.
"""
import argparse
import math
from pathlib import Path


PROFILES = ('SLOG3', 'SLOG2', 'VLOG', 'LOGC3', 'RFLOG')
NAMES = {
    'RFLOG': 'RF-Log v1 BT.2020 D65',
    'SLOG3': 'S-Log3 S-Gamut3.Cine',
    'SLOG2': 'S-Log2 S-Gamut',
    'VLOG': 'V-Log V-Gamut',
    'LOGC3': 'LogC3 AWG3 EI800 SUP3.x scene exposure',
}

# Rows multiply a column of linear-light log-gamut RGB. All five white
# points are D65. Preserve the original eight decimals for the S-Log3 LUT.
MATRICES = {
    'RFLOG': ((1.660491002108, -.587641138789, -.072849863320),
              (-.124550474522, 1.132899897126, -.008349422604),
              (-.018150763355, -.100578898008, 1.118729661363)),
    'SLOG3': ((1.62694741, -.54013854, -.08680887),
              (-.17851553, 1.41794093, -.23942540),
              (-.04443612, -.19591997, 1.24035608)),
    'SLOG2': ((1.8779151284, -.7941687613, -.0837463671),
              (-.1768069813, 1.3509996209, -.1741926396),
              (-.0262011264, -.1484222623, 1.1746233888)),
    'VLOG': ((1.8065758837, -.6956972741, -.1108786096),
             (-.1700903431, 1.3059552161, -.1358648730),
             (-.0252057840, -.1544683294, 1.1796741134)),
    'LOGC3': ((1.6175234363, -.5372866222, -.0802368141),
              (-.0705727409, 1.3346130623, -.2640403214),
              (-.0211017280, -.2269538752, 1.2480556033)),
}

# Reference xy pairs for checking the inverse matrices against the published
# primaries. Sony S-Gamut and the original S-Gamut3 share primary locations.
PRIMARIES = {
    'RFLOG': ((.708, .292), (.170, .797), (.131, .046)),
    'SLOG3': ((.766, .275), (.225, .800), (.089, -.087)),
    'SLOG2': ((.730, .280), (.140, .855), (.100, -.050)),
    'VLOG': ((.730, .280), (.165, .840), (.100, -.030)),
    'LOGC3': ((.684, .313), (.221, .848), (.0861, -.102)),
}
ANCHORS = {'SLOG3': (95, 420, 598), 'SLOG2': (90, 347, 582),
           'VLOG': (128, 433, 602), 'LOGC3': (95, 400, 572), 'RFLOG': (64, 401, 659)}
BLACK2 = .030001222851889303

# Transfer functions and gamut references:
# https://pro.sony/s3/cms-static-content/uploadfile/06/1237494271406.pdf
# https://colour.readthedocs.io/en/latest/_modules/colour/models/rgb/transfer_functions/sony.html
# https://pro-av.panasonic.net/en/cinema_camera_varicam_eva/support/pdf/VARICAM_V-Log_V-Gamut.pdf
# https://www.arri.com/resource/blob/31918/66f56e6abb6e5b6553929edf9aa7483e/2017-03-alexa-logc-curve-in-vfx-data.pdf
# https://antlerpost.com/colour-spaces/LogC3.html


def linear(cv, profile='SLOG3'):
    """Invert one channel expressed in 10-bit code units to scene exposure."""
    if profile == 'RFLOG':
        t = (cv-64)*math.log(2)/120
        return .03*(math.expm1(t) if t>=0 else t)
    if profile == 'SLOG3':
        if cv < 171.2102946929:
            return (cv - 95) * .01125 / 76.2102946929
        return .19 * 10 ** ((cv - 420) / 261.5) - .01
    if profile == 'SLOG2':
        # Sony's S-Log2 reflection formula embeds the 64..940 mapping.
        # The input is still the complete 0..1023 signal, including headroom.
        t = (cv - 64) / 876
        if t < BLACK2:
            return (t - BLACK2) * .9 / 3.53881278538813
        return (10 ** ((t - .646596) / .432699) - .037584) * (.9 * 219 / 155)
    v = cv / 1023
    if profile == 'VLOG':
        if v < .181:
            return (v - .125) / 5.6
        return 10 ** ((v - .598206) / .241514) - .00873
    if profile == 'LOGC3':
        if v <= 5.367655 * .010591 + .092809:
            return (v - .092809) / 5.367655
        return (10 ** ((v - .385537) / .247190) - .052272) / 5.555556
    raise ValueError('Unknown log profile ' + str(profile))


def encode(x, profile):
    """Reference forward formulas for self-check, before integer quantization."""
    if profile == 'RFLOG':
        return 64+120*(math.log1p(x/.03) if x>=0 else x/.03)/math.log(2)
    if profile == 'SLOG3':
        if x < .01125:
            return 95 + x * 76.2102946929 / .01125
        return 420 + 261.5 * math.log10((x + .01) / .19)
    if profile == 'SLOG2':
        t = x * 155 / 219 / .9
        u = (.432699 * math.log10(t + .037584) + .616596 + .03
             if t >= 0 else 5 * t + BLACK2)
        return 64 + 876 * u
    if profile == 'VLOG':
        return 1023 * (5.6 * x + .125 if x < .01 else
                       .241514 * math.log10(x + .00873) + .598206)
    if profile == 'LOGC3':
        return 1023 * (5.367655 * x + .092809 if x <= .010591 else
                       .247190 * math.log10(5.555556 * x + .052272) + .385537)
    raise ValueError('Unknown log profile ' + str(profile))


def oetf(v):
    x = max(v, 0.) if v <= .5 else 1 - .25 / v
    return min(1., max(0., 4.5*x if x < .018 else 1.099*x**.45 - .099))


def display(r, g, b, profile='SLOG3'):
    return tuple(oetf(x*r + y*g + z*b) for x, y, z in MATRICES[profile])


def validate(profile):
    # Re-project the three matrix columns through D65 linear 709 -> XYZ and
    # compare their xy chromaticities. No camera image is needed for the test.
    to_xyz = ((.4123907993, .3575843394, .1804807884),
              (.2126390059, .7151686788, .0721923154),
              (.0193308187, .1191947798, .9505321522))
    m = MATRICES[profile]
    for i, expected in enumerate(PRIMARIES[profile]):
        xyz = tuple(sum(row[j] * m[j][i] for j in range(3)) for row in to_xyz)
        if max(abs(xyz[j]/sum(xyz) - expected[j]) for j in range(2)) > 2e-8:
            raise ValueError(f'{profile} primary {i} mismatch')
    if any(abs(sum(row)-1.) > 2e-8 for row in m):
        raise ValueError('White point mismatch')
    anchors = tuple(round(encode(x, profile)) for x in (0, .18, .9))
    if anchors != ANCHORS[profile]:
        raise ValueError(f'{profile} code anchors differ: {anchors}')
    for x in [0., .18, .9, 1., 2., 4.]:
        v = linear(encode(x, profile), profile)
        if abs(x-v) > 1e-10:
            raise ValueError(f'{profile} forward/inverse mismatch at {x}')
    scene = [linear(i, profile) for i in range(1024)]
    if any(x >= y for x, y in zip(scene, scene[1:])):
        raise ValueError('Non-monotone inverse')
    if max(abs(encode(v, profile) - i) for i, v in enumerate(scene)) > 1e-8:
        raise ValueError('10-bit roundtrip failed')
    return anchors


def save(path, profile='SLOG3'):
    path = Path(path)
    anchors = validate(profile)
    # More nodes reduce interpolation across sharp gamut boundaries on BT.2020 inputs.
    n = 65 if profile == 'RFLOG' else 33
    values = [linear(i*1023/(n-1), profile) for i in range(n)]
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('w', encoding='ascii', newline='\n') as f:
        f.write(f'TITLE "RawFrame {NAMES[profile]} to Soft 709"\n')
        f.write(f'# Full-range {NAMES[profile]} RGB input. Apply once. RawFrame original.\n')
        f.write(f'LUT_3D_SIZE {n}\nDOMAIN_MIN 0.0 0.0 0.0\nDOMAIN_MAX 1.0 1.0 1.0\n')
        for b in values:
            for g in values:
                for r in values:
                    f.write('%.8f %.8f %.8f\n' % display(r, g, b, profile))
    rows = path.read_text(encoding='ascii').splitlines()[5:]
    if len(rows) != n**3:
        raise ValueError(f'Expected {n}^3 rows')
    for row in rows:
        rgb = row.split()
        if len(rgb) != 3 or not all(0 <= float(c) <= 1 for c in rgb):
            raise ValueError('Invalid LUT RGB node')
    gray = [float(rows[i*(n*n+n+1)].split()[0]) for i in range(n)]
    if any(x > y for x, y in zip(gray, gray[1:])):
        raise ValueError('Neutral-axis reversal')

    def interp(a, k):
        i = min(int(k), len(a)-2)
        return a[i] + (k-i) * (a[i+1]-a[i])

    # Neutral-axis proxy for display quantization and differing lattice steps.
    phone = [round(oetf(linear(min(1023, x*32), profile))*255)/255 for x in range(33)]
    delta = max(abs(interp(phone, q/32) - interp(gray, q*(n-1)/1023))*255 for q in range(1024))
    print(f'{path.name}  {len(rows)} nodes  black/18%/90% {anchors}  '
          f'neutral interpolation delta {delta:.3f} display codes')


def main():
    ap = argparse.ArgumentParser(description='Export RawFrame full-range log monitor LUTs.')
    ap.add_argument('output', nargs='?', type=Path, help='One .cube filename; defaults to S-Log3')
    ap.add_argument('--all', dest='folder', type=Path, metavar='DIR', help='Write all profiles to DIR')
    ap.add_argument('--profile', choices=PROFILES, type=str.upper, help='Select the single-file profile')
    args = ap.parse_args()
    if args.folder is not None:
        if args.output is not None or args.profile is not None:
            ap.error('Use --all DIR alone, or provide a single output file with optional --profile.')
        for profile in PROFILES:
            save(args.folder / f'RawFrame_{profile}_Soft709.cube', profile)
    elif args.output is not None:
        save(args.output, args.profile or 'SLOG3')
    else:
        ap.error('Supply an output .cube filename or --all DIR.')


if __name__ == '__main__':
    main()
