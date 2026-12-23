package lab.x200s.raw;

import static lab.x200s.raw.MediaNames.*;

/** Pure JVM checks for the publication policy. No ContentResolver or real media. */
public final class MediaNamesTest {
    private static int checks;
    private static final String OWNER="lab.x200s.raw",STAMP="20260228_013045_056";
    private static final String JPG="image/jpeg",DNG="image/x-adobe-dng",MP4="video/mp4";
    private static void test(boolean ok,String reason){
        if(!ok)throw new AssertionError(reason);
        checks++;
    }
    private static void valid(String path,String id,String extension,String mime,int kind){
        for(String suffix:new String[]{""," (1)","(2)"," (105)"}){
            String name=id+(kind==DOWNLOAD?"_Linear":"")+suffix+extension;
            MediaNames m=identify(OWNER,path,name,mime,0,0);
            test(m!=null&&id.equals(m.group)&&m.kind==kind,name);
            test(identify(OWNER,path,name,mime,1,0)==null,"pending");
            test(identify(OWNER,path,name,mime,0,1)==null,"trash");
            test(identify("another.camera",path,name,mime,0,0)==null,"foreign");
            test(identify(null,path,name,mime,0,0)==null,"unknown owner");
            test(identify(OWNER,path+"Backup/",name,mime,0,0)==null,"nested");
            test(identify(OWNER,path,name,"application/octet-stream",0,0)==null,"unknown MIME");
            test(identify(OWNER,path,"../"+name,mime,0,0)==null,"traversal");
            test(identify(OWNER,path,name+".bak",mime,0,0)==null,"backup");
        }
    }
    private static void invalid(String folder,String name,String mime){
        test(identify(OWNER,folder,name,mime,0,0)==null,name);
    }
    public static void main(String[] args){
        String shift="SHIFT_"+STAMP+"_3x";
        valid(PHOTOS,"PORT_"+STAMP,".jpg",JPG,JPEG);
        valid(MOVIES,"RFVIDEO_"+STAMP,".mp4",MP4,VIDEO);
        valid(COPIES,"PORT_"+STAMP,".dng",DNG,DOWNLOAD);
        for(String name:new String[]{"RFLOG","SLOG3","SLOG2","VLOG","LOGC3","HLG10"})
            valid(MOVIES,"RFVIDEO_"+STAMP+"_"+name,".mp4",MP4,VIDEO);
        invalid(MOVIES,"RFVIDEO_"+STAMP+"_HLG.mp4",MP4);
        invalid(COPIES,"PORT_"+STAMP+"_other.dng",DNG);
        invalid(PHOTOS,"PORT_"+STAMP+"_1x.jpg",JPG);
        invalid(PHOTOS,"RFVIDEO_"+STAMP+".jpg",JPG);
        invalid(MOVIES,"RFVIDEO_"+STAMP+"_SLOG3_1x.mp4",MP4);
        invalid(MOVIES,"PORT_"+STAMP+".mp4",MP4);
        invalid(MOVIES,"RFVIDEO_20260229_010000_777.mp4",MP4);
        valid(PHOTOS,shift,".jpg",JPG,JPEG); // v1.9, before Linear DNG
        for(String count:new String[]{"16","32","HDR48","64"}){
            valid(PHOTOS,shift+"_"+count,".jpg",JPG,JPEG);
            valid(COPIES,shift+"_"+count,".dng",DNG,DOWNLOAD);
        }
        String log="RFLOG_"+STAMP,look="RFLOOK_"+STAMP;
        valid(MOVIES,log,".mp4",MP4,LOG); // v1.2
        for(String profile:new String[]{"SLOG3","SLOG2","VLOG","LOGC3","RFLOG"}){
            valid(MOVIES,log+"_"+profile+"_1x",".mp4",MP4,LOG);
            valid(MOVIES,log+"_"+profile+"_3x_18p",".mp4",MP4,LOG);
            valid(MOVIES,look+"_"+profile+"_500T",".mp4",MP4,LOOK); // legacy, no EV
            for(String token:new String[]{"Soft709","Amber","Mono","Air","Teal","Neon","Bleach","Portrait",
                    "Chrome","NegD","NegT","Print","50D","500T","K64","Standard709"})
                for(String ev:new String[]{"-3.0","-0.7","0.0","+0.1","+2.9","+3.0"})
                    valid(MOVIES,look+"_"+profile+"_"+token+"_EV"+ev,".mp4",MP4,LOOK);
        }
        for(String bad:new String[]{"RFTEST_"+STAMP,"RFLUTTEST_"+STAMP+"_RFLOG_Mono_EV0.0",
                "RFLOG_20260229_120000_000","RFLOG_20261220_250000_000",log+"_SLOG3_2x",
                look+"_RFLOG_Portrait_EV+3.1",look+"_RFLOG_Unknown",log+" (abc)",log+"/raw"})
            invalid(MOVIES,bad+".mp4",MP4);
        invalid(COPIES,shift+"_Linear.dng",DNG);
        invalid(COPIES,shift+"_16.dng",DNG);
        invalid(PHOTOS,shift+"_48.jpg",JPG);
        invalid(PHOTOS,shift+"_16_Linear.dng",DNG);
        invalid(MOVIES,null,MP4);
        invalid(null,log+".mp4",MP4);
        invalid(MOVIES,log+".mp4",null);
        System.out.println("MediaNames passed "+checks+" group, version, owner, location and publication checks.");
    }
}
