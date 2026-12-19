package mv.stillroom.gallery;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class DisplayStorage {
    static final class Root {
        final File dir;
        final String label;
        final String driveKey;

        Root(File dir, String label, String driveKey) {
            this.dir = dir;
            this.label = label;
            this.driveKey = driveKey;
        }
    }

    static final class FolderOption {
        final File dir;
        final String name;
        final String subtitle;
        final String driveKey;
        final int photos;
        final int videos;

        FolderOption(File dir, String name, String subtitle, String driveKey, int photos, int videos) {
            this.dir = dir;
            this.name = name;
            this.subtitle = subtitle;
            this.driveKey = driveKey;
            this.photos = photos;
            this.videos = videos;
        }
    }

    private final Context context;
    private final StorageManager manager;

    DisplayStorage(Context context) {
        this.context = context;
        manager = context.getSystemService(StorageManager.class);
    }

    List<StorageVolume> mountedDrives() {
        List<StorageVolume> result = new ArrayList<>();
        if (manager == null) return result;
        for (StorageVolume volume : manager.getStorageVolumes()) {
            String state = volume.getState();
            if (volume.isRemovable() && (Environment.MEDIA_MOUNTED.equals(state)
                    || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state))) result.add(volume);
        }
        return result;
    }

    String key(StorageVolume volume) {
        String uuid = volume.getUuid();
        if (uuid != null) return uuid.toLowerCase(Locale.ROOT);
        return volume.isPrimary() ? "primary" : volume.getDescription(context);
    }

    StorageVolume find(String key) {
        if (key == null) return null;
        for (StorageVolume volume : mountedDrives()) {
            if (key.equalsIgnoreCase(key(volume))) return volume;
        }
        return null;
    }

    List<DisplaySource.Clip> indexedClips(StorageVolume drive, boolean photos, boolean videos) {
        String volume = null;
        if (Build.VERSION.SDK_INT >= 30) volume = drive.getMediaStoreVolumeName();
        else if (Build.VERSION.SDK_INT == 29) volume = key(drive);
        boolean specific = Build.VERSION.SDK_INT >= 29 && volume != null
                && MediaStore.getExternalVolumeNames(context).contains(volume);
        List<MediaLibrary.Item> items = new MediaLibrary(context).query(photos, videos,
                specific ? volume : "external");
        List<DisplaySource.Clip> clips = new ArrayList<>();
        for (MediaLibrary.Item item : items) {
            if (!specific && !belongsTo(item, drive)) continue;
            clips.add(new DisplaySource.Clip(item.uri, item.name, item.video, item.added * 1000));
        }
        return clips;
    }

    private boolean belongsTo(MediaLibrary.Item item, StorageVolume drive) {
        if (item.path == null || manager == null) return false;
        StorageVolume volume = manager.getStorageVolume(new File(item.path));
        return volume != null && key(volume).equalsIgnoreCase(key(drive));
    }

    List<Root> storageRoots() {
        List<Root> roots = new ArrayList<>();
        for (StorageVolume drive : mountedDrives()) {
            File dir = volumeDirectory(drive);
            if (dir != null && dir.isDirectory()) {
                roots.add(new Root(dir, drive.getDescription(context), key(drive)));
            }
        }
        File internal = Environment.getExternalStorageDirectory();
        if (internal != null && internal.isDirectory()) {
            roots.add(new Root(internal, "Internal storage", null));
        }
        return roots;
    }

    private File volumeDirectory(StorageVolume drive) {
        if (Build.VERSION.SDK_INT >= 30) return drive.getDirectory();
        String uuid = drive.getUuid();
        return uuid == null ? null : new File("/storage/" + uuid);
    }

    List<FolderOption> mediaFolders(boolean photos, boolean videos) {
        List<Root> roots = storageRoots();
        Map<String, FolderAcc> found = new LinkedHashMap<>();
        List<String> volumes = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            volumes.addAll(MediaStore.getExternalVolumeNames(context));
        } else {
            volumes.add("external");
        }
        MediaLibrary library = new MediaLibrary(context);
        for (String volume : volumes) {
            for (MediaLibrary.Item item : library.query(photos, videos, volume)) {
                if (item.path == null) continue;
                File parent = new File(item.path).getParentFile();
                if (parent == null || isIgnoredPath(parent.getAbsolutePath())) continue;
                String canonical = canonical(parent);
                FolderAcc acc = found.get(canonical);
                if (acc == null) {
                    acc = new FolderAcc(parent);
                    found.put(canonical, acc);
                }
                if (item.video) acc.videos++;
                else acc.photos++;
            }
        }
        for (Root root : roots) {
            if (root.driveKey != null) scanShallowFolders(root.dir, 0, found);
        }
        List<FolderOption> options = new ArrayList<>();
        for (FolderAcc acc : found.values()) {
            Root owner = matchRoot(acc.dir, roots);
            String label = owner != null ? owner.label : "Storage";
            String dKey = owner != null ? owner.driveKey : null;
            String name = acc.dir.getName();
            if (name.isEmpty() || (owner != null && canonical(owner.dir).equals(canonical(acc.dir)))) {
                name = label;
            }
            String sub = label + " · " + formatCounts(acc.photos, acc.videos);
            options.add(new FolderOption(acc.dir, name, sub, dKey, acc.photos, acc.videos));
        }
        options.sort(Comparator.comparing((FolderOption o) -> o.driveKey == null ? 1 : 0)
                .thenComparing(o -> o.name, String.CASE_INSENSITIVE_ORDER));
        return options;
    }

    private void scanShallowFolders(File dir, int depth, Map<String, FolderAcc> found) {
        if (dir == null || !dir.isDirectory() || depth > 2) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        int photos = 0;
        int videos = 0;
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(".")) continue;
            if (child.isDirectory()) {
                if (!"Android".equals(name)) scanShallowFolders(child, depth + 1, found);
            } else if (child.isFile()) {
                String mime = DisplaySource.mediaMime(name);
                if (mime != null) {
                    if (mime.startsWith("video/")) videos++;
                    else photos++;
                }
            }
        }
        if (photos + videos > 0) {
            String canonical = canonical(dir);
            FolderAcc existing = found.get(canonical);
            if (existing == null || (existing.photos + existing.videos) < (photos + videos)) {
                FolderAcc acc = new FolderAcc(dir);
                acc.photos = photos;
                acc.videos = videos;
                found.put(canonical, acc);
            }
        }
    }

    List<DisplaySource.Clip> indexedFolderClips(File dir, boolean photos, boolean videos) {
        List<DisplaySource.Clip> clips = new ArrayList<>();
        if (dir == null) return clips;
        String prefix = dir.getAbsolutePath();
        if (!prefix.endsWith(File.separator)) prefix += File.separator;
        List<String> volumes = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 29) {
            volumes.addAll(MediaStore.getExternalVolumeNames(context));
        } else {
            volumes.add("external");
        }
        MediaLibrary library = new MediaLibrary(context);
        for (String volume : volumes) {
            for (MediaLibrary.Item item : library.query(photos, videos, volume)) {
                if (item.path != null && item.path.startsWith(prefix)) {
                    clips.add(new DisplaySource.Clip(item.uri, item.name, item.video, item.added * 1000));
                }
            }
        }
        return clips;
    }

    private Root matchRoot(File dir, List<Root> roots) {
        String path = canonical(dir);
        for (Root root : roots) {
            String rootPath = canonical(root.dir);
            if (path.equals(rootPath) || path.startsWith(rootPath + File.separator)) return root;
        }
        return null;
    }

    private static boolean isIgnoredPath(String path) {
        return path.contains("/.") || path.contains("/Android/");
    }

    private static String canonical(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException error) {
            return file.getAbsolutePath();
        }
    }

    private static String formatCounts(int photos, int videos) {
        return photos + (photos == 1 ? " photo" : " photos") + " · " + videos + (videos == 1 ? " video" : " videos");
    }

    private static final class FolderAcc {
        final File dir;
        int photos;
        int videos;

        FolderAcc(File dir) {
            this.dir = dir;
        }
    }
}
