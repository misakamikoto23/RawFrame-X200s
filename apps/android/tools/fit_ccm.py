"""Fit a neutral-preserving, regularized linear Rec.709 matrix for RawFrame.

Use one lens, fixed light and a locked gray-card balance. Turn off any previous
imported matrix. Measure unclipped chart patches after WB and the normalized
camera CCM. For Log recordings invert the actual transfer and gamut before
averaging samples in linear light. Never use display-LUT or sRGB code values.
Convert matching reference patches to linear Rec.709 D65 on the same scale.
Normalize exposure between the two sets from a neutral patch first.

CSV header (one matched patch per row):
measured_r,measured_g,measured_b,target_r,target_g,target_b

python fit_ccm.py patches.csv --validation held_out.csv -o matrix.txt
Paste the nine numbers into the matrix field for that lens. The three rows
multiply a column RGB vector. Hold back separate physical observations for
validation. No measured device profile is bundled with this tool.
"""
import argparse
import csv
import math
from pathlib import Path
import sys


HEADER = ("measured_r", "measured_g", "measured_b", "target_r", "target_g", "target_b")
IDENTITY = ((1., 0., 0.), (0., 1., 0.), (0., 0., 1.))
# Two orthonormal directions perpendicular to the neutral axis (1,1,1).
U = tuple(x / math.sqrt(2) for x in (1, -1, 0))
V = tuple(x / math.sqrt(6) for x in (1, 1, -2))


def load_csv(path):
    """Read a chart in linear light, without clipping small out-of-gamut excursions."""
    samples = []
    with Path(path).open("r", encoding="utf-8-sig", newline="") as stream:
        reader = csv.reader(stream, strict=True)
        if tuple(s.strip().lower() for s in next(reader, [])) != HEADER:
            raise ValueError("CSV header must be " + ",".join(HEADER))
        for row in reader:
            if not row:
                continue
            try:
                values = tuple(float(s) for s in row)
            except ValueError:
                raise ValueError(f"Non-numeric sample at CSV line {reader.line_num}") from None
            if len(values) != 6 or not all(math.isfinite(v) for v in values):
                raise ValueError(f"Expected 6 finite values at CSV line {reader.line_num}")
            if any(v < -.5 or v > 1.5 for v in values):
                raise ValueError(f"Check linear RGB scaling at CSV line {reader.line_num} "
                                 "(diffuse reference white = 1, accepted range -0.5 to 1.5)")
            samples.append((values[:3], values[3:]))
    if not samples:
        raise ValueError("Empty chart")
    return samples


def dot(a, b):
    return math.fsum(x*y for x, y in zip(a, b))


def determinant(m):
    (a, b, c), (d, e, f), (g, h, i) = m
    return a*(e*i - f*h) - b*(d*i - f*g) + c*(d*h - e*g)


def validate(m):
    """Mirror the import checks applied by RawBalance.parse()."""
    if len(m) != 3 or any(len(row) != 3 for row in m):
        raise ValueError("Expected a 3 x 3 matrix")
    for row, base in zip(m, IDENTITY):
        if any(not math.isfinite(x) or abs(x) > 2.5 or abs(x-y) > .5
               for x, y in zip(row, base)):
            raise ValueError("Excessive correction. Check patch order, exposure, WB and RGB linearization")
        if abs(math.fsum(row) - 1.) > .005:
            raise ValueError("Matrix would tint neutral patches")
    if not .25 <= determinant(m) <= 3.:
        raise ValueError("Unsafe determinant. Check reference data and color coverage")


def fit(samples, regularization=.001):
    """Minimize sum ||M x - y||² + lambda ||M - I||² with M 1 = 1.

    Each row of M-I is restricted to span(U,V), leaving two coefficients.
    Scaling lambda by average chroma energy makes the relative penalty
    independent of the number of patches and of common exposure scaling.
    """
    if not math.isfinite(regularization) or not 0 < regularization <= 1:
        raise ValueError("Relative regularization must be positive and at most 1")
    x = [dot(meas, U) for meas, _ in samples]
    y = [dot(meas, V) for meas, _ in samples]
    a, b, c = dot(x, x), dot(x, y), dot(y, y)
    trace = a+c
    if trace <= 1e-8 or a*c-b*b <= 1e-4*trace*trace:
        raise ValueError("Insufficient color diversity. Include saturated patches of several hues")
    ridge = regularization*trace/2
    a += ridge
    c += ridge
    det = a*c-b*b
    matrix = []
    for k, base in enumerate(IDENTITY):
        residual = [target[k]-meas[k] for meas, target in samples]
        p, q = dot(residual, x), dot(residual, y)
        u, v = (c*p-b*q)/det, (a*q-b*p)/det
        matrix.append(tuple(base[j] + u*U[j] + v*V[j] for j in range(3)))
    validate(matrix)
    return tuple(matrix)


def matrix_text(matrix):
    """ASCII, row major. No extra labels in the pasteable payload."""
    validate(matrix)
    lines = [" ".join(f"{v:.9f}" for v in row) for row in matrix]
    validate([list(map(float, row.split())) for row in lines])
    return "\n".join(lines)+"\n"


def rmse(samples, matrix):
    return math.sqrt(math.fsum((dot(row, meas) - ref)**2
                               for meas, target in samples
                               for row, ref in zip(matrix, target)) / (len(samples)*3))


def report(label, samples, matrix):
    before, after = rmse(samples, IDENTITY), rmse(samples, matrix)
    print(f"{label} ({len(samples)} patches), linear RGB RMSE "
          f"{before:.7f} -> {after:.7f}", file=sys.stderr)
    if after > before + 1e-7:
        print("Warning: error increased. Check the chart before using this matrix.", file=sys.stderr)


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("patches", type=Path)
    p.add_argument("--validation", type=Path, help="Independent held-out CSV with the same header")
    p.add_argument("--regularization", type=float, default=.001,
                   help="Relative ridge penalty, in (0,1], default 0.001")
    p.add_argument("-o", "--output", type=Path, help="Also save the nine coefficients as plain text")
    args = p.parse_args(argv)
    try:
        samples = load_csv(args.patches)
        matrix = fit(samples, args.regularization)
        payload = matrix_text(matrix)
        report("Fit", samples, matrix)
        if len(samples) < 6:
            print("Warning: very few patches. Capture several hues and neutral levels.", file=sys.stderr)
        if args.validation:
            if args.validation.samefile(args.patches):
                raise ValueError("Validation must refer to a separate held-out CSV")
            report("Validation", load_csv(args.validation), matrix)
        else:
            print("Training fit only. No independent validation supplied.", file=sys.stderr)
        if args.output:
            if args.output.exists() and any(args.output.samefile(pth)
                                            for pth in (args.patches, args.validation) if pth):
                raise ValueError("Output must not overwrite an input CSV")
            args.output.write_text(payload, encoding="ascii")
        sys.stdout.write(payload)
    except (ValueError, OSError, csv.Error) as exc:
        p.error(str(exc))


if __name__ == "__main__":
    main()
