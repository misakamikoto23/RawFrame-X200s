package lab.x200s.raw;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;

public final class RFLogTest {
    public static void main(String[] args)throws Exception{
        for(int i=0;i<=1023;i++){
            double x=LogProfile.RFLOG.decode(i);
            double y=64+120*(x<0?x/.03:Math.log1p(x/.03))/Math.log(2);
            if(Math.abs(i-y)>1e-8)throw new AssertionError("Code "+i);
        }
        Files.write(Paths.get(args[0]),LogPayload.encode(LogProfile.RFLOG).getBytes(StandardCharsets.UTF_8));
        System.out.println("RF-Log v1 round trip passed at all 1024 codes");
    }
}
