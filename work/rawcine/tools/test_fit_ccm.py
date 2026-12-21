"""Offline synthetic tests for fit_ccm.py. No X200s reference colors."""
from contextlib import redirect_stdout, redirect_stderr
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

import fit_ccm as tool


# Arbitrary asymmetric transform. These are synthetic test fixtures only.
KNOWN = ((1.12, -.09, -.03), (.01, .96, .03), (-.04, -.06, 1.10))
BASE = ((.18, .18, .18), (.07, .09, .35), (.7, .6, .13), (.34, .26, .14),
        (.07, .40, .19), (.71, .11, .18), (.41, .17, .49), (.2, .6, .5))


def samples(transform=KNOWN, scale=1.):
    return [(tuple(scale*x for x in rgb), tuple(scale*tool.dot(row, rgb) for row in transform))
            for rgb in BASE]


def csv_text(patches):
    return ",".join(tool.HEADER)+"\n"+"".join(
        ",".join(map(str, a+b))+"\n" for a, b in patches)


class TestFit(unittest.TestCase):
    def test_neutrals_and_fitted_matrix(self):
        rgb = samples()
        m = tool.fit(rgb)
        self.assertLess(tool.rmse(rgb, m), .003*tool.rmse(rgb, tool.IDENTITY))
        for row, expected in zip(m, KNOWN):
            for x, y in zip(row, expected):
                self.assertAlmostEqual(x, y, delta=.00025)
            for level in (0., .18, .45, 1.):
                self.assertAlmostEqual(tool.dot(row, (level,)*3), level)
        self.assertEqual(tool.fit(samples(tool.IDENTITY)), tool.IDENTITY)

    def test_regularization(self):
        p = samples()
        self.assertEqual(tool.matrix_text(tool.fit(p)), tool.matrix_text(tool.fit(p*3)))
        self.assertEqual(tool.matrix_text(tool.fit(p)), tool.matrix_text(tool.fit(samples(scale=.4))))
        # A stronger ridge pulls noisy estimates toward identity.
        base, regularized = tool.fit(p), tool.fit(p, .5)
        norm = lambda m: sum((x-y)**2 for u, v in zip(m, tool.IDENTITY) for x, y in zip(u, v))
        self.assertLess(norm(regularized), norm(base))
        for bad in (-1, 0, float("nan"), float("inf")):
            with self.assertRaises(ValueError):
                tool.fit(p, bad)

    def test_degenerate_or_excessive(self):
        grey = [((v, v, v), (v, v, v)) for v in (.1, .45, .9)]
        rank_one = [BASE[1], BASE[1], BASE[1]]
        for pairs in ([], grey, list(zip(rank_one, rank_one))):
            with self.assertRaisesRegex(ValueError, "diversity"):
                tool.fit(pairs)
        with self.assertRaisesRegex(ValueError, "Excessive"):
            tool.fit(samples(((1.72, -.5, -.22), *KNOWN[1:])))
        for bad in (((.49, .51, 0), *KNOWN[1:]),
                    ((1., .04, -.02), *KNOWN[1:]),
                    ((float("nan"), 0, 0), *KNOWN[1:]),
                    ((.5, .5, 0), (.5, .5, 0), (0, 0, 1)),
                    ((1.5, -.25, -.25), (-.25, 1.5, -.25), (-.25, -.25, 1.5))):
            with self.assertRaises(ValueError):
                tool.matrix_text(bad)

    def test_cli(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent) as td:
            src, check, dst = (Path(td)/s for s in ("input.csv", "check.csv", "matrix.txt"))
            src.write_text(csv_text(samples()[:6]), encoding="utf-8-sig")
            check.write_text(csv_text(samples()[6:]), encoding="utf8")
            proc = subprocess.run([sys.executable, "-B", tool.__file__, str(src), "--validation",
                                   str(check), "-o", str(dst)], capture_output=True, text=True, check=True)
            self.assertIn("Validation (2 patches)", proc.stderr)
            self.assertEqual(dst.read_text(encoding="ascii"), proc.stdout)
            rows = [list(map(float, line.split(" "))) for line in proc.stdout.splitlines()]
            tool.validate(rows)
            self.assertLess(tool.rmse(samples()[6:], rows), .001)
            with redirect_stdout(io.StringIO()), redirect_stderr(io.StringIO()):
                for args in (["-o", str(src)], ["--validation", str(src)]):
                    with self.assertRaises(SystemExit):
                        tool.main([str(src)] + args)
            self.assertEqual(src.read_text(encoding="utf-8-sig"), csv_text(samples()[:6]))

    def test_malformed(self):
        with tempfile.TemporaryDirectory(dir=Path(__file__).resolve().parent) as td:
            src = Path(td)/"invalid.csv"
            for row in ("", "1,2,3", "NaN,0,1,1,1,1", "128,128,128,1,1,1", "x,1,1,1,1,1"):
                src.write_text(csv_text([])+row, encoding="ascii")
                with self.assertRaises(ValueError):
                    tool.load_csv(src)


if __name__ == "__main__":
    unittest.main()
