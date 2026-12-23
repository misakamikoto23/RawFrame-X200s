package lab.x200s.raw;

import java.io.*;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;
import static lab.x200s.raw.RawHistory.*;
import static lab.x200s.raw.MediaNames.*;

/** One immutable scan for the history page. Only exact capture IDs join across stores. */
final class HistoryLibrary {
    static final int REPORT=16,PRIVATE=RAW_KINDS|REPORT,PUBLIC=JPEG|LOG|LOOK|DOWNLOAD|VIDEO,ALL=PRIVATE|PUBLIC;
    static final int[] KINDS={SOURCES,UNFINISHED,LINEAR,CINEMA,PORTABLE,REPORT,JPEG,LOG,LOOK,DOWNLOAD,VIDEO};
    static final String[] LABELS={"连拍原片","未完成或无合成 DNG 的原片","合成 DNG","CinemaDNG 序列","拍摄和测试记录",
                                  "相册 JPEG","Log 原片 MP4","LUT 导出 MP4","下载的 DNG","普通录像 MP4","通用 RAW 原片"};
    static final int PHOTOS=1,CLIPS=2,REELS=3,COPIES=4,RECORDS=5;
    private static final Pattern STAMP=Pattern.compile("([0-9]{8}_[0-9]{6}_[0-9]{3})");
    private static final DateTimeFormatter LOCAL=DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss_SSS",Locale.US);
    static String label(int kind){return LABELS[Integer.numberOfTrailingZeros(kind)];}
    static String size(long bytes){
        if(bytes<1024)return bytes+" B";
        if(bytes<1048576)return String.format(Locale.US,"%.1f KiB",bytes/1024.);
        if(bytes<1073741824)return String.format(Locale.US,"%.1f MiB",bytes/1048576.);
        return String.format(Locale.US,"%.2f GiB",bytes/1073741824.);
    }
    interface Remove {boolean run()throws IOException;}
    static final class Copy {
        final String group,name,mime,uri;
        final int kind;
        final long bytes;
        final Remove action;
        Copy(String group,int kind,String name,String mime,String uri,long bytes,Remove action){
            this.group=group;this.kind=kind;this.name=name;this.mime=mime;this.uri=uri;
            this.bytes=bytes;this.action=action;
        }
    }
    static class Stats {
        final int[] counts=new int[LABELS.length];
        final long[] sizes=new long[LABELS.length];
        int count,kinds;
        long bytes;
        void add(int kind,int n,long size){
            int i=Integer.numberOfTrailingZeros(kind);
            counts[i]+=n;sizes[i]+=size;count+=n;bytes+=size;kinds|=kind;
        }
        int count(int kind){return counts[Integer.numberOfTrailingZeros(kind)];}
        long bytes(int kind){return sizes[Integer.numberOfTrailingZeros(kind)];}
    }
    static final class Group extends Stats {
        final String id;
        final List<ReportHistory.Item> records=new ArrayList<>();
        final List<Copy> copies=new ArrayList<>();
        Path originalFolder,linear;
        int portableDng;
        long time;
        Group(String id,long fallback){
            this.id=id;time=fallback;
            Matcher m=STAMP.matcher(id);
            if(m.find())try{time=LocalDateTime.parse(m.group(1),LOCAL).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();}
            catch(java.time.DateTimeException ignored){}
        }
        boolean matches(int filter){
            switch(filter){
                case PHOTOS:return id.startsWith("SHIFT_")||id.startsWith("PORT_");
                case CLIPS:return id.startsWith("RFLOG_")||id.startsWith("RFVIDEO_");
                case REELS:return id.startsWith("RF_");
                case COPIES:return (kinds&(LOOK|DOWNLOAD))!=0;
                case RECORDS:return (kinds&REPORT)!=0;
                default:return true;
            }
        }
        String title(){
            if(id.startsWith("PORT_"))return count(LINEAR)+count(DOWNLOAD)>0?"通用 · 合成照片":
                    count(PORTABLE)>0?"通用 RAW":"通用照片";
            if(id.startsWith("RFVIDEO_")){
                if(id.endsWith("_HLG10"))return "HDR · HLG10";
                String[] parts=id.split("_");
                return parts.length<5?"普通录像":"通用 · "+parts[4].replace("SLOG","S-Log")
                    .replace("RFLOG","RF-Log").replace("LOGC3","LogC3").replace("VLOG","V-Log");
            }
            String lens=id.contains("_3x")?"3×":id.contains("_1x")?"1×":"";
            if(id.startsWith("SHIFT_")){
                String n=id.endsWith("_32")?"32":id.endsWith("_64")?"64":"16";
                return lens+(id.endsWith("_HDR48")?"   HDR 超分 · 48 张":"   摇摇乐 · "+n+" 张");
            }
            if(id.startsWith("RFLOOK_"))return "LUT 导出  ·  "+id.substring(27).replace('_',' ');
            if(id.startsWith("RFLOG_")){
                String[] parts=id.split("_");
                String profile=parts.length>=5?parts[4].replace("SLOG","S-Log").replace("RFLOG","RF-Log")
                        .replace("LOGC3","LogC3").replace("VLOG","V-Log"):"Log";
                return (lens.isEmpty()?"":lens+"   ")+profile+(id.endsWith("_18p")?" · 18 fps":"");
            }
            if(id.startsWith("RF_"))return "CinemaDNG 录像";
            if(id.startsWith("BENCH_"))return "写盘测速";
            if(id.startsWith("RFTEST_"))return "长录测试";
            return "导出与界面测试";
        }
        String badge(){
            if(kinds==REPORT)return "记录";
            if(matches(PHOTOS))return (kinds&RAW_KINDS)==0?"JPEG":"RAW";
            if(matches(REELS))return "DNG";
            if(matches(CLIPS))return count(VIDEO)>0?"MP4":"Log";
            return "LUT";
        }
        String contents(){
            List<String> parts=new ArrayList<>();
            int raw=count(SOURCES)+count(UNFINISHED);
            if(raw>0)parts.add(id.startsWith("PORT_")?raw+" 个未完成文件":raw+" 张原片");
            if(portableDng>0)parts.add(portableDng+" 张 DNG");
            if(count(PORTABLE)>portableDng)parts.add((count(PORTABLE)-portableDng)+" 张 RAW");
            if(count(LINEAR)>0)parts.add("合成 DNG");
            if(count(CINEMA)>0)parts.add(count(CINEMA)+" 帧");
            if(count(JPEG)>0)parts.add("JPEG");
            if(count(LOG)>0||count(LOOK)>0||count(VIDEO)>0)parts.add("MP4");
            if(count(DOWNLOAD)>0)parts.add("下载副本");
            if(count(REPORT)>0)parts.add(parts.isEmpty()?"仅记录":"记录");
            return String.join(" · ",parts);
        }
    }
    final Map<String,Group> groups=new LinkedHashMap<>();
    final RawHistory.Plan raw;
    int skipped;
    private boolean used;
    HistoryLibrary(RawHistory.Plan raw,ReportHistory records){
        this.raw=raw;skipped=raw.unverified+records.skipped;
        raw.visit((id,kind,file,bytes,time)->{
            Group g=group(id,time);
            g.add(kind,1,bytes);g.originalFolder=file.getParent();
            if(kind==PORTABLE&&file.getFileName().toString().endsWith(".dng"))g.portableDng++;
            if(kind==LINEAR)g.linear=file;
        });
        for(ReportHistory.Item r:records.items){
            Group g=group(r.group,r.when);g.records.add(r);g.add(REPORT,1,r.bytes);
        }
    }
    private Group group(String id,long when){
        return groups.computeIfAbsent(id,s->new Group(s,when));
    }
    void addCopy(Copy copy,long when){
        Group g=group(copy.group,when);
        g.add(copy.kind,1,copy.bytes);g.copies.add(copy);
    }
    List<Group> list(int filter,boolean bySize){
        List<Group> out=new ArrayList<>();
        for(Group g:groups.values())if(g.matches(filter))out.add(g);
        Comparator<Group> order=Comparator.comparingLong(g->g.time);
        if(bySize)order=Comparator.<Group>comparingLong(g->g.bytes).thenComparing(order);
        out.sort(order.reversed().thenComparing(g->g.id));
        return out;
    }
    static final class Selection extends Stats {
        final Set<String> ids=new LinkedHashSet<>();
        final List<Copy> copies=new ArrayList<>();
        final List<ReportHistory.Item> records=new ArrayList<>();
        final Set<String> removed=new HashSet<>();
        private final HistoryLibrary owner;
        private Selection(HistoryLibrary owner){this.owner=owner;}
    }
    // Public files can only enter the deletion plan one URI at a time.
    Selection select(Set<String> ids,int privateKinds,Set<String> uris){
        Selection s=new Selection(this);
        for(String id:ids){
            Group g=groups.get(id);if(g==null)continue;
            int before=s.count;
            for(int k:KINDS)if((k&privateKinds&PRIVATE&g.kinds)!=0){
                s.add(k,g.count(k),g.bytes(k));
                if(k==REPORT)s.records.addAll(g.records);
            }
            for(Copy c:g.copies)if(uris.contains(c.uri)){
                s.copies.add(c);s.add(c.kind,1,c.bytes);
            }
            if(s.count>before)s.ids.add(id);
        }
        return s;
    }
    private static boolean remove(Remove action,long bytes,Result result){
        try{
            if(action.run()){result.deleted++;result.bytes+=bytes;return true;}
        }catch(IOException|RuntimeException ignored){}
        result.skipped++;return false;
    }
    synchronized Result clean(Selection s)throws IOException{
        if(s.owner!=this||s.count==0||used)throw new IOException("请重新选择要清理的文件");
        if(!beginClean())throw new IOException("请等待写入完成");
        try{
            used=true;
            Result result=(s.kinds&RAW_KINDS)==0?new Result():raw.cleanLocked(s.kinds&RAW_KINDS,s.ids);
            for(ReportHistory.Item r:s.records)remove(r::remove,r.bytes,result);
            for(Copy c:s.copies)if(remove(c.action,c.bytes,result))s.removed.add(c.uri);
            return result;
        }finally{endClean();}
    }
}
