package lab.x200s.raw;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static lab.x200s.raw.HistoryLibrary.*;
import static lab.x200s.raw.RawHistory.*;

/** Pure JDK test. Pass a scratch parent. Public files are local fixtures, never real MediaStore items. */
public final class HistoryLibraryTest {
    private static final String A="SHIFT_20261220_114201_001_1x_HDR48";
    private static final String B="SHIFT_20261220_114201_001_3x_32";
    private static final String C="SHIFT_20261220_114202_002_3x_64";
    private static final String R="RF_20261220_114203_003";
    private static final String L="RFLOG_20261220_114204_004_SLOG3_1x_18p";
    private static final String E="RFLOOK_20261220_114205_005_SLOG3_Amber_EV+1.0";
    private final Path base,raw;
    private final Map<String,Path> media=new LinkedHashMap<>();
    private final Set<String> calls=new HashSet<>();
    private final String jpeg,first,second,other,log,look;

    private static Set<String> set(String... values){return new LinkedHashSet<>(Arrays.asList(values));}
    private static void check(boolean pass,String why){if(!pass)throw new AssertionError(why);}
    private static Path file(Path dir,String name)throws IOException{
        return Files.write(dir.resolve(name),new byte[]{1,2,3},StandardOpenOption.CREATE_NEW);
    }
    private static Path dng(Path dir,String name,int kind)throws IOException{
        Path path=dir.resolve(name);
        HistoryDngTest.stub(path,dir.getFileName().toString(),kind);
        return path;
    }
    private String publish(String folder,String name)throws IOException{
        String uri="content://fixture/"+media.size();
        media.put(uri,file(Files.createDirectories(base.resolve(folder)),name));
        return uri;
    }
    private HistoryLibraryTest(Path scratch)throws IOException{
        base=Files.createTempDirectory(scratch,"library-");
        Path app=Files.createDirectory(base.resolve("app"));
        raw=Files.createDirectory(app.resolve("RawFrame"));
        for(String id:set(A,B,C)){
            Path dir=Files.createDirectory(raw.resolve(id));
            dng(dir,"RAW_00.dng",0);
            if(!id.equals(C))dng(dir,id+"_Linear.dng",1);
            file(dir,"shift.json");file(dir,"frames.csv");
        }
        dng(raw.resolve(A),"RAW_47.dng",0);
        Path reel=Files.createDirectory(raw.resolve(R));
        dng(reel,R+"_000000.dng",3);file(reel,"take.json");
        file(Files.createDirectories(app.resolve("BenchReports").resolve(R)),"take.json");
        file(Files.createDirectories(app.resolve("MovieReports").resolve(L)),"movie.json");
        for(int i=0;i<13;i++){
            String id=String.format(Locale.US,"SHIFT_20261218_1200%02d_000_1x_16",i);
            file(Files.createDirectory(raw.resolve(id)),"shift.json");
        }
        jpeg=publish(MediaNames.PHOTOS,A+".jpg");
        first=publish(MediaNames.COPIES,A+"_Linear.dng");
        second=publish(MediaNames.COPIES,A+"_Linear (1).dng");
        other=publish(MediaNames.COPIES,B+"_Linear.dng");
        log=publish(MediaNames.MOVIES,L+".mp4");
        look=publish(MediaNames.MOVIES,E+".mp4");
    }
    private HistoryLibrary snapshot()throws IOException{
        HistoryLibrary h=new HistoryLibrary(RawHistory.scan(raw),ReportHistory.scan(raw));
        for(Map.Entry<String,Path> e:media.entrySet()){
            String uri=e.getKey();Path p=e.getValue();
            if(!Files.exists(p))continue;
            String folder=base.relativize(p.getParent()).toString().replace('\\','/')+"/";
            String name=p.getFileName().toString();
            String mime=name.endsWith(".jpg")?"image/jpeg":name.endsWith(".dng")?"image/x-adobe-dng":"video/mp4";
            MediaNames id=MediaNames.identify("lab.x200s.raw",folder,name,mime,0,0);
            check(id!=null,"fixture rejected "+name);
            long size=Files.size(p);
            h.addCopy(new Copy(id.group,id.kind,name,mime,uri,size,()->{
                check(!beginWrite(),"writer entered during public removal");
                calls.add(uri);
                if(Files.size(p)!=size)return false;
                return Files.deleteIfExists(p);
            }),0);
        }
        return h;
    }
    private static void reject(HistoryLibrary h,Selection s)throws IOException{
        try{h.clean(s);}catch(IOException expected){return;}
        throw new AssertionError("invalid cleanup allowed");
    }
    private static void clean(HistoryLibrary h,Selection s,int count)throws IOException{
        check(s.count==count,"preview count");
        Result r=h.clean(s);
        check(r.deleted==count&&r.bytes==s.bytes&&r.skipped==0&&!busy(),"cleanup totals or lease");
        reject(h,s);
    }
    private void listing()throws IOException{
        HistoryLibrary h=snapshot();
        check(h.skipped==0&&h.groups.size()==20,"all groups");
        HistoryLibrary.Group a=h.groups.get(A);
        check(a.count==8&&a.count(SOURCES)==2&&a.count(REPORT)==2&&a.count(MediaNames.DOWNLOAD)==2,
              "multiple stores joined by exact id");
        check(a.originalFolder.equals(raw.resolve(A))&&a.linear.equals(raw.resolve(A).resolve(A+"_Linear.dng")),
              "private paths");
        check(h.groups.get(B).count==5&&h.groups.get(L).count==2&&h.groups.get("BENCH_"+R).count==1,
              "different lens or benchmark joined");
        List<HistoryLibrary.Group> shots=h.list(PHOTOS,false);
        check(shots.size()==16&&shots.get(0).id.equals(C)&&shots.get(1).id.equals(A)&&shots.get(2).id.equals(B)
              &&shots.get(15).id.equals("SHIFT_20261218_120000_000_1x_16"),"date sort, tie-break or limit");
        check(h.list(CLIPS,false).size()==1&&h.list(REELS,false).size()==1&&h.list(COPIES,false).size()==3
              &&h.list(RECORDS,false).size()==19,"filters");
        List<HistoryLibrary.Group> bySize=h.list(0,true);
        check(bySize.size()==20&&bySize.get(0)==a&&h.list(0,false).get(0).id.equals(E),"sort mode");
        for(int i=1;i<bySize.size();i++)check(bySize.get(i-1).bytes>=bySize.get(i).bytes,"size order");
    }
    private void privateOnly()throws IOException{
        HistoryLibrary h=snapshot();
        Selection one=h.select(set(A),SOURCES,set());
        reject(h,h.select(set(A),PUBLIC,set(other)));
        reject(snapshot(),one);
        check(beginWrite(),"writer lease");
        try{reject(h,one);}finally{endWrite();}
        clean(h,one,2);
        h=snapshot();
        check(h.groups.get(A).count==6&&h.groups.get(B).count(SOURCES)==1,"single group isolation");
        Selection multi=h.select(set(B,C,L,"unknown"),ALL,set());
        check(multi.ids.equals(set(B,C,L))&&multi.copies.isEmpty(),"private selection included public media");
        clean(h,multi,8);
        h=snapshot();
        check(h.groups.get(A).count(REPORT)==2&&h.groups.get(B).count==1&&!h.groups.containsKey(C)
              &&h.groups.get(L).count==1&&h.groups.get(R).count==2,"multi-group isolation");
        check(calls.isEmpty(),"private cleanup called public remover");
        for(Path p:media.values())check(Files.exists(p),"public copy deleted");
    }
    private void exactUri()throws IOException{
        HistoryLibrary h=snapshot();
        Selection s=h.select(set(A),0,set(second,other,log,"content://fixture/no-such-row"));
        clean(h,s,1);
        check(s.removed.equals(set(second))&&calls.equals(s.removed)&&!Files.exists(media.get(second)),
              "URI isolation");
        for(String kept:set(first,jpeg,other,log,look))check(Files.exists(media.get(kept)),"unselected copy lost");
        check(snapshot().groups.get(A).count==5,"private files touched by URI selection");
    }
    private void changed()throws IOException{
        Path dir=raw.resolve(A),src=dng(dir,"RAW_03.dng",0),report=dir.resolve("frames.csv");
        HistoryLibrary h=snapshot();
        Selection s=h.select(set(A),SOURCES|REPORT,set(first));
        check(s.count==4,"stale selection precondition");
        Files.move(dir.resolve(A+"_Linear.dng"),base.resolve("moved.dng"));
        Path fresh=dng(dir,"RAW_04.dng",0),extra=file(dir,"motion_gyro.csv");
        for(Path p:new Path[]{report,media.get(first)})Files.write(p,new byte[]{4},StandardOpenOption.APPEND);
        Result r=h.clean(s);
        check(r.skipped==3&&r.deleted==1&&r.bytes==3&&s.removed.isEmpty(),"stale result accounting");
        check(Files.exists(src)&&Files.exists(fresh)&&Files.exists(extra)&&Files.size(report)==4
              &&Files.size(media.get(first))==4&&!Files.exists(dir.resolve("shift.json")),"stale or new files removed");
        check(!busy()&&snapshot().groups.get(A).count(REPORT)==2,"retained records or leaked lease");
    }
    private void portable()throws IOException{
        String p="PORT_20261221_114206_006",v="RFVIDEO_20261221_114207_007";
        Path dir=Files.createDirectory(raw.resolve(p));
        Path nativeFrame=file(dir,"RAW_000000.raw");
        Path dng=Files.write(dir.resolve("RAW_000001.dng"),new byte[]{73,73,42,0,8,0,0,0},StandardOpenOption.CREATE_NEW);
        Path invalid=file(dir,"RAW_000002.dng"),other=file(dir,"RAW_0.raw");
        Path photoReport=file(dir,"capture.json"),frames=file(dir,"frames.csv");
        check(!snapshot().groups.containsKey(p),"unmarked generic folder");
        byte[] mark=p.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path marker=Files.write(dir.resolve(".rawframe"),mark,StandardOpenOption.CREATE_NEW);
        Path videoReport=file(Files.createDirectory(raw.getParent().resolve("MovieReports").resolve(v)),"movie.json");
        String jpgUri=publish(MediaNames.PHOTOS,p+".jpg"),movieUri=publish(MediaNames.MOVIES,v+".mp4");
        HistoryLibrary h=snapshot();
        HistoryLibrary.Group photo=h.groups.get(p),video=h.groups.get(v);
        check(photo.matches(PHOTOS)&&photo.count(PORTABLE)==2&&photo.count(REPORT)==2&&
              photo.count(MediaNames.JPEG)==1&&photo.contents().contains("1 张 DNG")&&
              photo.contents().contains("1 张 RAW")&&!photo.title().contains("超分"),"portable photo display");
        check(video.matches(CLIPS)&&video.count(MediaNames.VIDEO)==1&&video.count(MediaNames.LOG)==0&&
              video.count(REPORT)==1&&video.badge().equals("MP4")&&!video.title().contains("Log"),"standard MP4 display");
        check(h.select(set(p,v),SOURCES|UNFINISHED|LINEAR|CINEMA,set()).count==0,"portable files exposed to legacy options");
        Selection pending=h.select(set(p),ALL,set());
        Files.write(marker,new byte[]{10},StandardOpenOption.APPEND);
        Result r=h.clean(pending);
        check(r.deleted==0&&r.skipped==4&&Files.exists(photoReport)&&Files.exists(nativeFrame),"changed ownership marker");
        check(snapshot().groups.get(p).badge().equals("JPEG"),"unverified files remain protected");
        Files.write(marker,mark,StandardOpenOption.TRUNCATE_EXISTING);
        h=snapshot();
        clean(h,h.select(set(p,v),REPORT,set()),3);
        check(!Files.exists(photoReport)&&!Files.exists(frames)&&!Files.exists(videoReport)&&
              Files.exists(dng)&&Files.exists(nativeFrame)&&Files.exists(marker),"report-only cleanup");
        h=snapshot();
        clean(h,h.select(set(p,v),PORTABLE,set()),2);
        check(!Files.exists(nativeFrame)&&!Files.exists(dng)&&Files.exists(invalid)&&Files.exists(other)&&
              Files.exists(media.get(jpgUri))&&Files.exists(media.get(movieUri)),"raw-only cleanup");
        h=snapshot();
        clean(h,h.select(set(v),0,set(movieUri,jpgUri)),1);
        check(!Files.exists(media.get(movieUri))&&Files.exists(media.get(jpgUri)),"exact generic media URI");
    }
    private void portableProfiles()throws Exception{
        String id="PORT_20261221_131415_001";
        Path dir=Files.createDirectory(raw.resolve(id));
        Path marker=Files.write(dir.resolve(".rawframe"),id.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        Path original=file(dir,"RAW_000000.raw");
        Path linear=dir.resolve(id+"_Linear.dng");
        try(ShiftDng out=new ShiftDng(dir.toFile(),linear.getFileName().toString(),96,64,1,"",3,true,
                1650000000000L,10000000L,200,"Example","Camera")){
            out.write(0,64,java.nio.ByteBuffer.allocateDirect(6*96*64));out.finish();
        }
        check(HistoryDng.linear(linear),"verify portable Linear DNG");
        String copy=publish(MediaNames.COPIES,id+"_Linear.dng");
        String baseName="RFVIDEO_20261221_131415_002_";
        for(String mode:set("RFLOG","SLOG3","SLOG2","VLOG","LOGC3","HLG10")){
            String video=baseName+mode;
            file(Files.createDirectory(raw.getParent().resolve("MovieReports").resolve(video)),"movie.json");
            publish(MediaNames.MOVIES,video+".mp4");
            HistoryLibrary.Group group=snapshot().groups.get(video);
            check(group!=null&&group.count(REPORT)==1&&group.count(MediaNames.VIDEO)==1
                    &&group.title().contains(mode.equals("HLG10")?"HDR":"Log"),mode+" grouping");
        }
        HistoryLibrary h=snapshot();
        HistoryLibrary.Group p=h.groups.get(id);
        check(p.linear.equals(linear)&&p.title().contains("合成")&&p.count(MediaNames.DOWNLOAD)==1,"HDR grouping");
        Selection selected=h.select(set(id),LINEAR,set());
        Files.write(marker,new byte[]{1},StandardOpenOption.APPEND);
        check(h.clean(selected).skipped==1&&Files.exists(linear),"marker required on linear cleanup");
        Files.write(marker,id.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        h=snapshot();clean(h,h.select(set(id),LINEAR,set()),1);
        check(!Files.exists(linear)&&Files.exists(original)&&Files.exists(media.get(copy)),"HDR cleanup boundaries");
    }
    public static void main(String[] args)throws Exception{
        check(args.length==1,"pass scratch parent");
        HistoryLibraryTest test=new HistoryLibraryTest(Paths.get(args[0]).toAbsolutePath().normalize());
        test.listing();test.privateOnly();test.exactUri();test.changed();test.portable();
        test.portableProfiles();
        System.out.println("HistoryLibrary passed: legacy and portable groups, sort/filter, private masks, exact URI, leases and stale entries");
    }
}
