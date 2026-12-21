package lab.x200s.raw;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;
import static android.provider.MediaStore.MediaColumns.*;

/** Public copies only. A URI comes from a scoped collection query, never from a report. */
final class PublishedHistory {
    static final int JPEG=MediaNames.JPEG, LOG=MediaNames.LOG, LOOK=MediaNames.LOOK, DOWNLOAD=MediaNames.DOWNLOAD;
    private static final String[] PROJECTION={_ID,DISPLAY_NAME,MIME_TYPE,RELATIVE_PATH,OWNER_PACKAGE_NAME,
        IS_PENDING,IS_TRASHED,SIZE,DATE_ADDED,DATE_MODIFIED,GENERATION_ADDED,GENERATION_MODIFIED};
    private static final String SCOPE=RELATIVE_PATH+"=? AND "+OWNER_PACKAGE_NAME+"=? AND "+IS_PENDING+"=0 AND "+IS_TRASHED+"=0";
    private static final String SAME=SCOPE+" AND "+_ID+"=? AND "+DISPLAY_NAME+"=? AND "+MIME_TYPE+"=? AND "+SIZE+"=? AND "+
        DATE_ADDED+"=? AND "+DATE_MODIFIED+"=? AND "+GENERATION_ADDED+"=? AND "+GENERATION_MODIFIED+"=?";
    final List<Item> items=new ArrayList<>();
    int skipped;

    static final class Item {
        final String group,name,mime;
        final int kind;
        final Uri uri;
        final long bytes,when;
        private final Uri collection;
        private final String folder;
        private final long id,added,modified,created,generation;
        private Item(Cursor row,MediaNames match,Uri collection){
            group=match.group;kind=match.kind;
            this.collection=collection;id=row.getLong(0);
            uri=ContentUris.withAppendedId(collection,id);
            name=row.getString(1);mime=row.getString(2);folder=row.getString(3);
            bytes=row.getLong(7);added=row.getLong(8);modified=row.getLong(9);
            created=row.getLong(10);generation=row.getLong(11);
            when=(added>0?added:modified)*1000L;
        }
        private boolean same(Item other){
            return other!=null&&other.uri.equals(uri)&&kind==other.kind&&name.equals(other.name)&&
                mime.equals(other.mime)&&bytes==other.bytes&&added==other.added&&modified==other.modified&&
                created==other.created&&generation==other.generation;
        }
        boolean remove(Context context)throws IOException{
            ContentResolver resolver=context.getContentResolver();
            if(created<=0||generation<created||modified<=0||bytes<=0)return false;
            // Recheck ownership and every fingerprint field on the individual row.
            // Repeat constraints in the actual delete in case the row changed after the query.
            try{
                try(Cursor c=resolver.query(uri,PROJECTION,null,null,null)){
                    if(c==null||!c.moveToFirst()||!same(read(c,folder,collection))||c.moveToNext())return false;
                }
                String[] args={folder,context.getPackageName(),Long.toString(id),name,mime,Long.toString(bytes),
                    Long.toString(added),Long.toString(modified),Long.toString(created),Long.toString(generation)};
                return resolver.delete(uri,SAME,args)==1;
            }catch(RuntimeException e){throw new IOException("无法删除该媒体文件",e);}
        }
    }
    private static Item read(Cursor row,String folder,Uri collection){
        for(int i=0;i<PROJECTION.length;i++)if(row.isNull(i))return null;
        if(row.getLong(0)<=0||row.getLong(7)<0||!folder.equals(row.getString(3)))return null;
        MediaNames match=MediaNames.identify(row.getString(4),folder,row.getString(1),row.getString(2),row.getInt(5),row.getInt(6));
        return match==null?null:new Item(row,match,collection);
    }
    private void collect(Context context,Uri collection,String folder)throws InterruptedIOException{
        String[] args={folder,context.getPackageName()};
        try(Cursor rows=context.getContentResolver().query(collection,PROJECTION,SCOPE,args,null)){
            if(rows==null){skipped++;return;}
            while(rows.moveToNext()){
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                Item item=read(rows,folder,collection);
                if(item==null)skipped++;else items.add(item);
            }
        }catch(RuntimeException e){
            // An inaccessible collection must not hide the other kinds of media.
            skipped++;
        }
    }
    static PublishedHistory scan(Context context)throws IOException{
        PublishedHistory result=new PublishedHistory();
        String primary=MediaStore.VOLUME_EXTERNAL_PRIMARY;
        result.collect(context,MediaStore.Images.Media.getContentUri(primary),MediaNames.PHOTOS);
        result.collect(context,MediaStore.Video.Media.getContentUri(primary),MediaNames.MOVIES);
        result.collect(context,MediaStore.Downloads.getContentUri(primary),MediaNames.COPIES);
        return result;
    }
}
