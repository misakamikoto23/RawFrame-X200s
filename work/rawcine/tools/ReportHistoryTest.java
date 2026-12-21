package lab.x200s.raw;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.Map;
import static java.nio.file.StandardOpenOption.CREATE_NEW;

/** Host-only synthetic files in a new directory under the supplied scratch path. */
public final class ReportHistoryTest {
    private static final String STAMP="20261220_200100_456";
    private static final String SHIFT="SHIFT_"+STAMP+"_1x_HDR48", REEL="RF_"+STAMP;
    private static final String LEGACY="SHIFT_"+STAMP+"_3x";
    private static final String LOG="RFLOG_"+STAMP, TEST="RFTEST_"+STAMP+"_SLOG3_3x_18p";
    private static final String RFLOG=LOG+"_RFLOG_1x";
    private static void check(boolean condition,String msg){
        if(!condition)throw new AssertionError(msg);
    }
    private static Path write(Path parent,String name)throws IOException{
        Path file=parent.resolve(name);
        Files.createDirectories(file.getParent());
        return Files.write(file,new byte[]{1,2,3,4},CREATE_NEW);
    }
    private static void stale(ReportHistory.Item item,Path protectedPath)throws IOException{
        try{check(!item.remove(),"stale item deleted");}
        catch(NoSuchFileException ignored){}
        check(Files.exists(protectedPath),"target changed");
    }
    public static void main(String[] args)throws IOException{
        Path app=Files.createTempDirectory(Paths.get(args[0]),"report-test-").toAbsolutePath().normalize();
        Path root=Files.createDirectory(app.resolve("RawFrame"));
        check(ReportHistory.scan(root).items.isEmpty(),"empty first launch");
        Map<Path,String> expected=new HashMap<>();
        for(String n:new String[]{"shift.json","frames.csv","motion_gyro.csv","motion_frames.csv","motion_ois.csv"})
            expected.put(write(root,SHIFT+"/"+n),SHIFT);
        expected.put(write(root,LEGACY+"/shift.json"),LEGACY);
        expected.put(write(root,REEL+"/take.json"),REEL);
        expected.put(write(root,REEL+"/frames.csv"),REEL);
        expected.put(write(app,"BenchReports/"+REEL+"/take.json"),"BENCH_"+REEL);
        expected.put(write(app,"MovieReports/"+LOG+"/movie.json"),LOG);
        expected.put(write(app,"MovieReports/"+TEST+"/progress.json"),TEST);
        expected.put(write(app,"MovieReports/"+RFLOG+"/frames.csv"),RFLOG);
        for(String n:new String[]{"Layout-15.json","Synthetic-15.json","Synthetic-17.json","Synthetic-18.json"})
            expected.put(write(app,"ExportReports/"+n),"EXPORT_"+n);
        Path[] keep={write(root,SHIFT+"/RAW_00.dng"),write(root,SHIFT+"/other.json"),
            write(root,SHIFT+"/movie.json"),write(root,REEL+"/note/frames.csv"),
            write(root,SHIFT+"_backup/shift.json"),write(root,"abc/frames.csv"),
            write(app,"MovieReports/"+LOG+"_broken/movie.json"),write(app,"ExportReports/Synthetic-99.json"),
            write(app,"BenchReports/"+REEL+"/movie.json"),write(app,"MovieReports/"+LOG+"/progress.json")};
        Path outside=write(app,"keep/shift.json");
        try{
            Files.createSymbolicLink(root.resolve("SHIFT_"+STAMP+"_1x_32"),outside.getParent());
            Files.createSymbolicLink(root.resolve(LEGACY+"/frames.csv"),outside);
        }catch(UnsupportedOperationException|IOException|SecurityException ex){
            System.out.println("Symbolic links unavailable on host. Skipping link creation.");
        }
        ReportHistory scan=ReportHistory.scan(root);
        check(scan.items.size()==expected.size(),"missing or extra reports");
        Map<Path,ReportHistory.Item> found=new HashMap<>();
        for(ReportHistory.Item i:scan.items){
            check(i.group.equals(expected.get(i.file))&&i.bytes==4&&i.when==Files.getLastModifiedTime(i.file).toMillis()
                &&i.unchanged(),"wrong item "+i.file);
            found.put(i.file,i);
        }
        Path photo=root.resolve(SHIFT+"/shift.json"),reel=root.resolve(REEL+"/take.json");
        check(found.get(photo).remove()&&!Files.exists(photo),"single deletion");
        check(found.get(root.resolve(SHIFT+"/motion_gyro.csv")).remove(),"second sibling deletion");
        Path replacement=root.resolve(SHIFT+"/frames.csv");
        FileTime time=Files.getLastModifiedTime(replacement);
        Files.move(replacement,app.resolve("moved.csv"));
        Files.write(replacement,new byte[]{4,3,2,1},CREATE_NEW);
        Files.setLastModifiedTime(replacement,time);
        stale(found.get(replacement),replacement);
        Files.write(reel,new byte[]{0});
        stale(found.get(reel),reel);
        Path moved=app.resolve("saved"),old=app.resolve("MovieReports");
        Files.move(old,moved);
        Files.createDirectory(old);
        if(Files.readAttributes(old,java.nio.file.attribute.BasicFileAttributes.class).fileKey()==null)
            Files.setAttribute(old,"basic:creationTime",FileTime.fromMillis(time.toMillis()-60000));
        // Moving the same child directory back leaves the file key intact but swaps an ancestor.
        Files.move(moved.resolve(LOG),old.resolve(LOG));
        Path movie=old.resolve(LOG+"/movie.json");
        stale(found.get(movie),movie);
        Files.move(moved.resolve(LOG+"_broken"),old.resolve(LOG+"_broken"));
        for(Path p:keep)check(Files.exists(p),"unrelated file touched");
        check(Files.exists(outside),"external file touched");
        check(ReportHistory.scan(root).items.size()==expected.size()-4,"rescan");
        System.out.println("ReportHistory passed: legacy/current groups, sibling isolation, file and folder replacements.");
    }
}
