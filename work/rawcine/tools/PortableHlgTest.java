package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.Set;
import static android.hardware.camera2.params.DynamicRangeProfiles.*;
import static android.media.MediaFormat.*;

/** Host test with android.jar on the classpath. No Android runtime methods are invoked. */
public final class PortableHlgTest {
    // Annex B SPS from a 128 x 96 synthetic black frame encoded with libx265.
    // Only the sequence headers are included. ffprobe independently checked their VUI.
    private static final String HLG="0000000142010102200000030090000003000003001EA0102061365959A4932BC05A848904820000030002000003003210";
    private static final String SDR="0000000142010102200000030090000003000003001EA0102061365959A4932BC05A808080820000030002000003003210";
    private static final String PQ ="0000000142010102200000030090000003000003001EA0102061365959A4932BC05A848804820000030002000003003210";
    private static final String RAW8="0000000142010101600000030090000003000003001EA010206165959A4932BC05A84890482000000300200000030321";
    private static final String FULL="0000000142010102200000030090000003000003001EA0102061365959A4932BC05B848904820000030002000003003210";
    private static final int BT=COLOR_STANDARD_BT2020,TF=COLOR_TRANSFER_HLG,TV=COLOR_RANGE_LIMITED;
    private static ByteBuffer decode(String hex){
        if(hex==null)return null;
        ByteBuffer b=ByteBuffer.allocate(1+hex.length()/2);
        b.put((byte)42);
        for(int i=0;i<hex.length();i+=2)b.put((byte)Integer.parseInt(hex.substring(i,i+2),16));
        b.position(1);
        return b.asReadOnlyBuffer();
    }
    private static void reject(String hex,int standard,int transfer,int range,int width){
        try{
            PortableHlg.verify(standard,transfer,range,decode(hex),width,96);
            throw new AssertionError("Accepted a mismatched HDR stream "+hex);
        }catch(IOException expected){}
    }
    public static void main(String[] args)throws Exception{
        Set<Long> none=Collections.emptySet(),sdr=Collections.singleton(STANDARD),hlg=Collections.singleton(HLG10);
        if(!PortableHlg.mixed(none,none)||!PortableHlg.mixed(hlg,sdr)||!PortableHlg.mixed(hlg,none)
                ||PortableHlg.mixed(sdr,none)||PortableHlg.mixed(none,hlg)||PortableHlg.mixed(null,sdr))
            throw new AssertionError("Unexpected combination of preview and recording profiles");
        ByteBuffer b=decode(HLG);
        PortableHlg.verify(BT,TF,TV,b,128,96);
        if(b.position()!=1)throw new AssertionError("Modified CSD buffer position");
        for(String invalid:new String[]{null,"",HLG.substring(0,42),SDR,PQ,RAW8,FULL})
            reject(invalid,BT,TF,TV,128);
        reject(HLG,COLOR_STANDARD_BT709,TF,TV,128);
        reject(HLG,BT,COLOR_TRANSFER_ST2084,TV,128);
        reject(HLG,BT,TF,COLOR_RANGE_FULL,128);
        reject(HLG,BT,TF,-1,128);
        reject(HLG,BT,TF,TV,1920);
        System.out.println("PortableHlg passed: mixed profile constraints, HEVC Main10 HLG SPS, mismatched tags and bit depths");
    }
}
