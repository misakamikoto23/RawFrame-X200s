"""Run the app's actual 33^3 LUT code on desktop JDK 17, no Android device needed.
Compare both RGB8 preview and RGBA float export with desktop formulas at mobile nodes.
"""
from pathlib import Path
import math, os, struct, subprocess, tempfile
import looks,monitor_lut

root=Path(__file__).resolve().parent.parent
src=root/'src/lab/x200s/raw'
def verify():
    jdk=Path(os.environ.get("JAVA_HOME") or root.parent/"sdk/jdk/jdk-17.0.21.1+2")
    def executable(name):
        path=jdk/'bin'/(name+'.exe' if os.name=='nt' else name)
        return str(path) if path.is_file() else name
    java=(src/'LogMonitor.java').read_text('utf-8')
    profile=(src/'LogProfile.java').read_text('utf-8').split('package lab.x200s.raw;')[1]
    cube=java[java.index("    private static final class Cube {"):java.index("    private final AtomicBoolean active")]
    test="""import java.nio.*;
public class Check {
    static ByteBuffer direct(int size){return ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);}
    """+cube+"""
    public static void main(String[] args)throws Exception{
        byte[] buf=new byte[33*33*33*4];
        ByteBuffer floats=ByteBuffer.allocate(buf.length*4).order(ByteOrder.LITTLE_ENDIAN);
        for(LogProfile p:LogProfile.values()){
            if(Cube.get(p,0)!=null||exportLut(p,0)!=null)throw new AssertionError();
            for(int look=1;look<=15;look++){
                ByteBuffer data=Cube.get(p,look);
                if(data.remaining()!=buf.length)throw new AssertionError();
                data.duplicate().get(buf);
                System.out.write(buf);
                FloatBuffer exported=exportLut(p,look);
                if(!exported.isDirect()||exported.remaining()!=buf.length)throw new AssertionError();
                floats.asFloatBuffer().put(exported);
                System.out.write(floats.array());
            }
        }
        System.out.flush();
    }
}"""+profile
    out=root.parent/'rawcine_build'
    out.mkdir(exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out,prefix="lut-check-") as tmp:
        (Path(tmp)/'Check.java').write_text(test,'utf-8')
        subprocess.run([executable('javac'),'-encoding','UTF-8','Check.java'],check=True,cwd=tmp)
        packed=subprocess.check_output([executable('java'),'-cp','.','Check'],cwd=tmp)
    assert set(looks.NAMES)==set(range(2,16))
    assert len(packed)==len(monitor_lut.PROFILES)*15*33**3*20
    idx=0
    for p in monitor_lut.PROFILES:
        ramps=[monitor_lut.linear(min(1023,32*i),p) for i in range(33)]
        max_error=0
        max_float=0.
        for look in range(1,16):
            f=idx+33**3*4
            for b in ramps:
                for g in ramps:
                    for r in ramps:
                        rgb=monitor_lut.display(r,g,b,p) if look==1 else looks.node(p,look,r,g,b)
                        assert packed[idx+3]==255
                        rgba=struct.unpack_from('<4f',packed,f)
                        assert rgba[3]==1.
                        for c in range(3):
                            delta=abs(packed[idx+c]-math.floor(rgb[c]*255+.5))
                            if delta>1:raise AssertionError((p,look,c,delta,r,g,b))
                            max_error=max(max_error,delta)
                            diff=abs(rgba[c]-rgb[c])
                            # Desktop SLOG3 keeps its original 8-decimal matrix, while
                            # LogProfile uses 10 decimals. Allow one 16-bit code there.
                            if not diff<=(1/65535 if p=='SLOG3' else 3.1e-8):
                                raise AssertionError((p,look,c,diff,r,g,b))
                            max_float=max(max_float,diff)
                        idx+=4
                        f+=16
            idx=f
        print(p, '15 styles at 33^3 nodes, highest error in RGB8 units',max_error,
              'max float error',max_float)
    assert idx==len(packed)
if __name__=='__main__':verify()
