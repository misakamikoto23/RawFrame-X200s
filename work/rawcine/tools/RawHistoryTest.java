package lab.x200s.raw;

import java.io.IOException;
import java.nio.file.*;
import java.util.Arrays;
import static lab.x200s.raw.RawHistory.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Host-only. Pass an empty scratch directory. All DNGs are synthetic sparse fixtures. */
public final class RawHistoryTest {
    private static final int ALL=SOURCES|UNFINISHED|LINEAR|CINEMA;
    private static final String COMPLETE="SHIFT_20261220_114201_001_1x_HDR48";
    private static final String PARTIAL="SHIFT_20261220_114302_002_3x_64";
    private static final String VIDEO="RF_20261220_114403_003";
    private static final byte[] KEEP={12,20,10};

    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static Path create(Path parent,String name)throws IOException{
        return Files.createDirectory(parent.resolve(name));
    }
    private static Path stub(Path dir,String name,int kind)throws IOException{
        Path p=dir.resolve(name);
        HistoryDngTest.stub(p,dir.getFileName().toString(),kind);
        return p;
    }
    private static Path marker(Path dir,String name)throws IOException{
        return Files.write(dir.resolve(name),KEEP,StandardOpenOption.CREATE_NEW);
    }
    private static void retained(Path... paths)throws IOException{
        for(Path p:paths)check(Arrays.equals(Files.readAllBytes(p),KEEP),"changed protected file "+p);
    }
    private static void verify(Plan plan,int mask,int groups,Path... selected)throws IOException{
        long bytes=0;
        for(Path p:selected)bytes+=Files.size(p);
        check(plan.count(mask)==selected.length,"preview file count "+mask);
        check(plan.groups(mask)==groups,"preview group count "+mask);
        check(plan.bytes(mask)==bytes,"preview byte count "+mask);
        Result result=plan.clean(mask);
        check(result.deleted==selected.length&&result.skipped==0&&result.bytes==bytes,"actual totals "+mask);
        for(Path p:selected)check(Files.notExists(p,NOFOLLOW_LINKS),"still present "+p);
    }
    private static void independent(Path root)throws IOException{
        Path complete=create(root,COMPLETE),partial=create(root,PARTIAL),movie=create(root,VIDEO);
        Path a=stub(complete,"RAW_00.dng",0),b=stub(complete,"RAW_47.dng",0);
        Path l=stub(complete,COMPLETE+"_Linear.dng",1),c=stub(partial,"RAW_00.dng",0);
        Path v0=stub(movie,VIDEO+"_000000.dng",2),v1=stub(movie,VIDEO+"_000001.dng",3);
        Path v2=stub(movie,VIDEO+"_000002.dng",4);
        Path jpeg=marker(complete,COMPLETE+".jpg"),mp4=marker(movie,VIDEO+".mp4");
        Path csv=marker(complete,"frames.csv"),other=marker(partial,"holiday.dng");
        Path nested=stub(create(create(root,"another-app"),PARTIAL),"RAW_00.dng",0);
        Plan plan=scan(root);
        check(plan.groups(ALL)==3&&plan.count(ALL)==7,"overlap counted twice or unknown file included");
        check(plan.groups(SOURCES|LINEAR)==1&&plan.count(0)==0&&plan.bytes(0)==0,"selection totals");
        verify(plan,SOURCES,1,a,b);
        check(Files.exists(l)&&Files.exists(c)&&Files.exists(v0)&&Files.exists(v1),"unsafe default selection");
        verify(scan(root),UNFINISHED,1,c);
        verify(scan(root),LINEAR,1,l);
        verify(scan(root),CINEMA,1,v0,v1,v2);
        retained(jpeg,mp4,csv,other);
        check(Files.exists(nested)&&scan(root).count(ALL)==0,"unexpected recursion or stale entries");
    }
    private static void linearOnly(Path root)throws IOException{
        Path dir=create(root,COMPLETE),old=create(root,"SHIFT_20261220_123456_001_3x");
        Path src=stub(dir,"RAW_00.dng",0),l=stub(dir,COMPLETE+"_Linear.dng",1);
        Path legacy=stub(old,"RAW_00.dng",5);
        verify(scan(root),LINEAR,1,l);
        check(Files.exists(src)&&Files.exists(legacy),"linear-only removal damaged originals");
        check(scan(root).count(SOURCES)==0,"missing linear DNG still treated as protected backup");
    }
    private static void combinations(Path root)throws IOException{
        Path dir=create(root,COMPLETE),partial=create(root,PARTIAL),movie=create(root,VIDEO);
        Path a=stub(dir,"RAW_01.dng",0),l=stub(dir,COMPLETE+"_Linear.dng",1);
        Path c=stub(partial,"RAW_00.dng",0),v=stub(movie,VIDEO+"_000000.dng",2);
        verify(scan(root),SOURCES|LINEAR,1,a,l);
        verify(scan(root),CINEMA|UNFINISHED,2,c,v);
        check(scan(root).count(ALL)==0,"clean scan");
    }
    private static void changed(Path root)throws IOException{
        Path dir=create(root,COMPLETE);
        Path raw=stub(dir,"RAW_00.dng",0),linear=stub(dir,COMPLETE+"_Linear.dng",1);
        Plan plan=scan(root);
        check(plan.count(SOURCES)==1,"missing primary source");
        Files.move(linear,root.getParent().resolve("moved.dng"));
        Result result=plan.clean(SOURCES);
        check(result.deleted==0&&result.skipped==1&&result.bytes==0&&Files.exists(raw),
              "last RAW deleted after losing its composite");
        plan=scan(root);
        check(plan.count(UNFINISHED)==1,"missing unfinished frame");
        Path added=stub(dir,"RAW_01.dng",0);
        Files.move(raw,root.getParent().resolve("before.dng"));
        Path replacement=marker(dir,"RAW_00.dng");
        result=plan.clean(UNFINISHED);
        check(result.deleted==0&&result.skipped==1&&Files.exists(added),"removed new or replaced file");
        retained(replacement);
    }
    private static void boundaries(Path root)throws IOException{
        Path dir=create(root,PARTIAL),wrong=marker(dir,"RAW_00.dng");
        Path mismatch=dir.resolve("RAW_01.dng");
        HistoryDngTest.stub(mismatch,COMPLETE,0);
        Path outside=create(root.getParent(),COMPLETE),target=stub(outside,"RAW_00.dng",0);
        Path other=create(root.getParent(),PARTIAL),target2=stub(other,"RAW_02.dng",0);
        Path link=root.resolve(COMPLETE),link2=dir.resolve("RAW_02.dng");
        boolean links=false;
        try{
            Files.createSymbolicLink(link,outside);
            Files.createSymbolicLink(link2,target2);
            links=true;
        }catch(UnsupportedOperationException|IOException|SecurityException e){
            System.out.println("Symbolic links unavailable on this host, skipped link checks.");
        }
        check(scan(root).count(ALL)==0,"foreign or linked DNG offered for deletion");
        check(Files.exists(mismatch)&&Files.exists(target)&&Files.exists(target2),"boundary violation");
        if(links)check(Files.isSymbolicLink(link)&&Files.isSymbolicLink(link2),"links changed");
        retained(wrong);
    }
    private static void interrupted(Path root)throws IOException{
        Path shot=create(root,PARTIAL),reel=create(root,VIDEO);
        Path temp=stub(shot,"RAW_01.dng.partial",0),movie=stub(reel,".frame.part",2);
        for(Path p:new Path[]{temp,movie}){
            try(java.nio.channels.FileChannel f=java.nio.channels.FileChannel.open(p,StandardOpenOption.WRITE)){
                f.truncate(16384);
            }
        }
        Path wrong=marker(shot,"RAW_02.dng.partial"),other=marker(shot,".rf-linear-357.part");
        Path outOfRange=stub(shot,"RAW_64.dng",0);
        Plan plan=scan(root);
        check(plan.count(ALL)==2,"unrecognised temp files or extra index included");
        verify(plan,UNFINISHED,1,temp);
        verify(scan(root),CINEMA,1,movie);
        retained(wrong,other);
        check(Files.exists(outOfRange),"out-of-range frame deleted");
    }
    private static void writing(Path root)throws IOException{
        Path shot=create(root,PARTIAL),src=stub(shot,"RAW_03.dng",0);
        Plan plan=scan(root);
        check(!busy()&&beginWrite()&&beginWrite()&&busy(),"writers not tracked");
        for(int i=0;i<2;i++){
            try{plan.clean(UNFINISHED);throw new AssertionError("cleaned during write");}
            catch(IOException expected){check(Files.exists(src),"active raw removed");}
            endWrite();
        }
        check(!busy(),"writer lock leaked");
        verify(plan,UNFINISHED,1,src);
        Path fresh=stub(shot,"RAW_03.dng",0);
        try{plan.clean(UNFINISHED);throw new AssertionError("reused stale plan");}
        catch(IOException expected){check(Files.exists(fresh),"stale plan deleted a new file");}
        check(!busy(),"cleaner lock leaked");
    }
    public static void main(String[] args)throws Exception{
        check(args.length==1,"pass one empty scratch directory");
        Path scratch=Paths.get(args[0]).toAbsolutePath().normalize();
        check(Files.isDirectory(scratch,NOFOLLOW_LINKS),"scratch directory required");
        try(DirectoryStream<Path> files=Files.newDirectoryStream(scratch)){
            check(!files.iterator().hasNext(),"scratch directory must be empty");
        }
        independent(create(create(scratch,"independent"),"RawFrame"));
        linearOnly(create(create(scratch,"linearOnly"),"RawFrame"));
        combinations(create(create(scratch,"combined"),"RawFrame"));
        changed(create(create(scratch,"changed"),"RawFrame"));
        boundaries(create(create(scratch,"boundaries"),"RawFrame"));
        interrupted(create(create(scratch,"interrupted"),"RawFrame"));
        writing(create(create(scratch,"writing"),"RawFrame"));
        System.out.println("RawHistory category isolation, totals, combinations, snapshots and boundaries passed.");
    }
}
