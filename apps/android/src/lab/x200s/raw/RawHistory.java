package lab.x200s.raw;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** A one-use, previewable list of individual files. Never walk or remove a directory. */
final class RawHistory {
    static final int SOURCES=1, UNFINISHED=2, LINEAR=4, CINEMA=8, PORTABLE=1024;
    static final int RAW_KINDS=SOURCES|UNFINISHED|LINEAR|CINEMA|PORTABLE;
    private static final String STAMP="[0-9]{8}_[0-9]{6}_[0-9]{3}";
    static final Pattern SHIFT=Pattern.compile("SHIFT_"+STAMP+"_[13]x(?:_(16|32|HDR48|64))?");
    private static final Pattern REEL=Pattern.compile("RF_"+STAMP);
    static final Pattern PORTABLE_DIR=Pattern.compile("PORT_"+STAMP);
    private static final Pattern PORTABLE_FRAME=Pattern.compile("RAW_[0-9]{6}\\.(?:dng|raw)");
    private static final Pattern PHOTO=Pattern.compile("RAW_([0-9]{2})\\.dng(\\.partial)?");
    private static final Pattern TEMP=Pattern.compile("\\.rf-linear-[0-9]+\\.part");

    // Camera and disk callbacks run on different threads. Keep the lease until the last
    // writer finishes, including when the activity has already detached its engine.
    private static int writers;
    private static boolean cleaning;
    static synchronized boolean beginWrite(){
        if(cleaning)return false;
        writers++;
        return true;
    }
    static synchronized void endWrite(){ writers--; }
    static synchronized boolean busy(){return cleaning||writers>0;}
    static synchronized boolean beginClean(){
        if(busy())return false;
        return cleaning=true;
    }
    static synchronized void endClean(){cleaning=false;}

