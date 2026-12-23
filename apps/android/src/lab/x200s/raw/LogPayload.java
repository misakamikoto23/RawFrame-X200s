package lab.x200s.raw;

import java.util.Arrays;

/** Versioned color interpretation for camera originals only. Field values
 * come from fixed, JSON-safe enum literals, never filenames or user input.
 * Keeping this builder Android-free permits real MP4 desktop round trips. */
final class LogPayload {
    static final String SCHEMA="org.rawframe.log/1";
    private LogPayload(){}
    static String lut(LogProfile p){return "RawFrame_"+p.name()+"_Soft709.cube";}
    static String encode(LogProfile p){
        boolean rf=p==LogProfile.RFLOG;
        return "{\"schema\":\""+SCHEMA+"\",\"profile\":\""+p.name()+"\",\"curve\":\""+p.label+
                "\",\"curveVersion\":1,\"gamut\":\""+p.gamut+"\",\"whitePoint\":\"D65\""+
                ",\"range\":\"full\",\"bits\":10,\"chroma\":\"4:2:0\",\"monitorLutBaked\":false"+
                ",\"matrixCoefficients\":"+(rf?9:1)+",\"lut\":\""+lut(p)+"\""+
                ",\"referenceCodes\":["+(rf?64:p==LogProfile.VLOG?128:p==LogProfile.SLOG2?90:95)+","+p.gray+","+p.white+"]"+
                ",\"linearTo709RowMajor\":"+Arrays.toString(p.inverseMatrix)+
                (rf?",\"curveDefinition\":{\"units\":\"10bit-code\",\"x\":\"scene-linear channel\","+
                     "\"positive\":\"64+120*log2(1+x/0.03)\",\"negative\":\"64+120*x/(0.03*ln(2))\","+
                     "\"clamp\":[0,1023]},\"primaries\":9,\"transferCharacteristics\":2":"")+
                (p==LogProfile.LOGC3?",\"exposureIndex\":800,\"method\":\"SUP 3.x scene exposure\"":"")+"}";
    }
}
