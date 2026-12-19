package mv.stillroom.gallery;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class DisplaySource {
    static final class Clip {
        final Uri uri;
        final String name;
        final boolean video;
        final long modified;

        Clip(Uri uri, String name, boolean video, long modified) {
            this.uri = uri;
            this.name = name;
            this.video = video;
            this.modified = modified;
        }
    }

    private DisplaySource() {}

    static List<Clip> readFolder(ContentResolver resolver, Uri tree) throws IOException {
        String[] columns = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
        };
        List<Clip> clips = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        ArrayDeque<String> folders = new ArrayDeque<>();
        folders.add(DocumentsContract.getTreeDocumentId(tree));
        while (!folders.isEmpty() && !Thread.currentThread().isInterrupted()) {
            String id = folders.removeFirst();
            if (!visited.add(id)) continue;
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
            try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
                if (cursor == null) throw new IOException("Folder unavailable");
                while (cursor.moveToNext()) {
                    if (Thread.currentThread().isInterrupted()) return clips;
                    String childId = cursor.getString(0);
                    String name = cursor.getString(1);
                    String mime = cursor.getString(2);
                    if (childId == null) continue;
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                        folders.addLast(childId);
                        continue;
                    }
                    if (name == null) name = childId;
                    if (mime == null || "application/octet-stream".equals(mime)) {
                        int dot = name.lastIndexOf('.');
                        if (dot >= 0) mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                                name.substring(dot + 1).toLowerCase(Locale.ROOT));
                    }
                    if (mime == null || (!mime.startsWith("image/") && !mime.startsWith("video/"))) continue;
                    Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId);
                    clips.add(new Clip(uri, name, mime.startsWith("video/"), cursor.getLong(3)));
                }
            }
        }
        return clips;
    }

    static String folderName(ContentResolver resolver, Uri tree) {
        Uri document = DocumentsContract.buildDocumentUriUsingTree(tree,
                DocumentsContract.getTreeDocumentId(tree));
        try (Cursor cursor = resolver.query(document,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // Some providers support listing a tree without returning its display name.
        }
        return "Selected folder";
    }

    static String mediaMime(String name) {
        if (name == null) return null;
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return null;
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mime != null && (mime.startsWith("image/") || mime.startsWith("video/"))) return mime;
        switch (ext) {
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "webp":
                return "image/webp";
            case "gif":
                return "image/gif";
            case "bmp":
                return "image/bmp";
            case "heic":
            case "heif":
                return "image/" + ext;
            case "mp4":
            case "m4v":
                return "video/mp4";
            case "mkv":
                return "video/x-matroska";
            case "webm":
                return "video/webm";
            case "mov":
                return "video/quicktime";
            case "avi":
                return "video/x-msvideo";
            case "3gp":
                return "video/3gpp";
            case "ts":
                return "video/mp2t";
            default:
                return null;
        }
    }

    static List<Clip> readDirectory(File root) {
        List<Clip> clips = new ArrayList<>();
        if (root == null || !root.isDirectory()) return clips;
        Set<String> visited = new HashSet<>();
        ArrayDeque<File> folders = new ArrayDeque<>();
        folders.add(root);
        while (!folders.isEmpty() && !Thread.currentThread().isInterrupted()) {
            File dir = folders.removeFirst();
            String key;
            try {
                key = dir.getCanonicalPath();
            } catch (IOException error) {
                key = dir.getAbsolutePath();
            }
            if (!visited.add(key)) continue;
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (Thread.currentThread().isInterrupted()) return clips;
                String name = child.getName();
                if (name.startsWith(".")) continue;
                if (child.isDirectory()) {
                    folders.addLast(child);
                } else if (child.isFile()) {
                    String mime = mediaMime(name);
                    if (mime == null) continue;
                    clips.add(new Clip(Uri.fromFile(child), name, mime.startsWith("video/"), child.lastModified()));
                }
            }
        }
        return clips;
    }

    static int[] countDirectoryMedia(File root) {
        int photos = 0;
        int videos = 0;
        for (Clip clip : readDirectory(root)) {
            if (clip.video) videos++;
            else photos++;
        }
        return new int[]{photos, videos};
    }
}
