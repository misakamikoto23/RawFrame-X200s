package lab.x200s.raw;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.BasicFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Reports stay discoverable when their corresponding images have been moved or removed. */
final class ReportHistory {
    private static final String STAMP="[0-9]{8}_[0-9]{6}_[0-9]{3}";
    private static final Pattern STILL=Pattern.compile("SHIFT_"+STAMP+"_[13]x(?:_(?:16|32|HDR48|64))?");
    private static final Pattern REEL=Pattern.compile("RF_"+STAMP);
    private static final Pattern VIDEO=Pattern.compile("RFVIDEO_"+STAMP+"(?:_(?:RFLOG|SLOG3|SLOG2|VLOG|LOGC3|HLG10))?");
    private static final Pattern MOVIE=Pattern.compile("RF(?:LOG|TEST)_"+STAMP+
            "(?:_(?:SLOG3|SLOG2|VLOG|LOGC3|RFLOG)_[13]x(?:_18p)?)?");
    private static final String[] PHOTO={"shift.json","frames.csv","motion_frames.csv","motion_ois.csv","motion_gyro.csv"};
    private static final String[] TAKE={"take.json","frames.csv"};
    private static final String[] PORTABLE={"capture.json","frames.csv","motion_frames.csv","motion_ois.csv","motion_gyro.csv"};
    private static final String[] RECORDING={"movie.json"};
    private static final String[] LOG={"movie.json","frames.csv"};
    private static final String[] TEST={"movie.json","frames.csv","progress.json"};
    private static final String[] EXPORT={"Layout-15.json","Synthetic-15.json","Synthetic-17.json","Synthetic-18.json"};
    final List<Item> items=new ArrayList<>();
    int skipped;

    private static BasicFileAttributes attrs(Path path)throws IOException{
        return Files.readAttributes(path,BasicFileAttributes.class,NOFOLLOW_LINKS);
    }
    // Some desktop providers omit inode keys. Never compare two absent keys as equal.
    private static Object identity(BasicFileAttributes a){
        Object key=a.fileKey();
        return key!=null?key:a.creationTime();
    }
    private static final class Folder {
        final Folder parent;
        final Path path;
        final Object key;
        Folder(Folder parent,Path path)throws IOException{
            this.parent=parent;
            this.path=path;
            BasicFileAttributes a=attrs(path);
            if(!a.isDirectory()||a.isOther()||a.isSymbolicLink())throw new IOException("报告目录不可用");
            key=identity(a);
        }
        boolean matches(BasicFileAttributes a){
            return a.isDirectory()&&!a.isOther()&&!a.isSymbolicLink()&&key.equals(identity(a));
        }
        boolean unchanged()throws IOException{
            return (parent==null||parent.unchanged())&&matches(attrs(path))&&
                (!RawHistory.PORTABLE_DIR.matcher(path.getFileName().toString()).matches()||RawHistory.marked(path));
        }
    }
    static final class Item {
        final String group;
        final Path file;
        final long bytes,when;
        private final Folder dir;
        private final BasicFileAttributes stamp;
        private final long checksum;
        private Item(Folder dir,String group,Path file,BasicFileAttributes stamp)throws IOException{
            this.group=group;this.dir=dir;this.file=file;this.stamp=stamp;
            bytes=stamp.size();when=stamp.lastModifiedTime().toMillis();
            checksum=stamp.fileKey()==null?checksum():-1;
        }
        // Providers without a file key may also reuse creation times after a rename.
        private long checksum()throws IOException{
            CRC32 crc=new CRC32();
            try(InputStream in=Files.newInputStream(file,NOFOLLOW_LINKS)){
                byte[] block=new byte[16384];
                int length;
                while((length=in.read(block))!=-1)crc.update(block,0,length);
            }
            return crc.getValue();
        }
        private boolean matches(BasicFileAttributes a){
            return a.isRegularFile()&&a.size()==bytes&&identity(stamp).equals(identity(a))
                &&stamp.creationTime().equals(a.creationTime())&&stamp.lastModifiedTime().equals(a.lastModifiedTime());
        }
        boolean unchanged()throws IOException{
            return dir.unchanged()&&matches(attrs(file))&&(checksum<0||checksum==checksum());
        }
        boolean remove()throws IOException{
            if(!unchanged())return false;
            // Use a pinned parent directory for the final check and unlink where supported.
            try(DirectoryStream<Path> stream=Files.newDirectoryStream(dir.path)){
                if(stream instanceof SecureDirectoryStream){
                    SecureDirectoryStream<Path> parent=(SecureDirectoryStream<Path>)stream;
                    Path name=file.getFileName();
                    if(!dir.matches(parent.getFileAttributeView(BasicFileAttributeView.class).readAttributes())||
                       !matches(parent.getFileAttributeView(name,BasicFileAttributeView.class,NOFOLLOW_LINKS).readAttributes()))
                        return false;
                    parent.deleteFile(name);
                    return true;
                }
            }
            if(!unchanged())return false;
            Files.delete(file);
            return true;
        }
    }

    private void add(Folder dir,String group,String name){
        Path file=dir.path.resolve(name);
        try{
            BasicFileAttributes a=attrs(file);
            if(a.isRegularFile())items.add(new Item(dir,group,file,a));
            else skipped++;
        }catch(NoSuchFileException ignored){
            // Reports are optional and a previous cleanup can leave only part of a set.
        }catch(IOException|SecurityException ex){skipped++;}
    }
    private void groups(Folder folder,String type)throws IOException{
        try(DirectoryStream<Path> dirs=Files.newDirectoryStream(folder.path)){
            for(Path path:dirs){
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                String id=path.getFileName().toString();
                String[] names;
                if(type.equals("MovieReports")&&MOVIE.matcher(id).matches())
                    names=id.startsWith("RFTEST_")?TEST:LOG;
                else if(type.equals("MovieReports")&&VIDEO.matcher(id).matches())names=RECORDING;
                else if(type.equals("RawFrame")&&RawHistory.PORTABLE_DIR.matcher(id).matches())names=PORTABLE;
                else if(type.equals("RawFrame")&&STILL.matcher(id).matches())names=PHOTO;
                else if(!type.equals("MovieReports")&&REEL.matcher(id).matches()){
                    names=TAKE;
                    if(type.equals("BenchReports"))id="BENCH_"+id;
                }else continue;
                try{
                    Folder group=new Folder(folder,path);
                    if(names==PORTABLE&&!RawHistory.marked(path)){skipped++;continue;}
                    for(String name:names)add(group,id,name);
                }catch(IOException|SecurityException ex){skipped++;}
            }
        }
    }
    static ReportHistory scan(Path root)throws IOException{
        root=root.toAbsolutePath().normalize();
        if(root.getParent()==null||!"RawFrame".equals(root.getFileName().toString()))
            throw new IOException("原帧目录不可用");
        ReportHistory out=new ReportHistory();
        Folder app=new Folder(null,root.getParent());
        for(String name:new String[]{"RawFrame","BenchReports","MovieReports","ExportReports"}){
            try{
                Folder folder=new Folder(app,app.path.resolve(name));
                if(name.equals("ExportReports")){
                    for(String item:EXPORT)out.add(folder,"EXPORT_"+item,item);
                }else out.groups(folder,name);
            }catch(InterruptedIOException e){throw e;}
            catch(NoSuchFileException ignored){}
            catch(IOException|SecurityException|DirectoryIteratorException ex){out.skipped++;}
        }
        return out;
    }
    private ReportHistory(){}
}
