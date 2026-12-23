package lab.x200s.raw;

import android.app.Activity;
import android.content.*;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.Toast;
import java.io.*;

final class LinearCopy {
    private static final java.util.concurrent.atomic.AtomicBoolean copyingDng=new java.util.concurrent.atomic.AtomicBoolean();
    static void save(Activity host,File src,java.util.function.Consumer<String> finished){
        if(!src.isFile()){finished.accept("找不到合成 DNG，请检查原片目录");return;}
        if(!copyingDng.compareAndSet(false,true)){finished.accept("正在复制上一份 DNG");return;}
        if(!RawHistory.beginWrite()){copyingDng.set(false);finished.accept("请等待清理完成");return;}
        Toast.makeText(host,"正在另存合成 DNG 到下载目录…",Toast.LENGTH_SHORT).show();
        ContentResolver resolver=host.getApplicationContext().getContentResolver();
        new Thread(()->{
            android.net.Uri dest=null;boolean published=false;String message;
            try{
                if(!HistoryDng.linear(src.toPath()))throw new IOException("文件已更换或无法校验");
                ContentValues v=new ContentValues();
                v.put(MediaStore.Downloads.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/RawFrame");
                v.put(MediaStore.Downloads.DISPLAY_NAME,src.getName());
                v.put(MediaStore.Downloads.MIME_TYPE,"image/x-adobe-dng");
                v.put(MediaStore.Downloads.IS_PENDING,1);
                dest=resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),v);
                if(dest==null)throw new IOException("无法新建文件");
                try(InputStream in=new FileInputStream(src);OutputStream out=resolver.openOutputStream(dest,"w")){
                    if(out==null)throw new IOException("下载目录不可写");
                    byte[] block=new byte[512*1024];long bytes=0;int n;
                    while((n=in.read(block))!=-1){out.write(block,0,n);bytes+=n;}
                    if(bytes!=src.length()||bytes==0)throw new IOException("复制不完整");
                }
                v.clear();v.put(MediaStore.Downloads.IS_PENDING,0);
                if(resolver.update(dest,v,null,null)!=1)throw new IOException("无法发布副本");
                published=true;
                message="合成 DNG 已另存至 Download / RawFrame";
            }catch(Exception e){message="另存失败，合成原件保留 · "+e.getMessage();}
            finally{
                if(!published&&dest!=null)try{resolver.delete(dest,null,null);}catch(Exception ignored){}
                RawHistory.endWrite();
                copyingDng.set(false);
            }
            final String result=message;
            host.runOnUiThread(()->{if(!host.isDestroyed()&&!host.isFinishing())finished.accept(result);});
        },"Linear DNG copy").start();
    }
}
