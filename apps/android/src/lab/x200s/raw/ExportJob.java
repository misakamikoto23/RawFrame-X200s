package lab.x200s.raw;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Single foreground export. Only the new, still-pending row can be discarded. */
final class ExportJob {
    interface Observer { void update(int percent,String message); }
    static final String FOLDER="Movies/RawFrame/";
    static final Uri COLLECTION=MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final AtomicBoolean running=new AtomicBoolean();
    private final Context app;
    private final ContentResolver cr;
    private final Observer observer;
    private final SharedPreferences pending;
    private volatile boolean cancel;
    private long lastUpdate;
    private int last=-1;
    final JSONObject report=new JSONObject();
    private volatile boolean committed;
    ExportJob(Context c,Observer observer){
        app=c.getApplicationContext();cr=app.getContentResolver();this.observer=observer;
        pending=app.getSharedPreferences("pendingExport",Context.MODE_PRIVATE);
    }
    void stop(){cancel=true;}
    boolean finished(){return committed;}
    private void guard()throws IOException{
        if(cancel||Thread.currentThread().isInterrupted())throw new InterruptedIOException("导出已取消");
        if(app.getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_CRITICAL)
            throw new InterruptedIOException("系统温度过高，已停止导出");
    }
    private void tick(int frames,long pts,long duration)throws IOException{
        guard();long now=SystemClock.elapsedRealtime();
        int pct=(int)Math.min(96,Math.max(0,(pts*96L)/Math.max(1,duration)));
        if(pct!=last||now-lastUpdate>1200){
            last=pct;lastUpdate=now;
            if(app.getFilesDir().getUsableSpace()<268435456L)throw new InterruptedIOException("剩余空间不足，已停止导出");
            observer.update(pct,"正在应用 LUT  ·  "+frames+" 帧");
        }
    }
    private static boolean discard(Context app,Uri uri){
        if(uri==null||!uri.toString().startsWith(COLLECTION.toString()+"/"))return false;
        ContentResolver cr=app.getContentResolver();
        try{
            try(Cursor cursor=cr.query(uri,new String[]{"_display_name","is_pending","owner_package_name"},null,null,null)){
                if(cursor==null)return false;
                if(!cursor.moveToFirst())return true;
                if(cursor.getInt(1)==0)return true; // already published, never touch it
                String n=cursor.getString(0);
                if(n==null||!(n.startsWith("RFLOOK_")||n.startsWith("RFLUTTEST_"))||
                   !app.getPackageName().equals(cursor.getString(2)))return false;
            }
            return cr.delete(uri,null,null)>0;
        }catch(Exception ignored){return false;}
    }
    static void recover(Context app){
        if(!running.compareAndSet(false,true))return;
        try{
            SharedPreferences p=app.getSharedPreferences("pendingExport",Context.MODE_PRIVATE);
            for(String s:p.getAll().keySet())if(discard(app,Uri.parse(s)))p.edit().remove(s).commit();
        }finally{running.set(false);}
    }
    private Uri reserve(String name)throws IOException{
        ContentValues v=new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME,name);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH,FOLDER);
        v.put(MediaStore.MediaColumns.MIME_TYPE,"video/mp4");
        v.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri u=cr.insert(COLLECTION,v);
        if(u==null)throw new IOException("无法创建相册副本");
        if(!pending.edit().putBoolean(u.toString(),true).commit()){
            discard(app,u);throw new IOException("无法登记临时文件");
        }
        return u;
    }
    private void unreserve(Uri u){pending.edit().remove(u.toString()).commit();}
    private static String msg(Exception ex){return ex.getMessage()==null?ex.getClass().getSimpleName():ex.getMessage();}
    private static void validate(JSONObject r,JSONObject m)throws Exception{
        if(!r.optBoolean("valid")||!m.optBoolean("valid")||m.optInt("tracks")!=1||
           m.optInt("rotation",-1)!=r.getInt("rotation")||m.optInt("frames")!=r.getInt("frames")||
           Math.abs(r.getLong("spanUs")-m.getLong("spanUs"))>2500L)throw new IOException("导出帧数、时间轴或方向检查失败");
        int tr=m.optInt("spsTransfer",-1);
        if(m.optInt("spsProfileIdc")!=2||m.optInt("spsLumaBits")!=10||m.optInt("spsChromaBits")!=10||
           m.optInt("spsFullRange",-1)!=1||m.optInt("spsMatrix")!=1||
           m.optInt("range")!=1||m.optInt("standard")!=1||m.optInt("transfer")!=3||
           !(tr==1||tr==6||tr==14||tr==15))throw new IOException("导出不是预期的全范围 10 位 SDR 视频");
    }
    // In synthetic mode the new row stays pending throughout and is removed before returning.
    String run(Uri source,LogProfile profile,int look,int evTenths,boolean synthetic)throws Exception{
        if(look<1||look>=LookCatalog.NAMES.length)throw new IOException("请先选一种 LUT");
        if(evTenths!=LookCatalog.clampEv(evTenths))throw new IOException("曝光补偿超出范围");
        if(!running.compareAndSet(false,true))throw new IOException("另一项导出仍在处理");
        if(!RawHistory.beginWrite()){running.set(false);throw new IOException("请等待清理完成");}
        long start=SystemClock.elapsedRealtime();
        try{
            guard();
            if(!synthetic&&(!"content".equals(source.getScheme())||!"media".equals(source.getAuthority())))
                throw new IOException("请从原帧素材列表选择原片");
            String name=(synthetic?"RFLUTTEST_":"RFLOOK_")+
                new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+"_"+
                profile.name()+"_"+LookCatalog.token(look)+"_EV"+LookCatalog.evText(evTenths)+".mp4";
            report.put("name",name).put("look",look).put("profile",profile.name())
                    .put("evTenths",evTenths).put("synthetic",synthetic);
            observer.update(0,"正在准备 4K 10 位副本");
            for(int mode=0;mode<2;mode++){
                guard();
                Uri dest=reserve(name);
                boolean testing=synthetic,ok=false;
                try{
                    if(dest.equals(source))throw new IOException("媒体库返回了相同的文件");
                    JSONObject result;
                    try(ParcelFileDescriptor in=cr.openFileDescriptor(source,"r");
                        ParcelFileDescriptor out=cr.openFileDescriptor(dest,"rw")){
                        if(in==null||out==null)throw new IOException("无法打开相册文件");
                        result=ExportCodec.run(in.getFileDescriptor(),out.getFileDescriptor(),profile,look,evTenths,mode!=0,this::tick);
                    }catch(Exception ex){
                        guard();
                        if(mode==1||last>1||ex instanceof InterruptedIOException)throw ex;
                        report.put("directError",msg(ex));
                        observer.update(0,"正在切换硬件解码方式");last=-1;continue;
                    }
                    guard();
                    for(String key:new String[]{"frames","rotation","durationUs","spanUs","mode","targetFps","valid","decoder","imageLayout","colorFormat","dataSpace","yStride","uvStride","sourceLowBits","renderedLowBits","inputPrecisionVerified","ptsVerified","inputSpsMatrix"})
                        report.put(key,result.opt(key));
                    observer.update(97,"正在核对帧数、方向和 10 位码流");
                    try(ParcelFileDescriptor in=cr.openFileDescriptor(dest,"r")){
                        if(in==null)throw new IOException("无法回读新片");
                        JSONObject check=MovieCheck.verify(in.getFileDescriptor(),3840,2160);
                        report.put("file",check);
                        validate(result,check);
                    }
                    guard();
                    if(testing){
                        report.put("ramp",ExportProbe.sample(app,dest,profile,look,evTenths));
                    }else{
                        observer.update(99,"正在保存到相册");
                        ContentValues done=new ContentValues();done.put(MediaStore.MediaColumns.IS_PENDING,0);
                        if(cr.update(dest,done,null,null)!=1)throw new IOException("相册发布失败");
                        committed=true;unreserve(dest);
                    }
                    ok=true;return name;
                }finally{
                    if(!committed){
                        boolean gone=discard(app,dest);
                        if(gone)unreserve(dest);
                        report.put("removed"+mode,gone);
                        if(!gone)throw new IOException("未发布副本待清理，请重新进入应用");
                    }
                    if(ok)observer.update(100,testing?"校验完成":"已另存到相册");
                }
            }
            throw new IOException("无法导出");
        }catch(Exception ex){
            report.put("error",msg(ex));throw ex;
        }finally{
            RawHistory.endWrite();running.set(false);
            report.put("wallMs",SystemClock.elapsedRealtime()-start);
        }
    }
}
