package lab.x200s.raw;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Random;

/** Host-only geometry checks. Optional output directory for PortableLogGpuTest.py. */
public final class PortableLogTest {
    private static void test(int x,int y,int w,int h,int outWidth,int outHeight){
        PortableLogShader crop=new PortableLogShader(x,y,x+w,y+h,outWidth,outHeight);
        if(crop.top<0||(crop.top&1)!=0||crop.rows<=0||crop.top+crop.rows>y+h)
            throw new AssertionError("Upload rows");
        double l=crop.originX+.5*crop.scale,r=crop.originX+(outWidth-.5)*crop.scale;
        double u=crop.originY-(outHeight-.5)*crop.scale,d=crop.originY-.5*crop.scale;
        if(Math.floor(l)-1<x||Math.floor(r)+2>=x+w||Math.floor(u)-1<0||
            Math.floor(d)+2>=crop.rows||Math.floor(u)-1+crop.top<y||
            Math.abs((u+d+1)/2+crop.top-y-h*.5)>.005||Math.abs((l+r+1)/2-x-w*.5)>.005)
            throw new AssertionError("CFA footprint or optical center");
    }
    private static void write(Path dir,String name,String contents)throws Exception{
        Files.write(dir.resolve(name),contents.getBytes(StandardCharsets.UTF_8));
    }
    public static void main(String[] args)throws Exception{
        Random r=new Random(3142);
        for(int i=0;i<10000;i++)test(r.nextInt(32),r.nextInt(32),8+r.nextInt(12288),
                                     8+r.nextInt(8192),1+r.nextInt(3840),1+r.nextInt(2160));
        test(0,0,4032,3024,1920,1080);test(13,11,4080,3056,3840,2160);
        Path dir=args.length==0?null:Files.createDirectories(Paths.get(args[0]));
        if(dir!=null)write(dir,"log.vert",PortableLogShader.VERTEX);
        int count=0;
        for(int bits:new int[]{10,12,16})for(int cfa=0;cfa<4;cfa++)for(LogProfile profile:LogProfile.values()){
            String code=PortableLogShader.fragment(bits,cfa,profile);
            if(!code.contains(new SLog3(profile).curve()))throw new AssertionError("Wrong transfer");
            if(dir!=null)write(dir,bits+"_"+cfa+"_"+profile.name()+".frag",code);
            count++;
        }
        System.out.println("Portable Log: 10002 crops and "+count+" shader variants passed");
    }
}
