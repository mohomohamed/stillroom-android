package mv.stillroom.gallery;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.UiModeManager;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class DisplayActivity extends Activity {
    private static final int FOLDER = 31;
    private static final int READ_MEDIA = 32;
    private static final int BASE = 0xff121716;
    private static final int PANEL = 0xff1d2623;
    private static final int BORDER = 0xff36423d;
    private static final int TEXT = 0xfff4f7ef;
    private static final int MUTED = 0xffb1c0b7;
    private static final int ACCENT = 0xffd9efb4;
    private static final int DARK_TEXT = 0xff1c291a;
    private static final int[] DURATIONS = {3, 5, 8, 10, 15, 20, 30, 60};
    private static final String[] ORDERS = {"Filename A–Z", "Newest first", "Shuffle"};
    private static final String[] SCALING = {"Fit · show entire ad", "Fill · crop edges"};
    private static final String[] ORIENTATIONS = {"Follow screen", "Portrait", "Landscape"};

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService previewWork = Executors.newSingleThreadExecutor();
    private final List<DisplaySource.Clip> playlist = new ArrayList<>();
    private final Runnable reindex = this::reloadSource;
    private final Runnable hideControls = () -> setPlaybackControls(false);

    private final BroadcastReceiver storageReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (player != null && playingDriveKey != null && storage.find(playingDriveKey) == null) {
                resumeOnReconnect = true;
                stopPlayback("Storage disconnected");
            }
            if (player == null) queueIndex();
        }
    };

    private final ContentObserver mediaObserver = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) {
            if (player == null && (driveKey() != null || folderPath() != null)) queueIndex();
        }
    };

    private SharedPreferences preferences;
    private DisplayStorage storage;
    private FrameLayout root;
    private ScrollView setupScroll;
    private LinearLayout controls;
    private TextView currentClip;
    private DisplayPlayback player;
    private String playingDriveKey;
    private boolean active;
    private boolean loading;
    private boolean sourceError;
    private boolean playbackError;
    private boolean autoStartPending;
    private boolean resumeOnReconnect;
    private boolean pendingChooseSource;
    private int scanVersion;
    private int previewVersion;
    private int setupScrollY;
    private Future<?> indexing;
    private Future<?> previewing;
    private Uri previewUri;
    private long previewModified;
    private Bitmap previewBitmap;
    private String folderName;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("display", MODE_PRIVATE);
        storage = new DisplayStorage(this);
        autoStartPending = preferences.getBoolean("autoStart", false);
        applyOrientation();
        getWindow().setStatusBarColor(BASE);
        getWindow().setNavigationBarColor(BASE);
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
        root = new FrameLayout(this);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (player == null) {
                view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            } else {
                view.setPadding(0, 0, 0, 0);
            }
            return insets;
        });
        setContentView(root);

        IntentFilter storageEvents = new IntentFilter();
        storageEvents.addAction(Intent.ACTION_MEDIA_MOUNTED);
        storageEvents.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        storageEvents.addAction(Intent.ACTION_MEDIA_EJECT);
        storageEvents.addAction(Intent.ACTION_MEDIA_REMOVED);
        storageEvents.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        storageEvents.addAction(Intent.ACTION_MEDIA_SCANNER_FINISHED);
        storageEvents.addDataScheme("file");
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(storageReceiver, storageEvents, RECEIVER_EXPORTED);
        else registerReceiver(storageReceiver, storageEvents);
        getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
        getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
        showSetup();
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        if (player != null) {
            player.resume();
            immersive(true);
        } else {
            reloadSource();
        }
    }

    @Override protected void onPause() {
        active = false;
        handler.removeCallbacks(hideControls);
        if (player != null) player.pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        unregisterReceiver(storageReceiver);
        getContentResolver().unregisterContentObserver(mediaObserver);
        if (player != null) player.release();
        handler.removeCallbacksAndMessages(null);
        work.shutdownNow();
        previewWork.shutdownNow();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (player == null) showSetup();
        else if (controls != null) {
            FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) controls.getLayoutParams();
            layout.width = controlsWidth();
            controls.setLayoutParams(layout);
        }
    }

    @Override public void onBackPressed() {
        if (player != null) returnToSetup();
        else super.onBackPressed();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (player != null && event.getAction() == KeyEvent.ACTION_UP) {
            switch (event.getKeyCode()) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (controls.isShown()) break;
                    player.step(-1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (controls.isShown()) break;
                    player.step(1);
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                    player.step(-1);
                    return true;
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                    player.step(1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    if (!controls.isShown() || !controls.hasFocus()) {
                        setPlaybackControls(!controls.isShown());
                        return true;
                    }
                    break;
                default:
                    break;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private String driveKey() {
        return preferences.getString("drive", null);
    }

    private Uri folderUri() {
        String value = preferences.getString("folder", null);
        return value == null ? null : Uri.parse(value);
    }

    private String folderPath() {
        return preferences.getString("folderPath", null);
    }

    private String sourceDriveKey() {
        if (driveKey() != null) return driveKey();
        if (folderPath() != null) return preferences.getString("folderDrive", null);
        Uri folder = folderUri();
        if (folder == null || !"com.android.externalstorage.documents".equals(folder.getAuthority())) return null;
        String document = DocumentsContract.getTreeDocumentId(folder);
        int split = document.indexOf(':');
        if (split <= 0) return null;
        String volume = document.substring(0, split);
        return "primary".equalsIgnoreCase(volume) || "home".equalsIgnoreCase(volume) ? null : volume;
    }

    private void queueIndex() {
        handler.removeCallbacks(reindex);
        handler.postDelayed(reindex, 400);
    }

    private void chooseSource() {
        if (!hasMediaAccess()) {
            pendingChooseSource = true;
            askMediaAccess();
            return;
        }
        boolean photos = photosAllowed() || hasPartialMediaAccess();
        boolean videos = videosAllowed() || hasPartialMediaAccess();
        work.submit(() -> {
            List<DisplayStorage.Root> roots = storage.storageRoots();
            List<DisplayStorage.FolderOption> folders = storage.mediaFolders(photos, videos);
            handler.post(() -> {
                if (isDestroyed() || player != null) return;
                showFolderChooser(roots, folders);
            });
        });
    }

    private void showFolderChooser(List<DisplayStorage.Root> roots, List<DisplayStorage.FolderOption> folders) {
        LinearLayout container = column();
        container.setBackgroundColor(PANEL);
        container.setPadding(dp(16), dp(8), dp(16), dp(8));

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = column();
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        container.addView(scroll, new LinearLayout.LayoutParams(-1, dialogListHeight(0.45f, 220, 560)));

        final AlertDialog[] holder = new AlertDialog[1];
        if (!folders.isEmpty()) {
            TextView section = text("Detected media folders", 13, MUTED);
            section.setPadding(dp(4), dp(4), dp(4), dp(8));
            list.addView(section);
            for (DisplayStorage.FolderOption option : folders) {
                LinearLayout item = chooserRow(option.name, option.subtitle, option.driveKey != null, () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    useFolderPath(option.dir, option.name, option.driveKey);
                });
                list.addView(item);
            }
        }

        if (!roots.isEmpty()) {
            TextView section = text("Browse storage", 13, MUTED);
            section.setPadding(dp(4), dp(folders.isEmpty() ? 4 : 12), dp(4), dp(8));
            list.addView(section);
            for (DisplayStorage.Root rootItem : roots) {
                String sub = rootItem.driveKey != null ? "Removable drive" : "Device storage";
                LinearLayout item = chooserRow("Browse " + rootItem.label, sub, rootItem.driveKey != null, () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    browseDirectory(rootItem.dir, rootItem.dir, rootItem.label, rootItem.driveKey);
                });
                list.addView(item);
            }
        }

        if (folders.isEmpty() && roots.isEmpty()) {
            TextView empty = text("No storage locations available.", 15, MUTED);
            empty.setPadding(dp(4), dp(12), dp(4), dp(12));
            list.addView(empty);
        }

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Choose ad folder")
                .setView(container)
                .setNeutralButton("System picker…", (d, which) -> openSystemPicker())
                .setNegativeButton("Cancel", null)
                .create();
        holder[0] = dialog;
        dialog.show();
    }

    private void browseDirectory(File startDir, File rootDir, String rootLabel, String driveKey) {
        LinearLayout container = column();
        container.setBackgroundColor(PANEL);
        container.setPadding(dp(16), dp(8), dp(16), dp(8));

        TextView pathView = text(rootLabel, 14, TEXT);
        pathView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        pathView.setPadding(dp(4), dp(4), dp(4), dp(2));
        container.addView(pathView);

        TextView countView = text("Scanning…", 13, ACCENT);
        countView.setPadding(dp(4), 0, dp(4), dp(10));
        container.addView(countView);

        ScrollView scroll = new ScrollView(this);
        LinearLayout list = column();
        scroll.addView(list, new ScrollView.LayoutParams(-1, -2));
        container.addView(scroll, new LinearLayout.LayoutParams(-1, dialogListHeight(0.40f, 200, 500)));

        final File[] currentDir = {startDir};
        final AlertDialog[] holder = new AlertDialog[1];
        final Runnable[] refresh = new Runnable[1];

        refresh[0] = () -> {
            File dir = currentDir[0];
            String label = relativeLabel(dir, rootDir, rootLabel);
            pathView.setText(label);
            countView.setText("Scanning…");
            list.removeAllViews();

            if (!dir.equals(rootDir) && dir.getParentFile() != null) {
                list.addView(chooserRow("↑  Up one folder", dir.getParentFile().getName(), false, () -> {
                    currentDir[0] = dir.getParentFile();
                    refresh[0].run();
                }));
            }

            File[] children = dir.listFiles();
            List<File> subdirs = new ArrayList<>();
            if (children != null) {
                for (File child : children) {
                    if (!child.isDirectory()) continue;
                    String name = child.getName();
                    if (name.startsWith(".")) continue;
                    if (dir.equals(rootDir) && "Android".equals(name)) continue;
                    subdirs.add(child);
                }
            }
            subdirs.sort(Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
            if (subdirs.isEmpty()) {
                TextView empty = text("No subfolders here.", 14, MUTED);
                empty.setPadding(dp(4), dp(10), dp(4), dp(10));
                list.addView(empty);
            } else {
                for (File sub : subdirs) {
                    list.addView(chooserRow(sub.getName(), "Folder", false, () -> {
                        currentDir[0] = sub;
                        refresh[0].run();
                    }));
                }
            }
            scroll.scrollTo(0, 0);

            work.submit(() -> {
                int[] counts = DisplaySource.countDirectoryMedia(dir);
                if (counts[0] + counts[1] == 0) {
                    List<DisplaySource.Clip> indexed = storage.indexedFolderClips(dir,
                            photosAllowed() || hasPartialMediaAccess(),
                            videosAllowed() || hasPartialMediaAccess());
                    for (DisplaySource.Clip c : indexed) {
                        if (c.video) counts[1]++;
                        else counts[0]++;
                    }
                }
                handler.post(() -> {
                    if (isDestroyed() || holder[0] == null || !holder[0].isShowing() || !dir.equals(currentDir[0])) {
                        return;
                    }
                    int total = counts[0] + counts[1];
                    countView.setText(total == 0 ? "No photos or videos here yet"
                            : counts[0] + (counts[0] == 1 ? " photo" : " photos") + " · "
                                    + counts[1] + (counts[1] == 1 ? " video" : " videos") + " inside");
                });
            });
        };

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Browse " + rootLabel)
                .setView(container)
                .setPositiveButton("Use this folder", (d, which) -> {
                    File dir = currentDir[0];
                    String name = dir.equals(rootDir) ? rootLabel : dir.getName();
                    useFolderPath(dir, name, driveKey);
                })
                .setNeutralButton("Back", (d, which) -> chooseSource())
                .setNegativeButton("Cancel", null)
                .create();
        holder[0] = dialog;
        refresh[0].run();
        dialog.show();
    }

    private LinearLayout chooserRow(String titleText, String subtitleText, boolean accentSubtitle, Runnable action) {
        LinearLayout item = column();
        item.setFocusable(true);
        item.setClickable(true);
        item.setBackground(interactive(BASE, 12));
        item.setPadding(dp(14), dp(11), dp(14), dp(11));
        item.setMinimumHeight(dp(54));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(8);
        item.setLayoutParams(params);

        TextView title = text(titleText, 16, TEXT);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        item.addView(title);

        if (subtitleText != null && !subtitleText.isEmpty()) {
            TextView sub = text(subtitleText, 13, accentSubtitle ? ACCENT : MUTED);
            sub.setPadding(0, dp(3), 0, 0);
            item.addView(sub);
        }
        item.setOnClickListener(v -> action.run());
        return item;
    }

    private static String relativeLabel(File dir, File rootDir, String rootLabel) {
        String rootPath = rootDir.getAbsolutePath();
        String dirPath = dir.getAbsolutePath();
        if (dirPath.equals(rootPath)) return rootLabel;
        if (dirPath.startsWith(rootPath + File.separator)) {
            return rootLabel + " / " + dirPath.substring(rootPath.length() + 1).replace(File.separatorChar, ' ').replace(" ", " / ");
        }
        return dir.getName().isEmpty() ? rootLabel : dir.getName();
    }

    private void openSystemPicker() {
        List<StorageVolume> drives = storage.mountedDrives();
        if (drives.isEmpty()) {
            openFolderPicker(null);
            return;
        }
        List<String> choices = new ArrayList<>();
        for (StorageVolume drive : drives) {
            choices.add("Ad folder on " + drive.getDescription(this));
        }
        choices.add("Browse device folders");
        new AlertDialog.Builder(this).setTitle("System picker")
                .setItems(choices.toArray(new String[0]), (dialog, which) -> {
                    openFolderPicker(which < drives.size() ? drives.get(which) : null);
                })
                .setNeutralButton("Entire drive…", (dialog, which) -> chooseEntireDrive(drives))
                .setNegativeButton("Cancel", null).show();
    }

    private void chooseEntireDrive(List<StorageVolume> drives) {
        if (drives.size() == 1) {
            confirmEntireDrive(drives.get(0), false);
            return;
        }
        String[] names = new String[drives.size()];
        for (int i = 0; i < drives.size(); i++) names[i] = drives.get(i).getDescription(this);
        new AlertDialog.Builder(this).setTitle("Choose a drive")
                .setItems(names, (dialog, which) -> confirmEntireDrive(drives.get(which), false))
                .setNegativeButton("Cancel", null).show();
    }

    private void confirmEntireDrive(StorageVolume drive, boolean pickerUnavailable) {
        String name = drive.getDescription(this);
        String explanation = "Stillroom will include photos and videos Android has indexed across this drive.";
        new AlertDialog.Builder(this)
                .setTitle(pickerUnavailable ? "Folder picker unavailable" : "Use all media on " + name + "?")
                .setMessage(pickerUnavailable ? explanation + " You can review the files before playback."
                        : explanation + " Choose an ad folder if the drive contains other files.")
                .setPositiveButton("Use entire drive", (dialog, which) -> useDrive(drive))
                .setNegativeButton("Cancel", null).show();
    }

    private void openFolderPicker(StorageVolume drive) {
        Intent picker = drive != null && Build.VERSION.SDK_INT >= 29
                ? drive.createOpenDocumentTreeIntent() : new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(picker, FOLDER);
        } catch (ActivityNotFoundException error) {
            if (drive != null) {
                confirmEntireDrive(drive, true);
            } else {
                notifyUser("Folder browsing is unavailable on this device. Connect a USB drive or SD card to use indexed media.");
            }
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != FOLDER || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException error) {
            notifyUser("This folder could not grant ongoing access.");
            return;
        }
        releaseOldFolder(uri);
        preferences.edit().putString("folder", uri.toString()).remove("folderPath").remove("folderDrive")
                .remove("drive").remove("driveName").remove("folderName").remove("excluded").apply();
        playlist.clear();
        folderName = null;
        previewUri = null;
        previewBitmap = null;
        autoStartPending = false;
        resumeOnReconnect = false;
        reloadSource();
    }

    private void releaseOldFolder(Uri keep) {
        Uri old = folderUri();
        if (old == null || old.equals(keep)) return;
        try {
            getContentResolver().releasePersistableUriPermission(old, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // Providers may revoke a grant when a drive disconnects.
        }
    }

    private void useFolderPath(File dir, String displayName, String removableDriveKey) {
        if (dir == null || !dir.isDirectory()) {
            notifyUser("This folder is no longer available.");
            return;
        }
        releaseOldFolder(null);
        SharedPreferences.Editor editor = preferences.edit().remove("folder").remove("drive").remove("driveName")
                .remove("excluded").putString("folderPath", dir.getAbsolutePath()).putString("folderName", displayName);
        if (removableDriveKey != null) editor.putString("folderDrive", removableDriveKey);
        else editor.remove("folderDrive");
        editor.apply();
        playlist.clear();
        folderName = displayName;
        previewUri = null;
        previewBitmap = null;
        autoStartPending = false;
        resumeOnReconnect = false;
        reloadSource();
    }

    private void useDrive(StorageVolume drive) {
        if (storage.find(storage.key(drive)) == null) {
            notifyUser("Reconnect the drive and tap Refresh.");
            reloadSource();
            return;
        }
        releaseOldFolder(null);
        preferences.edit().remove("folder").remove("folderPath").remove("folderDrive").remove("folderName")
                .remove("excluded").putString("drive", storage.key(drive)).putString("driveName", drive.getDescription(this)).apply();
        playlist.clear();
        folderName = null;
        previewUri = null;
        previewBitmap = null;
        autoStartPending = false;
        resumeOnReconnect = false;
        if (!hasMediaAccess()) askMediaAccess();
        reloadSource();
    }

    private boolean photosAllowed() {
        return checkSelfPermission(Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean videosAllowed() {
        return checkSelfPermission(Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_VIDEO
                : Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasPartialMediaAccess() {
        return Build.VERSION.SDK_INT >= 34
                && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasMediaAccess() {
        return photosAllowed() || videosAllowed() || hasPartialMediaAccess();
    }

    private void askMediaAccess() {
        String permission = Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
        if (!hasMediaAccess() && preferences.getBoolean("mediaAccessRequested", false)
                && !shouldShowRequestPermissionRationale(permission)
                && (Build.VERSION.SDK_INT < 33
                        || !shouldShowRequestPermissionRationale(Manifest.permission.READ_MEDIA_VIDEO))) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
            } catch (ActivityNotFoundException error) {
                notifyUser("Allow photo and video access for Stillroom in Android Settings.");
            }
            return;
        }
        preferences.edit().putBoolean("mediaAccessRequested", true).apply();
        requestPermissions(Build.VERSION.SDK_INT >= 34
                ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
                        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}
                : Build.VERSION.SDK_INT >= 33
                    ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO}
                    : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, READ_MEDIA);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] result) {
        super.onRequestPermissionsResult(requestCode, permissions, result);
        if (requestCode == READ_MEDIA) {
            if (pendingChooseSource && hasMediaAccess()) {
                pendingChooseSource = false;
                chooseSource();
                return;
            }
            pendingChooseSource = false;
            reloadSource();
        }
    }

    private void reloadSource() {
        if (player != null || isDestroyed()) return;
        Uri uri = folderUri();
        String path = folderPath();
        String key = driveKey();
        StorageVolume drive = storage.find(key);
        boolean photos = photosAllowed();
        boolean videos = videosAllowed();
        boolean partial = hasPartialMediaAccess();
        int version = ++scanVersion;
        if (indexing != null) indexing.cancel(true);
        sourceError = false;
        playbackError = false;
        if (uri == null && path == null && (drive == null || (!photos && !videos && !partial))) {
            playlist.clear();
            loading = false;
            showSetup();
            return;
        }
        if (path != null && !photos && !videos && !partial) {
            playlist.clear();
            loading = false;
            showSetup();
            return;
        }
        if (!loading) {
            loading = true;
            showSetup();
        }
        indexing = work.submit(() -> {
            List<DisplaySource.Clip> clips = new ArrayList<>();
            String name = null;
            boolean failed = false;
            try {
                if (uri != null) {
                    name = DisplaySource.folderName(getContentResolver(), uri);
                    clips = DisplaySource.readFolder(getContentResolver(), uri);
                } else if (path != null) {
                    File dir = new File(path);
                    name = preferences.getString("folderName", dir.getName().isEmpty() ? "Selected folder" : dir.getName());
                    if (!dir.isDirectory()) {
                        String sdKey = preferences.getString("folderDrive", null);
                        if (sdKey == null || storage.find(sdKey) != null) failed = true;
                    } else {
                        clips = DisplaySource.readDirectory(dir);
                        if (clips.isEmpty()) {
                            clips = storage.indexedFolderClips(dir, photos || partial, videos || partial);
                        }
                    }
                } else {
                    clips = storage.indexedClips(drive, photos || partial, videos || partial);
                }
            } catch (IOException | RuntimeException error) {
                failed = true;
            }
            List<DisplaySource.Clip> found = clips;
            boolean error = failed;
            String title = name;
            handler.post(() -> {
                if (isDestroyed() || version != scanVersion || player != null) return;
                loading = false;
                sourceError = error;
                if (title != null) preferences.edit().putString("folderName", title).apply();
                folderName = title;
                playlist.clear();
                playlist.addAll(found);
                sortPlaylist();
                if ((autoStartPending || resumeOnReconnect) && !playlist.isEmpty() && active) {
                    autoStartPending = false;
                    resumeOnReconnect = false;
                    List<DisplaySource.Clip> chosen = selectedClips(playbackOrder());
                    if (!chosen.isEmpty()) startPlayback(chosen, shuffleEnabled());
                    else showSetup();
                } else {
                    showSetup();
                }
            });
        });
    }

    private void sortPlaylist() {
        Comparator<DisplaySource.Clip> byName = Comparator.comparing(clip -> clip.name, String.CASE_INSENSITIVE_ORDER);
        if (preferences.getInt("order", 0) == 1) {
            playlist.sort(Comparator.comparingLong((DisplaySource.Clip clip) -> clip.modified).reversed().thenComparing(byName));
        } else {
            playlist.sort(byName.thenComparing(clip -> clip.uri.toString()));
        }
    }

    private boolean shuffleEnabled() {
        return preferences.getInt("order", 0) == 2;
    }

    private Set<String> excludedKeys() {
        return new HashSet<>(preferences.getStringSet("excluded", Collections.emptySet()));
    }

    private void saveExcluded(Set<String> excluded) {
        preferences.edit().putStringSet("excluded", new HashSet<>(excluded)).apply();
    }

    private List<DisplaySource.Clip> selectedClips(List<DisplaySource.Clip> source) {
        Set<String> excluded = excludedKeys();
        if (excluded.isEmpty()) return source;
        List<DisplaySource.Clip> selected = new ArrayList<>();
        for (DisplaySource.Clip clip : source) {
            if (!excluded.contains(clip.uri.toString())) selected.add(clip);
        }
        return selected;
    }

    private List<DisplaySource.Clip> playbackOrder() {
        List<DisplaySource.Clip> ordered = new ArrayList<>(playlist);
        if (shuffleEnabled()) Collections.shuffle(ordered);
        return ordered;
    }

    private void showSetup() {
        if (setupScroll != null) setupScrollY = setupScroll.getScrollY();
        View focused = getCurrentFocus();
        CharSequence target = focused == null ? null : focused.getContentDescription();
        setupScroll = new ScrollView(this);
        setupScroll.setFillViewport(true);
        setupScroll.setClipToPadding(false);
        setupScroll.setVerticalScrollBarEnabled(false);
        root.removeAllViews();
        root.setBackgroundColor(BASE);
        root.addView(setupScroll, new FrameLayout.LayoutParams(-1, -1));
        boolean tv = getSystemService(UiModeManager.class).getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
        Configuration config = getResources().getConfiguration();
        int width = config.screenWidthDp;
        int height = config.screenHeightDp;
        boolean portrait = height > width;
        boolean wide = !portrait && width >= 680;
        int gutter = tv ? 46 : (portrait && width >= 600 ? 32 : 22);
        LinearLayout page = column();
        setupScroll.addView(page, new ScrollView.LayoutParams(-1, -2));
        LinearLayout content = column();
        content.setPadding(dp(gutter), dp(tv ? 24 : 12), dp(gutter), dp(24));
        int maxBody = portrait ? (width >= 820 ? dp(780) : -1) : (width >= 1140 ? dp(1140) : -1);
        LinearLayout.LayoutParams body = new LinearLayout.LayoutParams(maxBody, -2);
        body.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(content, body);
        content.addView(header());
        LinearLayout title = column();
        title.setPadding(0, dp(tv ? 17 : 23), 0, dp(18));
        TextView heading = text("Display playlist", tv ? 42 : 36, TEXT);
        heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        heading.setLetterSpacing(-0.045f);
        title.addView(heading);
        TextView sub = text("Set up photos and videos for your screen.", tv ? 19 : 15, MUTED);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(-1, -2);
        subParams.topMargin = dp(4);
        title.addView(sub, subParams);
        content.addView(title);

        LinearLayout deck = wide ? row() : column();
        deck.setGravity(Gravity.TOP);
        content.addView(deck, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout overview = sourcePanel(wide, portrait, tv, height);
        LinearLayout configuration = playbackPanel(tv);
        if (wide) {
            deck.addView(overview, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams right = new LinearLayout.LayoutParams(0, -2, 1);
            right.leftMargin = dp(16);
            deck.addView(configuration, right);
        } else {
            deck.addView(overview, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout.LayoutParams lower = new LinearLayout.LayoutParams(-1, -2);
            lower.topMargin = dp(portrait ? 18 : 14);
            deck.addView(configuration, lower);
        }
        TextView copyright = text(getString(R.string.copyright), 12, MUTED);
        copyright.setGravity(Gravity.END);
        copyright.setPadding(0, dp(18), dp(3), 0);
        content.addView(copyright, new LinearLayout.LayoutParams(-1, -2));
        ScrollView scroll = setupScroll;
        scroll.post(() -> {
            if (setupScroll != scroll) return;
            if (!scroll.isInTouchMode()) {
                if (target != null && restoreFocus(content, target)) return;
                View primary = overview.findViewWithTag("sourcePrimary");
                if (primary != null && primary.requestFocus()) return;
            }
            scroll.scrollTo(0, setupScrollY);
        });
        root.requestApplyInsets();
    }

    private boolean restoreFocus(View view, CharSequence label) {
        if (view.isFocusable() && TextUtils.equals(label, view.getContentDescription())) {
            return view.requestFocus();
        }
        if (!(view instanceof LinearLayout)) return false;
        LinearLayout group = (LinearLayout) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            if (restoreFocus(group.getChildAt(i), label)) return true;
        }
        return false;
    }

    private View header() {
        LinearLayout header = row();
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.stillroom);
        icon.setBackground(surface(PANEL, 12, 0));
        icon.setClipToOutline(true);
        header.addView(icon, new LinearLayout.LayoutParams(dp(40), dp(40)));
        TextView name = text("Stillroom", 22, TEXT);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(0, -2, 1);
        nameParams.leftMargin = dp(10);
        header.addView(name, nameParams);
        header.addView(button("Gallery", false, () -> startActivity(new Intent(this, GalleryActivity.class))));
        return header;
    }

    private LinearLayout sourcePanel(boolean wide, boolean portrait, boolean tv, int screenHeightDp) {
        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(16), dp(16), dp(16));
        panel.setBackground(surface(PANEL, 24, BORDER));

        FrameLayout preview = new FrameLayout(this);
        preview.setBackground(surface(0xff101614, 15, BORDER));
        preview.setClipToOutline(true);
        ImageView photo = new ImageView(this);
        photo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.addView(photo, new FrameLayout.LayoutParams(-1, -1));
        ImageView monitor = new ImageView(this);
        monitor.setImageResource(R.drawable.display_monitor);
        preview.addView(monitor, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));
        List<StorageVolume> drives = storage.mountedDrives();
        List<DisplaySource.Clip> activeClips = selectedClips(playlist);
        DisplaySource.Clip previewClip = activeClips.isEmpty()
                ? (playlist.isEmpty() ? null : playlist.get(0))
                : activeClips.get(0);
        if (previewClip != null && !previewClip.video) loadPreview(previewClip, photo, monitor);
        int previewHeight = portrait
                ? Math.max(dp(240), Math.min(dp(520), Math.round(dp(screenHeightDp) * 0.30f)))
                : dp(wide ? 176 : 144);
        panel.addView(preview, new LinearLayout.LayoutParams(-1, previewHeight));

        LinearLayout info = column();
        info.setPadding(0, dp(15), 0, dp(11));
        info.addView(text(sourceName(), tv ? 24 : 20, TEXT));
        TextView description = text(sourceDescription(), tv ? 16 : 14, MUTED);
        description.setPadding(0, dp(3), 0, 0);
        info.addView(description);
        boolean limited = driveKey() != null && hasMediaAccess() && (!photosAllowed() || !videosAllowed());
        if (limited) {
            TextView accessNote = text("Android is sharing only some media with Stillroom.", tv ? 15 : 13, ACCENT);
            accessNote.setPadding(0, dp(6), 0, 0);
            info.addView(accessNote);
        }
        if (!drives.isEmpty()) {
            List<String> names = new ArrayList<>();
            for (StorageVolume drive : drives) names.add(drive.getDescription(this));
            TextView connected = text("Connected · " + TextUtils.join(", ", names), tv ? 15 : 13, ACCENT);
            connected.setPadding(0, dp(6), 0, 0);
            info.addView(connected);
        }
        panel.addView(info);

        boolean canReview = !playlist.isEmpty() && !loading;
        boolean accessNeeded = (driveKey() != null && storage.find(driveKey()) != null && !hasMediaAccess())
                || (folderPath() != null && !hasMediaAccess());
        if (canReview || accessNeeded) {
            TextView action = canReview ? button("Review & start", true, this::reviewPlaylist)
                    : button("Allow media access", true, this::askMediaAccess);
            action.setTag("sourcePrimary");
            panel.addView(action, new LinearLayout.LayoutParams(-1, -2));
        }
        LinearLayout sources = row();
        if (canReview || accessNeeded) sources.setPadding(0, dp(8), 0, 0);
        TextView choose = button("Choose ad folder", !canReview && !accessNeeded, this::chooseSource);
        if (!canReview && !accessNeeded) choose.setTag("sourcePrimary");
        sources.addView(choose, new LinearLayout.LayoutParams(0, -2, 2));
        LinearLayout.LayoutParams reload = new LinearLayout.LayoutParams(0, -2, 1);
        reload.leftMargin = dp(8);
        TextView refresh = button("Refresh", false, this::reloadSource);
        refresh.setEnabled(!loading);
        refresh.setAlpha(loading ? 0.55f : 1f);
        sources.addView(refresh, reload);
        panel.addView(sources);
        if (limited && storage.find(driveKey()) != null) {
            TextView access = button("Manage media access", false, this::askMediaAccess);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = dp(8);
            panel.addView(access, params);
        }
        return panel;
    }

    private String sourceName() {
        if (driveKey() != null) return preferences.getString("driveName", "Removable storage");
        if (folderPath() != null || folderUri() != null) {
            return folderName != null ? folderName : preferences.getString("folderName", "Selected folder");
        }
        return "No media source";
    }

    private String sourceDescription() {
        if (loading) return "Reading photos and videos…";
        String sourceDrive = sourceDriveKey();
        if (sourceDrive != null && playlist.isEmpty() && storage.find(sourceDrive) == null) {
            return "Reconnect the selected drive, then tap Refresh.";
        }
        if ((driveKey() != null || folderPath() != null) && !hasMediaAccess()) {
            return "Stillroom needs access to the photos and videos on this device.";
        }
        if (sourceError) return "Stillroom couldn’t read this source. Tap Refresh or choose the ad folder again.";
        if (folderUri() == null && folderPath() == null && driveKey() == null) {
            return "Choose a folder on this device, a USB drive or an SD card.";
        }
        if (playlist.isEmpty()) return driveKey() == null
                ? "No photos or videos found. Add files to the folder, then tap Refresh."
                : "No indexed photos or videos found. Tap Refresh or choose an ad folder to read it directly.";
        if (playbackError) return "None of these files could play. Check your files, then tap Refresh.";
        return mediaCount();
    }

    private String mediaCount() {
        int videos = 0;
        for (DisplaySource.Clip clip : playlist) if (clip.video) videos++;
        int photos = playlist.size() - videos;
        String base = photos + (photos == 1 ? " photo" : " photos") + " · " + videos + (videos == 1 ? " video" : " videos");
        int selected = selectedClips(playlist).size();
        return selected < playlist.size() ? base + " · " + selected + " selected" : base;
    }

    private void loadPreview(DisplaySource.Clip clip, ImageView view, View placeholder) {
        if (clip.uri.equals(previewUri) && clip.modified == previewModified && previewBitmap != null) {
            view.setImageBitmap(previewBitmap);
            placeholder.setVisibility(View.GONE);
            return;
        }
        if (previewing != null) previewing.cancel(true);
        int version = ++previewVersion;
        previewing = previewWork.submit(() -> {
            Bitmap bitmap;
            try {
                bitmap = new MediaLibrary(this).photo(clip.uri, 960);
            } catch (IOException | RuntimeException error) {
                return;
            }
            if (bitmap == null) return;
            handler.post(() -> {
                if (isDestroyed() || player != null || version != previewVersion || !view.isAttachedToWindow()) return;
                previewUri = clip.uri;
                previewModified = clip.modified;
                previewBitmap = bitmap;
                view.setImageBitmap(bitmap);
                placeholder.setVisibility(View.GONE);
            });
        });
    }

    private LinearLayout playbackPanel(boolean tv) {
        LinearLayout panel = column();
        panel.setPadding(dp(16), dp(13), dp(16), dp(10));
        panel.setBackground(surface(PANEL, 24, BORDER));
        TextView title = text("Playback", tv ? 24 : 20, TEXT);
        title.setPadding(dp(6), dp(3), 0, dp(7));
        panel.addView(title);
        String[] duration = new String[DURATIONS.length];
        int durationChoice = 2;
        for (int i = 0; i < DURATIONS.length; i++) {
            duration[i] = DURATIONS[i] + " seconds";
            if (DURATIONS[i] == preferences.getInt("seconds", 8)) durationChoice = i;
        }
        final int choice = durationChoice;
        setting(panel, "Photo duration", duration[choice], () ->
                choose("Photo duration", duration, choice, value -> preferences.edit().putInt("seconds", DURATIONS[value]).apply()));
        addPreference(panel, "Playback order", "order", ORDERS);
        addPreference(panel, "Screen fit", "fit", SCALING);
        addPreference(panel, "Orientation", "orientation", ORIENTATIONS);
        togglePreference(panel, "Video sound", "sound");
        togglePreference(panel, "Start when app opens", "autoStart");
        TextView autoStartNote = text("Starts playback when Stillroom opens. After a reboot, open Stillroom first.",
                tv ? 14 : 13, MUTED);
        autoStartNote.setPadding(dp(6), dp(2), dp(6), dp(8));
        panel.addView(autoStartNote);
        return panel;
    }

    private void addPreference(LinearLayout panel, String label, String key, String[] options) {
        int current = preferences.getInt(key, 0);
        setting(panel, label, options[current], () ->
                choose(label, options, current, result -> {
                    preferences.edit().putInt(key, result).apply();
                    if ("orientation".equals(key)) applyOrientation();
                }));
    }

    private void applyOrientation() {
        int orientation = preferences.getInt("orientation", 0);
        if (orientation == 1) setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        else if (orientation == 2) setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        else setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
    }

    private int dialogListHeight(float fraction, int minDp, int maxDp) {
        int px = Math.round(getResources().getDisplayMetrics().heightPixels * fraction);
        return Math.max(dp(minDp), Math.min(dp(maxDp), px));
    }

    private void togglePreference(LinearLayout panel, String label, String key) {
        boolean enabled = preferences.getBoolean(key, false);
        setting(panel, label, enabled ? "On" : "Off", () -> {
            preferences.edit().putBoolean(key, !enabled).apply();
            showSetup();
        });
    }

    private interface Selection { void selected(int position); }

    private void choose(String title, String[] options, int current, Selection selection) {
        new AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(options, current, (dialog, which) -> {
                    selection.selected(which);
                    dialog.dismiss();
                    sortPlaylist();
                    showSetup();
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void setting(LinearLayout panel, String label, String value, Runnable action) {
        View divider = new View(this);
        divider.setBackgroundColor(BORDER);
        panel.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout option = row();
        option.setContentDescription(label + ", " + value);
        option.setFocusable(true);
        option.setClickable(true);
        option.setBackground(interactive(0x00000000, 12));
        option.setPadding(dp(6), dp(9), dp(8), dp(9));
        option.setMinimumHeight(dp(48));
        TextView key = text(label, 15, TEXT);
        key.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        option.addView(key, new LinearLayout.LayoutParams(0, -2, 1));
        TextView summary = text(value, 13, MUTED);
        summary.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        summary.setGravity(Gravity.END);
        summary.setMaxWidth(dp(150));
        summary.setPadding(dp(7), 0, 0, 0);
        option.addView(summary);
        option.setOnClickListener(view -> action.run());
        panel.addView(option, new LinearLayout.LayoutParams(-1, -2));
    }

    private void reviewPlaylist() {
        if (playlist.isEmpty() || loading || player != null) return;
        autoStartPending = false;
        resumeOnReconnect = false;
        List<DisplaySource.Clip> ordered = playbackOrder();
        boolean shuffle = shuffleEnabled();
        int reviewedScan = scanVersion;
        Set<String> excluded = excludedKeys();
        List<String> filenames = new ArrayList<>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            filenames.add((i + 1) + ".  " + ordered.get(i).name);
        }

        LinearLayout review = column();
        review.setPadding(dp(18), dp(4), dp(18), dp(4));
        TextView source = text("", 14, MUTED);
        source.setPadding(dp(6), 0, dp(6), dp(9));
        review.addView(source, new LinearLayout.LayoutParams(-1, -2));

        ListView files = new ListView(this);
        files.setId(View.generateViewId());
        files.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_list_item_multiple_choice, filenames));
        files.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        for (int i = 0; i < ordered.size(); i++) {
            files.setItemChecked(i, !excluded.contains(ordered.get(i).uri.toString()));
        }
        files.setFocusable(true);
        files.setDividerHeight(dp(1));
        Configuration reviewConfig = getResources().getConfiguration();
        boolean portraitReview = reviewConfig.screenHeightDp > reviewConfig.screenWidthDp;
        int available = reviewConfig.screenHeightDp;
        int maxHeight = Math.max(70, Math.min(portraitReview ? 560 : 320, available - 224));
        review.addView(files, new LinearLayout.LayoutParams(-1, dp(Math.min(maxHeight, ordered.size() * 50))));

        TextView help = text("Tap items to check or uncheck. Press Back to exit fullscreen.", 14, MUTED);
        help.setPadding(dp(6), dp(10), dp(6), dp(3));
        review.addView(help, new LinearLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Review playlist")
                .setView(review)
                .setNeutralButton("Unselect all", null)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start display", (window, which) -> {
                    if (loading || reviewedScan != scanVersion) {
                        notifyUser("The source was refreshed. Review the playlist again before starting.");
                        return;
                    }
                    List<DisplaySource.Clip> chosen = new ArrayList<>();
                    for (int i = 0; i < ordered.size(); i++) {
                        if (files.isItemChecked(i)) chosen.add(ordered.get(i));
                    }
                    if (chosen.isEmpty()) {
                        notifyUser("Select at least one item to play.");
                        return;
                    }
                    startPlayback(chosen, shuffle);
                }).show();

        android.widget.Button start = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        android.widget.Button toggleAll = dialog.getButton(AlertDialog.BUTTON_NEUTRAL);
        start.setId(View.generateViewId());
        files.setNextFocusDownId(start.getId());
        start.setNextFocusUpId(files.getId());

        Runnable updateReviewState = () -> {
            int selected = 0;
            for (int i = 0; i < ordered.size(); i++) {
                if (files.isItemChecked(i)) selected++;
            }
            String summary = sourceName() + " · " + selected + " of " + ordered.size() + " selected";
            if (shuffle) summary += "\nFirst loop shown. Each new loop reshuffles.";
            source.setText(summary);
            start.setEnabled(selected > 0);
            start.setAlpha(selected > 0 ? 1f : 0.45f);
            toggleAll.setText(selected < ordered.size() ? "Select all" : "Unselect all");
        };

        files.setOnItemClickListener((parent, view, position, id) -> {
            String key = ordered.get(position).uri.toString();
            if (files.isItemChecked(position)) excluded.remove(key);
            else excluded.add(key);
            saveExcluded(excluded);
            updateReviewState.run();
        });

        toggleAll.setOnClickListener(v -> {
            int selected = 0;
            for (int i = 0; i < ordered.size(); i++) {
                if (files.isItemChecked(i)) selected++;
            }
            boolean checkAll = selected < ordered.size();
            for (int i = 0; i < ordered.size(); i++) {
                files.setItemChecked(i, checkAll);
                String key = ordered.get(i).uri.toString();
                if (checkAll) excluded.remove(key);
                else excluded.add(key);
            }
            saveExcluded(excluded);
            updateReviewState.run();
        });

        dialog.setOnDismissListener(d -> {
            if (player == null && !isDestroyed()) showSetup();
        });
        updateReviewState.run();
    }

    private void startPlayback(List<DisplaySource.Clip> ordered, boolean shuffle) {
        if (ordered.isEmpty() || player != null) return;
        applyOrientation();

        if (setupScroll != null) setupScrollY = setupScroll.getScrollY();
        setupScroll = null;
        root.removeAllViews();
        root.setPadding(0, 0, 0, 0);
        root.setBackgroundColor(Color.BLACK);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String sourceDrive = sourceDriveKey();
        playingDriveKey = storage.find(sourceDrive) == null ? null : sourceDrive;
        player = new DisplayPlayback(this, ordered, preferences.getInt("fit", 0) == 1,
                !preferences.getBoolean("sound", false), shuffle,
                preferences.getInt("seconds", 8), new DisplayPlayback.Listener() {
                    @Override public void onClip(DisplaySource.Clip clip, int position, int total) {
                        currentClip.setText(position + " / " + total + "  ·  " + clip.name);
                    }

                    @Override public void onExhausted() {
                        playbackError = true;
                        stopPlayback("This playlist has no playable files.");
                    }
                });
        root.addView(player, new FrameLayout.LayoutParams(-1, -1));
        player.setOnClickListener(view -> setPlaybackControls(!controls.isShown()));
        buildPlaybackControls();
        immersive(true);
        player.start();
    }

    private void buildPlaybackControls() {
        controls = column();
        controls.setPadding(dp(13), dp(10), dp(13), dp(13));
        controls.setBackground(surface(0xf0222a25, 20, BORDER));
        currentClip = text("", 14, TEXT);
        currentClip.setSingleLine(true);
        currentClip.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        currentClip.setPadding(dp(3), 0, 0, dp(10));
        controls.addView(currentClip);
        LinearLayout actions = row();
        TextView previous = button("Previous", false, () -> player.step(-1));
        TextView next = button("Next", false, () -> player.step(1));
        TextView exit = button("Exit display", true, this::returnToSetup);
        for (TextView action : new TextView[]{previous, next, exit}) {
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -2, 1);
            params.setMargins(dp(3), 0, dp(3), 0);
            actions.addView(action, params);
        }
        controls.addView(actions);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(controlsWidth(), -2,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        params.bottomMargin = dp(24);
        root.addView(controls, params);
        setPlaybackControls(false);
    }

    private int controlsWidth() {
        return Math.min(dp(490), getResources().getDisplayMetrics().widthPixels - dp(32));
    }

    private void setPlaybackControls(boolean show) {
        if (controls == null) return;
        handler.removeCallbacks(hideControls);
        controls.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            if (!controls.isInTouchMode()) controls.requestFocus(View.FOCUS_FORWARD);
            handler.postDelayed(hideControls, 5500);
        }
    }

    private void returnToSetup() {
        autoStartPending = false;
        resumeOnReconnect = false;
        stopPlayback(null);
        reloadSource();
    }

    private void stopPlayback(String message) {
        if (player == null) return;
        player.release();
        player = null;
        playingDriveKey = null;
        controls = null;
        handler.removeCallbacks(hideControls);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        applyOrientation();
        immersive(false);
        showSetup();
        if (message != null) notifyUser(message);
    }

    private void immersive(boolean enabled) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if (enabled) controller.hide(WindowInsets.Type.systemBars());
                else controller.show(WindowInsets.Type.systemBars());
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(enabled
                    ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    : 0);
        }
        root.requestApplyInsets();
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(String label, int size, int color) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    private TextView button(String label, boolean primary, Runnable action) {
        TextView view = text(label, 15, primary ? DARK_TEXT : TEXT);
        view.setContentDescription(label);
        view.setMinHeight(dp(49));
        view.setPadding(dp(12), dp(9), dp(12), dp(9));
        view.setGravity(Gravity.CENTER);
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        view.setBackground(interactive(primary ? ACCENT : BASE, 14));
        view.setFocusable(true);
        view.setOnClickListener(ignored -> action.run());
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return view;
    }

    private RippleDrawable interactive(int color, int radii) {
        StateListDrawable state = new StateListDrawable();
        state.addState(new int[]{android.R.attr.state_focused}, surface(color, radii, Color.WHITE));
        state.addState(new int[]{}, surface(color, radii, BORDER));
        return new RippleDrawable(ColorStateList.valueOf(0x28ffffff), state, surface(Color.WHITE, radii, 0));
    }

    private GradientDrawable surface(int fill, int radius, int stroke) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private int dp(int units) {
        return Math.round(units * getResources().getDisplayMetrics().density);
    }

    private void notifyUser(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }
}
