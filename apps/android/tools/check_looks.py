"""Run the app's actual 33^3 LUT code on desktop JDK 17, no Android device needed.
Compare RGB8 preview and RGBA float export at zero and nonzero exposure for every look.
"""
from pathlib import Path
import math, os, struct, subprocess, tempfile
import looks,monitor_lut

root=Path(__file__).resolve().parent.parent
src=root/'src/lab/x200s/raw'
levels=(-30,-21,-17,-12,-11,-6,-2,-1,1,2,6,11,12,17,21,30)


def check_standard():
    # Check the toe, shoulder and highlight separation before display quantization.
    ramp=[looks.standard(i/4096) for i in range(65537)]
    assert ramp[0]==0 and ramp[-1]<1 and all(a<b for a,b in zip(ramp,ramp[1:]))
    for scene,lo,hi in ((.09,.33,.35),(.18,.46,.49),(.9,.90,.93)):
        assert lo<=looks.standard(scene)<=hi
        for p in monitor_lut.PROFILES:
            for step in (32,1023/32):
                pos=monitor_lut.encode(scene,p)/step
                i=int(pos)
                a,b=(looks.standard(monitor_lut.linear(j*step,p)) for j in (i,i+1))
                assert lo<=a+(b-a)*(pos-i)<=hi


def verify():
    check_standard()
    jdk=Path(os.environ.get("JAVA_HOME") or root.parent/"sdk/jdk/jdk-17.0.21.1+2")
    def executable(name):
        path=jdk/'bin'/(name+'.exe' if os.name=='nt' else name)
        return str(path) if path.is_file() else name
    java=(src/'LogMonitor.java').read_text('utf-8')
    profile=(src/'LogProfile.java').read_text('utf-8').split('package lab.x200s.raw;')[1]
    catalog=(src/'LookCatalog.java').read_text('utf-8').split('package lab.x200s.raw;')[1]
    cube=java[java.index("    private static final class Cube {"):java.index("    private final AtomicBoolean active")]
    test="""import java.nio.*;
import java.util.LinkedHashMap;
public class Check {
    static ByteBuffer direct(int size){return ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN);}
    """+cube+"""
    static void checkExposure(){
        LogProfile p=LogProfile.RFLOG;
        int style=LookCatalog.STANDARD_709;
        if(style!=16||LookCatalog.NAMES.length!=17||LookCatalog.ORDER.length!=17||
           LookCatalog.ORDER[0]!=0||LookCatalog.ORDER[1]!=1||LookCatalog.ORDER[2]!=style||
           !LookCatalog.evText(7).equals("+0.7")||!LookCatalog.evText(-10).equals("-1.0")||
           !LookCatalog.evText(0).equals("0.0"))throw new AssertionError("Catalog");
        boolean[] seen=new boolean[17];
        for(int id:LookCatalog.ORDER){
            if(seen[id])throw new AssertionError("Duplicate style");
            seen[id]=true;
        }
        String[] tokens={"Log","Soft709","""+",".join('"'+name+'"' for name in looks.NAMES.values())+"""};
        for(int i=0;i<17;i++)if(!LookCatalog.token(i).equals(tokens[i]))throw new AssertionError("Token "+i);
        ByteBuffer live=Cube.get(p,style);
        for(int ev=-30;ev<=30;ev++){
            if(playbackLut(p,0,ev)!=null||exportLut(p,0,ev)!=null)throw new AssertionError("Log bypass");
            ByteBuffer adjusted=playbackLut(p,style,ev);
            int expected=Cube.channel(Cube.standard(p.decode(416)*Math.pow(2,ev/10.)));
            if((adjusted.get(4*13*1123)&255)!=expected||Cube.adjusted.size()>4||Cube.get(p,style)!=live)
                throw new AssertionError("Exposure "+ev);
        }
        if(!playbackLut(p,style,300).equals(playbackLut(p,style,30))||
           !exportLut(p,style,-31).equals(exportLut(p,style,-30)))throw new AssertionError("Clamp");
    }
    public static void main(String[] args)throws Exception{
        checkExposure();
        int[] levels={"""+",".join(map(str,levels))+"""};
        byte[] buf=new byte[33*33*33*4];
        ByteBuffer floats=ByteBuffer.allocate(buf.length*4).order(ByteOrder.LITTLE_ENDIAN);
        for(LogProfile p:LogProfile.values()){
            if(Cube.get(p,0)!=null||exportLut(p,0)!=null)throw new AssertionError();
            for(int look=1;look<LookCatalog.NAMES.length;look++){
                for(int ev:new int[]{0,levels[(look-1+p.ordinal()*5)%levels.length]}){
                    ByteBuffer data=ev==0?playbackLut(p,look):playbackLut(p,look,ev);
                    if(!data.isDirect()||!data.isReadOnly()||data.remaining()!=buf.length)throw new AssertionError();
                    data.get(buf);
                    System.out.write(buf);
                    FloatBuffer exported=ev==0?exportLut(p,look):exportLut(p,look,ev);
                    if(!exported.isDirect()||exported.remaining()!=buf.length)throw new AssertionError();
                    floats.asFloatBuffer().put(exported);
                    System.out.write(floats.array());
                }
            }
        }
        System.out.flush();
    }
}"""+profile+catalog
    out=root.parents[1]/'build'/'android'/'test18'
    out.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=out,prefix="lut-check-") as tmp:
        (Path(tmp)/'Check.java').write_text(test,'utf-8')
        subprocess.run([executable('javac'),'-encoding','UTF-8','Check.java'],check=True,cwd=tmp)
        with (Path(tmp)/'lattices.bin').open('w+b') as stream:
            subprocess.run([executable('java'),'-cp','.','Check'],cwd=tmp,stdout=stream,check=True)
            stream.seek(0)
            compare(stream)


def compare(stream):
    assert set(looks.NAMES)==set(range(2,17))
    for ordinal,p in enumerate(monitor_lut.PROFILES):
        ramps=[monitor_lut.linear(min(1023,32*i),p) for i in range(33)]
        max_error=0
        max_float=0.
        cases=((look,ev) for look in range(1,17) for ev in (0,levels[(look-1+ordinal*5)%len(levels)]))
        for look,ev in cases:
            packed=stream.read(33**3*20)
            assert len(packed)==33**3*20
            idx,f=0,33**3*4
            for b in ramps:
                for g in ramps:
                    for r in ramps:
                        rgb=looks.node(p,look,r,g,b,ev)
                        assert packed[idx+3]==255
                        rgba=struct.unpack_from('<4f',packed,f)
                        assert rgba[3]==1.
                        for c in range(3):
                            delta=abs(packed[idx+c]-math.floor(rgb[c]*255+.5))
                            if delta>1:raise AssertionError((p,look,ev,c,delta,r,g,b))
                            max_error=max(max_error,delta)
                            diff=abs(rgba[c]-rgb[c])
                            # Desktop SLOG3 keeps its original 8-decimal matrix, while
                            # LogProfile uses 10 decimals. Allow one 16-bit code there.
                            if not diff<=(1/65535 if p=='SLOG3' else 3.1e-8):
                                raise AssertionError((p,look,ev,c,diff,r,g,b))
                            max_float=max(max_float,diff)
                        idx+=4
                        f+=16
            assert f==len(packed)
        print(p, '16 styles at 33^3 nodes, zero + nonzero EV, highest error in RGB8 units',max_error,
              'max float error',max_float,flush=True)
    assert not stream.read(1)
if __name__=='__main__':verify()
