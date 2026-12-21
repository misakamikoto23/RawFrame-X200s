package lab.x200s.raw;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Exact names created by the public MediaStore writers, across the 1.x releases. */
final class MediaNames {
    static final int JPEG=32,LOG=64,LOOK=128,DOWNLOAD=256,VIDEO=512;
    static final String PHOTOS="Pictures/RawFrame/", MOVIES="Movies/RawFrame/", COPIES="Download/RawFrame/";
    private static final DateTimeFormatter FORMAT=DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss_SSS",Locale.US)
            .withResolverStyle(ResolverStyle.STRICT);
    private static final String STAMP="([0-9]{8}_[0-9]{6}_[0-9]{3})";
    private static final String CURVE="(?:SLOG3|SLOG2|VLOG|LOGC3|RFLOG)";
    private static final String BURST="SHIFT_"+STAMP+"_[13]x";
    private static final String COUNT="_(?:16|32|HDR48|64)";
    private static final String COPY="(?: ?\\([1-9][0-9]{0,5}\\))?";
    private static final String LUT="(?:Soft709|Amber|Mono|Air|Teal|Neon|Bleach|Portrait|Chrome|NegD|NegT|Print|50D|500T|K64|Standard709)";
    private static final String EV="(?:_EV(?:0\\.0|[+-](?:[0-2]\\.[0-9]|3\\.0)))?";
    // Capture 1 is the original group id, capture 2 its local timestamp.
    private static final Pattern PHOTO=Pattern.compile("("+BURST+"(?:"+COUNT+")?)"+COPY+"\\.jpg");
    private static final Pattern PORTABLE=Pattern.compile("(PORT_"+STAMP+")"+COPY+"\\.jpg");
    private static final Pattern RECORDING=Pattern.compile("(RFVIDEO_"+STAMP+"(?:_(?:"+CURVE+"|HLG10))?)"+COPY+"\\.mp4");
    private static final Pattern PORT_LINEAR=Pattern.compile("(PORT_"+STAMP+")_Linear"+COPY+"\\.dng");
    private static final Pattern LINEAR=Pattern.compile("("+BURST+COUNT+")_Linear"+COPY+"\\.dng");
    private static final Pattern CLIP=Pattern.compile("(RFLOG_"+STAMP+"(?:_"+CURVE+"_[13]x(?:_18p)?)?)"+COPY+"\\.mp4");
    private static final Pattern EXPORT=Pattern.compile("(RFLOOK_"+STAMP+"_"+CURVE+"_"+LUT+EV+")"+COPY+"\\.mp4");

    final String group;
    final int kind;
    private MediaNames(String group,int kind){this.group=group;this.kind=kind;}

    static MediaNames identify(String owner,String folder,String name,String mime,int pending,int trashed){
        if(!"lab.x200s.raw".equals(owner)||pending!=0||trashed!=0||name==null||name.length()>140)return null;
        Matcher m;
        int kind;
        if(PHOTOS.equals(folder)&&"image/jpeg".equals(mime)){
            m=(name.startsWith("PORT_")?PORTABLE:PHOTO).matcher(name);kind=JPEG;
        }else if(COPIES.equals(folder)&&("image/x-adobe-dng".equals(mime)||"image/dng".equals(mime)||"image/x-dng".equals(mime))){
            m=(name.startsWith("PORT_")?PORT_LINEAR:LINEAR).matcher(name);kind=DOWNLOAD;
        }else if(MOVIES.equals(folder)&&"video/mp4".equals(mime)){
            if(name.startsWith("RFVIDEO_")){m=RECORDING.matcher(name);kind=VIDEO;}
            else if(name.startsWith("RFLOOK_")){m=EXPORT.matcher(name);kind=LOOK;}
            else{m=CLIP.matcher(name);kind=LOG;}
        }else return null;
        if(!m.matches())return null;
        try{LocalDateTime.parse(m.group(2),FORMAT);}
        catch(DateTimeParseException ex){return null;}
        return new MediaNames(m.group(1),kind);
    }
}
