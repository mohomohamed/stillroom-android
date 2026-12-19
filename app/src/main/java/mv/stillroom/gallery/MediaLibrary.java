package mv.stillroom.gallery;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Size;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class MediaLibrary {
    static final class Item {
        final Uri uri;
        final boolean video;
        final long id;
        final long added;
        final String name;
        final String mime;
        final String folder;
        final String album;
        final String path;

        Item(Uri uri, boolean video, long id, long added, String name, String mime,
             String folder, String album, String path) {
            this.uri = uri;
            this.video = video;
            this.id = id;
            this.added = added;
            this.name = name;
            this.mime = mime;
            this.folder = folder;
            this.album = album;
            this.path = path;
        }

        String key() {
            return uri.toString();
        }
    }

    private final ContentResolver resolver;

    MediaLibrary(Context context) {
        resolver = context.getContentResolver();
    }

    List<Item> query(boolean photos, boolean videos) {
        return query(photos, videos, "external");
    }

    List<Item> query(boolean photos, boolean videos, String volume) {
        List<Item> result = new ArrayList<>();
        if (photos) append(result, MediaStore.Images.Media.getContentUri(volume), false);
        if (videos) append(result, MediaStore.Video.Media.getContentUri(volume), true);
        result.sort(Comparator.comparingLong((Item item) -> item.added).reversed()
                .thenComparing(Comparator.comparingLong((Item item) -> item.id).reversed()));
        return result;
    }

    private void append(List<Item> result, Uri collection, boolean video) {
        String folderColumn = Build.VERSION.SDK_INT >= 29
                ? MediaStore.MediaColumns.RELATIVE_PATH : "bucket_id";
        String[] columns = {"_id", "date_added", "_display_name", "mime_type",
                folderColumn, "bucket_display_name", "_data"};
        try (Cursor cursor = resolver.query(collection, columns, null, null, null)) {
            if (cursor == null) return;
            while (cursor.moveToNext()) {
                long id = cursor.getLong(0);
                String path = cursor.getString(6);
                String folder = cursor.getString(4);
                String album = cursor.getString(5);
                if (album == null || album.isEmpty()) album = "Other media";
                if (folder == null || folder.isEmpty()) folder = album;
                String name = cursor.getString(2);
                String mime = cursor.getString(3);
                result.add(new Item(ContentUris.withAppendedId(collection, id), video, id,
                        cursor.getLong(1), name == null ? album : name,
                        mime == null ? (video ? "video/*" : "image/*") : mime, folder, album, path));
            }
        }
    }

    Bitmap thumbnail(Item item) throws IOException {
        if (Build.VERSION.SDK_INT >= 29) return resolver.loadThumbnail(item.uri, new Size(320, 320), null);
        if (item.video) {
            return MediaStore.Video.Thumbnails.getThumbnail(resolver, item.id,
                    MediaStore.Video.Thumbnails.MINI_KIND, null);
        }
        return MediaStore.Images.Thumbnails.getThumbnail(resolver, item.id,
                MediaStore.Images.Thumbnails.MINI_KIND, null);
    }

    Bitmap photo(Item item, int maxSide) throws IOException {
        return photo(item.uri, maxSide);
    }

    Bitmap photo(Uri uri, int maxSide) throws IOException {
        File file = "file".equals(uri.getScheme()) && uri.getPath() != null ? new File(uri.getPath()) : null;
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.Source sourceObj = file != null
                    ? ImageDecoder.createSource(file)
                    : ImageDecoder.createSource(resolver, uri);
            return ImageDecoder.decodeBitmap(sourceObj,
                    (decoder, info, source) -> {
                        int width = info.getSize().getWidth();
                        int height = info.getSize().getHeight();
                        if (Math.max(width, height) <= maxSide) return;
                        float scale = maxSide / (float) Math.max(width, height);
                        decoder.setTargetSize(Math.max(1, Math.round(width * scale)),
                                Math.max(1, Math.round(height * scale)));
                    });
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream stream = file != null ? new FileInputStream(file) : resolver.openInputStream(uri)) {
            BitmapFactory.decodeStream(stream, null, options);
        }
        options.inSampleSize = 1;
        while (Math.max(options.outWidth, options.outHeight) / options.inSampleSize > maxSide * 2) {
            options.inSampleSize *= 2;
        }
        options.inJustDecodeBounds = false;
        try (InputStream stream = file != null ? new FileInputStream(file) : resolver.openInputStream(uri)) {
            return BitmapFactory.decodeStream(stream, null, options);
        }
    }
}
