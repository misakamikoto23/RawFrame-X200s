package lab.x200s.raw;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import static android.provider.MediaStore.MediaColumns.*;

/** Publish one JPEG per committed Linear DNG, even after a process dies at the publish boundary. */
final class FusionGallery {
    private static final Uri PHOTOS = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final String OWNED = OWNER_PACKAGE_NAME + "=? AND " + RELATIVE_PATH + "=? AND " +
            MIME_TYPE + "='image/jpeg' AND " + IS_TRASHED + "=0";
    private static final String SCOPE = OWNED + " AND " + DISPLAY_NAME + "=?";

    private static String[] args(FusionJob job) {
        return new String[]{job.app.getPackageName(), MediaNames.PHOTOS, job.id + ".jpg"};
    }

    private static SharedPreferences pendingRows(FusionJob job) {
        return job.app.getSharedPreferences("fusionPending", Context.MODE_PRIVATE);
    }

    static void forget(FusionJob job) {
        pendingRows(job).edit().remove(job.id).apply();
    }

    static Uri find(FusionJob job, int width, int height) throws IOException {
        ContentResolver resolver = job.app.getContentResolver();
        String previous = pendingRows(job).getString(job.id, null);
        if (previous != null) {
            Uri recovered = recover(job, previous);
            if (recovered != null) {
                verify(resolver, recovered, width, height, job.orientation);
                return recovered;
            }
        }
        Bundle query = new Bundle();
        query.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, SCOPE);
        query.putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args(job));
        Uri existing = null;
        try (Cursor c = resolver.query(PHOTOS, new String[]{_ID, IS_PENDING, DATE_TAKEN, SIZE}, query, null)) {
            if (c == null) throw new IOException("无法核对已发布照片");
            while (c.moveToNext()) {
                Uri uri = ContentUris.withAppendedId(PHOTOS, c.getLong(0));
                if (c.getInt(1) == 1) discardUnlinked(job, uri, c.getLong(2), c.getLong(3));
                else if (existing == null) existing = uri;
                else throw new IOException("相册有多份同名照片，未重复发布");
            }
        }
        if (existing != null) verify(resolver, existing, width, height, job.orientation);
        return existing;
    }

    // Death after insert() but before the private URI commit can leave an empty row.
    // Never discard a published image or a partially written JPEG without its private pointer.
    private static void discardUnlinked(FusionJob job, Uri uri, long taken, long size) throws IOException {
        String message = "同名待发布照片无法核对，未覆盖";
        if (taken <= 0 || taken != job.wall || size != 0) throw new IOException(message);
        ContentResolver resolver = job.app.getContentResolver();
        String filter = SCOPE + " AND " + IS_PENDING + "=1 AND " + DATE_TAKEN + "=? AND (" +
                SIZE + " IS NULL OR " + SIZE + "=0)";
        String[] values = {job.app.getPackageName(), MediaNames.PHOTOS, job.id + ".jpg", Long.toString(job.wall)};
        try {
            // MediaStore's cached size can be null even when a writer has created the file.
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null || in.read() != -1) throw new IOException(message);
            } catch (FileNotFoundException notCreated) {
                // An interrupted insert may have a database row but no backing file yet.
            }
            if (resolver.delete(uri, filter, values) != 1) throw new IOException(message);
        } catch (SecurityException changed) {
            throw new IOException(message, changed);
        }
    }

    private static void verify(ContentResolver resolver, Uri uri, int width, int height, int orientation)
            throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw new IOException("无法读取相册照片");
            BitmapFactory.decodeStream(in, null, bounds);
        }
        if (bounds.outWidth != width || bounds.outHeight != height || !"image/jpeg".equals(bounds.outMimeType))
            throw new IOException("相册照片格式或尺寸不符");
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null || new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) != orientation)
                throw new IOException("JPEG 方向不符");
        }
    }

    static Uri publish(FusionJob job, byte[] nv21, int width, int height) throws Exception {
        ContentResolver resolver = job.app.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(DISPLAY_NAME, job.id + ".jpg");
        values.put(MIME_TYPE, "image/jpeg");
        values.put(RELATIVE_PATH, MediaNames.PHOTOS);
        values.put(DATE_TAKEN, job.wall);
        values.put(IS_PENDING, 1);
        Uri uri = resolver.insert(PHOTOS, values);
        if (uri == null) throw new IOException("无法创建相册照片");
        String pending = OWNED + " AND " + IS_PENDING + "=1";
        String[] args = {job.app.getPackageName(), MediaNames.PHOTOS};
        boolean published = false;
        try {
            if (!pendingRows(job).edit().putString(job.id, uri.toString()).commit())
                throw new IOException("无法记录待发布照片");
            try (OutputStream out = resolver.openOutputStream(uri, "w")) {
                if (out == null) throw new IOException("无法写入相册照片");
                ShiftPlan.OrientedJpeg stream = new ShiftPlan.OrientedJpeg(out, job.orientation);
                YuvImage image = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
                if (!image.compressToJpeg(new Rect(0, 0, width, height), 96, stream))
                    throw new IOException("JPEG 编码失败");
                stream.flush();
            }
            verify(resolver, uri, width, height, job.orientation);
            job.check();
            values.clear();
            values.put(IS_PENDING, 0);
            if (resolver.update(uri, values, pending, args) != 1) throw new IOException("相册发布失败");
            published = true;
            return uri;
        } finally {
            if (!published) {
                try {
                    if (resolver.delete(uri, pending, args) == 1) forget(job);
                } catch (RuntimeException ignored) {
                    // Keep the private pending pointer for the next explicit recovery.
                }
            }
        }
    }

    // This pointer lives in private app preferences, never in a user-editable capture.json.
    private static Uri recover(FusionJob job, String pendingUri) throws IOException {
        Uri uri = Uri.parse(pendingUri);
        if (!ContentUris.withAppendedId(PHOTOS, ContentUris.parseId(uri)).equals(uri)) return null;
        String[] args = {job.app.getPackageName(), MediaNames.PHOTOS};
        ContentResolver resolver = job.app.getContentResolver();
        String name;
        try (Cursor cursor = resolver.query(uri, new String[]{IS_PENDING, DISPLAY_NAME}, OWNED, args, null)) {
            if (cursor == null) throw new IOException("待发布项状态未知");
            if (!cursor.moveToFirst()) {
                forget(job);
                return null;
            }
            name = cursor.getString(1);
            MediaNames match = MediaNames.identify(args[0], args[1], name, "image/jpeg", 0, 0);
            if (match == null || !job.id.equals(match.group)) throw new IOException("待发布项已变更，未覆盖");
            if (cursor.getInt(0) == 0) return uri;
        }
        if (resolver.delete(uri, SCOPE + " AND " + IS_PENDING + "=1", new String[]{args[0], args[1], name}) != 1)
            throw new IOException("待发布项已变更，请刷新");
        forget(job);
        return null;
    }

    private FusionGallery() {}
}
