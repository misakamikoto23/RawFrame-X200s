"""Run after fixtures.py --full and native.py."""
from pathlib import Path
import io, json, csv, struct, tempfile, unittest
import fixtures as fixtures
from fixtures import BASE
import verify_dng as v
import rawframe

class Tests(unittest.TestCase):
    def test_legacy(self):
        self.assertEqual(rawframe.inspect_take(fixtures.TOOLS / 'mock'),3)
        self.assertEqual(rawframe.dng_bytes({'frames':2,'bytesPerFrame':123}),246)
        self.assertEqual(rawframe.dng_bytes({'frames':2,'totalBytes':123,'bytesPerFrame':0}),123)
        self.assertEqual(rawframe.dng_bytes({'frames':2,'bytesTotal':123,'bytesPerFrame':0}),123)

    def test_sample_equivalence(self):
        for tile in [True, False]:
            im = fixtures.pattern(74, 128)
            for bits in [16, 10]:
                bb=fixtures.dng(im,bits,1,32,tile)
                r=v.inspect_dng(io.BytesIO(bb))
                decoded=v.inspect_dng(io.BytesIO(bb),decode=True)
                for key in ['sample_min','sample_max','sampled','above_white','distinct']:
                    self.assertEqual(r[key],decoded[key])

    def test_variable_take(self):
        reel='RF_20261221_022040_448'
        directory=BASE/'mock'
        directory.mkdir(exist_ok=True)
        rows=[]
        times=list(range(10000000,99999999,33333000))
        for i,name in enumerate(['original.dng','t10.dng','native.dng']):
            with (BASE/name).open('rb') as f:
                payload=bytearray(f.read())
            payload[2104]=i
            path=directory/f'{reel}_{i:06d}.dng'
            path.write_bytes(payload)
            rows.append(dict(file=path.name,index=i, sensor_ns=times[i], interval_ns=33333000 if i else 0,
                             relative_ns=times[i]-times[0], bytes=len(payload), iso=248,
                             exposure_ns=10000000, nominal_fps=30))
        with (directory/'frames.csv').open('w', newline='') as f:
            w=csv.DictWriter(f,rows[0].keys())
            w.writeheader()
            w.writerows(rows)
        summary=dict(reel=reel,frames=3,nominalFps=30,firstNs=times[0],lastNs=times[-1],
                     bytesTotal=sum(r['bytes'] for r in rows))
        (directory/'take.json').write_text(json.dumps(summary))
        self.assertEqual(rawframe.inspect_take(directory),3)
        self.assertEqual(rawframe.inspect_take(directory,True),3)
        with self.assertRaises(ValueError):
            rawframe.read_index(directory,dict(summary,bytesTotal=1))

    def test_bad_header(self):
        x=fixtures.pattern()
        b=fixtures.dng(x,10,7,128,True)
        for offset in [0,6,7,8,10]:
            c=b[:]
            c[4096+offset]^=1
            with self.assertRaises(ValueError):v.inspect_dng(io.BytesIO(c))
        c=b[:]
        where=c.index(b"\xff\xda",4096)
        c[where+11]=1
        with self.assertRaisesRegex(ValueError,"点变换"):v.inspect_dng(io.BytesIO(c))
        c=b[:]
        c[-1]=123
        with self.assertRaisesRegex(ValueError,"EOI"):v.inspect_dng(io.BytesIO(c))
        c=b[:]
        struct.pack_into('<I',c,2308,4096)
        with self.assertRaisesRegex(ValueError,"重叠"):v.inspect_dng(io.BytesIO(c))
        with self.assertRaisesRegex(ValueError,"截断"):v.inspect_dng(io.BytesIO(b[:-1]))

    def test_one_value(self):
        x=fixtures.pattern()
        org=v.inspect_dng(io.BytesIO(fixtures.dng(x,16)))
        y=x.copy()
        y[45,3]-=1
        r=v.inspect_dng(io.BytesIO(fixtures.dng(y)),reference=(org,x))
        self.assertEqual(r["different_pixels"],1)
        self.assertEqual(r["max_abs_error"],1)
if __name__=='__main__':
    unittest.main()
