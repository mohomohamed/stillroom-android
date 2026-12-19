package mv.stillroom.gallery;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class DisplayStorage {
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
}