    private static BasicFileAttributes attrs(Path path)throws IOException{
        return Files.readAttributes(path,BasicFileAttributes.class,NOFOLLOW_LINKS);
    }
    private static void checkRoot(Path root)throws IOException{
        if(root.getParent()==null||!"RawFrame".equals(root.getFileName().toString())||
           !attrs(root.getParent()).isDirectory()||!attrs(root).isDirectory())
            throw new IOException("原帧存储目录不可用");
    }
    private static boolean sameDirectory(Path dir,Object key)throws IOException{
        BasicFileAttributes now=attrs(dir);
        return now.isDirectory()&&Objects.equals(key,now.fileKey());
    }
    // DngCreator has no RawFrame reel tag. The app marks a newly created private
    // capture directory once and keeps the marker even after metadata cleanup.
    static boolean marked(Path dir)throws IOException{
        String id=dir.getFileName().toString();
        if(!PORTABLE_DIR.matcher(id).matches()||!attrs(dir).isDirectory())return false;
        Path marker=dir.resolve(".rawframe");
        BasicFileAttributes a=attrs(marker);
        if(!a.isRegularFile()||a.size()!=id.length())return false;
        try(InputStream in=Files.newInputStream(marker,NOFOLLOW_LINKS)){
            for(int i=0;i<id.length();i++)if(in.read()!=id.charAt(i))return false;
            return in.read()==-1;
        }
    }
    private static boolean tiff(Path file)throws IOException{
        try(DataInputStream in=new DataInputStream(Files.newInputStream(file,NOFOLLOW_LINKS))){
            int magic=in.readInt();
            return magic==0x49492a00||magic==0x4d4d002a;
        }
    }
    // A crash can leave a truncated file. Require the app's header and the exact
    // temporary naming convention. Unknown or headerless fragments stay untouched.
    private static boolean partial(Path file,String id,boolean linear)throws IOException{
        byte[] header=new byte[4096];
        try(DataInputStream in=new DataInputStream(Files.newInputStream(file,NOFOLLOW_LINKS))){
            in.readFully(header);
        }catch(EOFException ex){return false;}
        String s=new String(header,StandardCharsets.ISO_8859_1);
        if(!s.startsWith("II*\0")||!s.contains("RawFrame "))return false;
        if(!linear)return s.contains(id+"\0");
        if(PORTABLE_DIR.matcher(id).matches())
            return s.contains(" Portable Linear 709\0")&&
                    (s.contains("RawFrame Portable Shift\0")||s.contains("RawFrame Portable HDR\0"));
        return s.contains("RawFrame Shift\0")&&s.contains("Linear 709\0");
    }
    private static final class Entry {
        final int kind;
        final Path file;
        final BasicFileAttributes stamp;
        Entry(int kind,Path file)throws IOException{
            this.kind=kind;this.file=file;stamp=attrs(file);
        }
        boolean valid(String id)throws IOException{
            if(!stamp.isRegularFile())return false;
            String name=file.getFileName().toString();
            if(kind==PORTABLE)return stamp.size()>0&&
                (name.endsWith(".raw")||stamp.size()>=8&&tiff(file));
            if(name.endsWith(".partial")||name.endsWith(".part"))
                return partial(file,id,name.startsWith(".rf-linear-"));
            if(kind==LINEAR)return HistoryDng.linear(file);
            return kind==CINEMA?HistoryDng.cinema(file,id):HistoryDng.original(file,id);
        }
        boolean unchanged(String id)throws IOException{
            BasicFileAttributes a=attrs(file);
            return a.isRegularFile()&&stamp.size()==a.size()&&stamp.lastModifiedTime().equals(a.lastModifiedTime())
                &&Objects.equals(stamp.fileKey(),a.fileKey())&&stamp.creationTime().equals(a.creationTime())&&
                (!id.startsWith("PORT_")||marked(file.getParent()))&&valid(id);
        }
    }
    private static final class Group {
        final Path dir;
        final Object key;
        final String id;
        final List<Entry> items=new ArrayList<>();
        Entry linear;
        int kinds;
        Group(Path dir,Object key){
            this.dir=dir;this.key=key;id=dir.getFileName().toString();
        }
        void add(Entry item){
            items.add(item);
            kinds|=item.kind;
        }
    }
    static final class Result {
        int deleted,skipped;
        long bytes;
    }
    interface Visitor {void add(String group,int kind,Path file,long bytes,long when);}
    static final class Plan {
        private final List<Group> folders=new ArrayList<>();
        private final Path root;
        private final Object key;
        private boolean used;
        int unverified;
        private Plan(Path root)throws IOException{this.root=root;key=attrs(root).fileKey();}
        void visit(Visitor v){
            for(Group g:folders)for(Entry e:g.items)
                v.add(g.id,e.kind,e.file,e.stamp.size(),e.stamp.lastModifiedTime().toMillis());
        }
        int groups(int mask){
            int n=0;
            for(Group g:folders)if((g.kinds&mask)!=0)n++;
            return n;
        }
        int count(int mask){
            int n=0;
            for(Group g:folders)for(Entry e:g.items)if((e.kind&mask)!=0)n++;
            return n;
        }
        long bytes(int mask){
            long n=0;
            for(Group g:folders)for(Entry e:g.items)if((e.kind&mask)!=0)n+=e.stamp.size();
            return n;
        }
        private void inspect(Path dir)throws IOException{
            String id=dir.getFileName().toString();
            Matcher shift=SHIFT.matcher(id);
            boolean cinema=REEL.matcher(id).matches();
            boolean portable=PORTABLE_DIR.matcher(id).matches();
            if(!cinema&&!portable&&!shift.matches())return;
            BasicFileAttributes a=attrs(dir);
            if(!a.isDirectory()||portable&&!marked(dir)){unverified++;return;}
            Group g=new Group(dir,a.fileKey());
            int limit=0;
            if(!cinema&&!portable){
                String suffix=shift.group(1);
                limit=suffix==null?16:"HDR48".equals(suffix)?48:Integer.parseInt(suffix);
            }
            if(!cinema){
                Path linear=dir.resolve(id+"_Linear.dng");
                if(!Files.notExists(linear,NOFOLLOW_LINKS)){
                    Entry e=new Entry(LINEAR,linear);
                    if(e.valid(id))g.linear=e;
                    else unverified++;
                }
            }
            Pattern sequence=cinema?Pattern.compile(Pattern.quote(id)+"_[0-9]{6}\\.dng"):null;
            try(DirectoryStream<Path> list=Files.newDirectoryStream(dir)){
                for(Path file:list){
                    if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                    String name=file.getFileName().toString();
                    int kind;
                    if(portable){
                        if(TEMP.matcher(name).matches())kind=UNFINISHED;
                        else if(PORTABLE_FRAME.matcher(name).matches())kind=PORTABLE;
                        else continue;
                    }else if(cinema){
                        if(!sequence.matcher(name).matches()&&!name.equals(".frame.part"))continue;
                        kind=CINEMA;
                    }else{
                        Matcher frame=PHOTO.matcher(name);
                        if(TEMP.matcher(name).matches())kind=UNFINISHED;
                        else if(frame.matches()&&Integer.parseInt(frame.group(1))<limit)
                            kind=g.linear!=null&&frame.group(2)==null?SOURCES:UNFINISHED;
                        else continue;
                    }
                    try{
                        Entry e=new Entry(kind,file);
                        if(e.valid(id))g.add(e);else unverified++;
                    }catch(IOException|SecurityException ex){unverified++;}
                }
            }
            // Process originals before the linear file, even when both are selected.
            if(g.linear!=null)g.add(g.linear);
            if(!g.items.isEmpty())folders.add(g);
        }
        synchronized Result clean(int mask)throws IOException{
            if(!beginClean())throw new IOException("正在写入文件，请稍后重试");
            try{return cleanLocked(mask,null);}
            finally{endClean();}
        }
        // The caller holds the same lease across RAW, reports and selected published media.
        synchronized Result cleanLocked(int mask,Set<String> ids)throws IOException{
            if(used||mask<=0||(mask&~RAW_KINDS)!=0)throw new IOException("请重新选择清理范围");
            used=true;
            checkRoot(root);
            if(!sameDirectory(root,key))throw new IOException("存储目录已更换，请重新扫描");
            Result result=new Result();
            for(Group g:folders){
                if(ids!=null&&!ids.contains(g.id))continue;
                for(Entry e:g.items){
                    if((e.kind&mask)==0)continue;
                    try{
                        if(!sameDirectory(root,key)||!sameDirectory(g.dir,g.key)||
                            !e.unchanged(g.id)||(e.kind==SOURCES&&!g.linear.unchanged(g.id))){
                            result.skipped++;
                            continue;
                        }
                        Files.delete(e.file);
                        result.bytes+=e.stamp.size();
                        result.deleted++;
                    }catch(IOException|SecurityException ex){result.skipped++;}
                }
            }
            return result;
        }
    }
    static Plan scan(Path root)throws IOException{
        root=root.toAbsolutePath().normalize();
        checkRoot(root);
        Plan plan=new Plan(root);
        try(DirectoryStream<Path> dirs=Files.newDirectoryStream(root)){
            for(Path dir:dirs){
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                try{plan.inspect(dir);}
                catch(InterruptedIOException e){throw e;}
                catch(IOException|SecurityException|DirectoryIteratorException e){plan.unverified++;}
            }
        }
        return plan;
    }
    private RawHistory(){}
}
