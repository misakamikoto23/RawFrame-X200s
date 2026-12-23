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
import android.provider.MediaStore;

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

    static Uri find(FusionJob job) throws IOException {
        ContentResolver resolver = job.app.getContentResolver();
        String previous = pendingRows(job).getString(job.id, null);
        if (previous != null) {
            Uri recovered = recover(job, previous);
            if (recovered != null) return recovered;
        }
        try (Cursor c = resolver.query(PHOTOS, new String[]{_ID}, SCOPE + " AND " + IS_PENDING + "=0",
                args(job), null)) {
            if (c == null) throw new IOException("无法核对已发布照片");
            return c.moveToFirst() ? ContentUris.withAppendedId(PHOTOS, c.getLong(0)) : null;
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
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null) throw new IOException("无法读取相册照片");
                BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth != width || bounds.outHeight != height) throw new IOException("JPEG 尺寸不符");
            try (InputStream in = resolver.openInputStream(uri)) {
                if (in == null || new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) != job.orientation)
                    throw new IOException("JPEG 方向不符");
            }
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
