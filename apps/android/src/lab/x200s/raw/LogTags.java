package lab.x200s.raw;

import android.content.ContentResolver;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.nio.channels.FileChannel;
import org.json.JSONObject;

/** Only append after MediaMuxer has stopped and while IS_PENDING is still 1.
 * PFD streams do not truncate an existing descriptor. Never reopen with "w". */
final class LogTags {
    private LogTags(){}
    private static LogProfile decode(String json)throws Exception{
        if(json==null)return null;
        JSONObject m=new JSONObject(json);
        if(!LogPayload.SCHEMA.equals(m.getString("schema"))||m.getInt("curveVersion")!=1||
                !"full".equals(m.getString("range"))||m.getBoolean("monitorLutBaked")||
                m.getInt("bits")!=10||!"4:2:0".equals(m.getString("chroma")))return null;
        LogProfile p=LogProfile.valueOf(m.getString("profile"));
        if(!p.label.equals(m.getString("curve"))||!p.gamut.equals(m.getString("gamut"))||
                m.getInt("matrixCoefficients")!=(p==LogProfile.RFLOG?9:1))return null;
        if(p==LogProfile.RFLOG&&(m.getInt("primaries")!=9||m.getInt("transferCharacteristics")!=2))return null;
        // Use a compiled, trusted profile. Never evaluate equations from an input file.
        return p;
    }
    static LogProfile read(ContentResolver cr,Uri uri){
        try(ParcelFileDescriptor fd=cr.openFileDescriptor(uri,"r")){
            if(fd==null)return null;
            try(FileInputStream in=new ParcelFileDescriptor.AutoCloseInputStream(
                    ParcelFileDescriptor.dup(fd.getFileDescriptor()))){
                return decode(LogMetadata.read(in.getChannel()));
            }
        }catch(Exception ignored){return null;}
    }
    static boolean embed(File file,LogProfile profile)throws Exception{
        try(ParcelFileDescriptor fd=ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_WRITE)){
            return embed(fd,profile);
        }
    }
    // Called only after SPS verification. Return true if RF-Log nclx was present and verified.
    static boolean embed(ParcelFileDescriptor fd,LogProfile profile)throws Exception{
        if(fd==null)throw new IOException("无法打开待标记的录像");
        try(FileInputStream in=new ParcelFileDescriptor.AutoCloseInputStream(
                    ParcelFileDescriptor.dup(fd.getFileDescriptor()));
            FileOutputStream out=new ParcelFileDescriptor.AutoCloseOutputStream(
                    ParcelFileDescriptor.dup(fd.getFileDescriptor()))){
            FileChannel reader=in.getChannel();
            boolean nclx=profile==LogProfile.RFLOG && Mp4Color.ensureRfLog(reader,out.getChannel());
            LogMetadata.append(reader,out.getChannel(),LogPayload.encode(profile));
            if(decode(LogMetadata.read(reader))!=profile)throw new IOException("Log 标签核对失败");
            return nclx;
        }
    }
}
