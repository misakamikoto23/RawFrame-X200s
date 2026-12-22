package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.HashSet;

/** Run with android.jar on the desktop classpath. No camera or native library
 * should be needed to build the portable camera's actual 3D textures. */
public final class PortableMonitorTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        Path dir=args.length>0?Files.createDirectories(Paths.get(args[0])):null;
        for(int a:new int[]{0,90,180,270})for(boolean front:new boolean[]{false,true}){
            String vs=PortableMonitorShader.vertex(a,front);
            check(vs.contains("if(fromLog)")&&vs.contains("transform*vec4(p"));
            if(dir!=null)Files.write(dir.resolve(a+(front?"-front":"")+".vert"),vs.getBytes(StandardCharsets.UTF_8));
        }
        for(LogProfile p:new LogProfile[]{null,LogProfile.SLOG3,LogProfile.SLOG2,LogProfile.LOGC3,
                                           LogProfile.VLOG,LogProfile.RFLOG}){
            String fs=PortableMonitorShader.fragment(p);
            check(fs.contains("if(!fromLog"+(p==null?"&&applyLook":"")+")"));
            check(fs.contains("samplerExternalOES")&&fs.contains("sampler3D"));
            if(dir!=null)Files.write(dir.resolve((p==null?"SDR":p.name())+".frag"),fs.getBytes(StandardCharsets.UTF_8));
            if(p==null)continue;
            HashSet<Integer> unique=new HashSet<>();
            for(int id:LookCatalog.ORDER){
                ByteBuffer bytes=LogMonitor.playbackLut(p,id);
                if(id==0){check(bytes==null);continue;}
                check(bytes.isDirect()&&bytes.remaining()==33*33*33*4);
                check(unique.add(bytes.hashCode()));
                if(dir!=null&&(id==1||id==3||id==13)){
                    byte[] data=new byte[bytes.remaining()];bytes.get(data);
                    Files.write(dir.resolve(p.name()+"-"+id+".rgba"),data);
                }
            }
            check(unique.size()==16);
        }
        System.out.println("Portable monitor: 8 orientations, 6 input profiles, 80 distinct LUTs without JNI");
    }
}
