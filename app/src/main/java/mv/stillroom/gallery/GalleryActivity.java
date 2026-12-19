package mv.stillroom.gallery;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.app.WallpaperManager;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class GalleryActivity extends Activity {
    private static final int PAPER = 0xfff7f5ef;
    private static final int INK = 0xff182b25;
    private static final int GREEN = 0xff21493d;
    private static final int LEAF = 0xffdcead7;
    private static final int MUTED = 0xff56665e;
    private static final int BLACK = 0xff111513;
    private static final int WHITE = 0xfff6f5ef;
    private static final int READ = 10;
    private static final int DELETE = 11;
    private static final int DELETE_RETRY = 12;
    private static final int WRITE = 13;

    private enum Section {
        SHUFFLE("Shuffle", "Out of order"),
        RECENT("Recent", "Recently added"),
        SAVED("Favourites", "Your favourites"),
        HIDDEN("Hidden", "Hidden from view");

        final String label;
        final String title;

        Section(String label, String title) {
            this.label = label;
            this.title = title;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService indexer = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbnails = Executors.newFixedThreadPool(3);
    private final ExecutorService viewerLoader = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> thumbnailCache = new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getAllocationByteCount();
        }
    };
    private final ArrayList<MediaLibrary.Item> media = new ArrayList<>();
    private final ArrayList<MediaLibrary.Item> visible = new ArrayList<>();
    private final ArrayList<String> shuffled = new ArrayList<>();
    private final Set<String> selectedMedia = new HashSet<>();
    private final Runnable reload = this::loadMedia;
    private final Runnable advance = this::advanceSlideshow;
    private final ContentObserver observer = new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) {
            main.removeCallbacks(reload);
            main.postDelayed(reload, 350);
        }
    };

    private SharedPreferences preferences;
    private MediaLibrary library;
    private Set<String> favorites;
    private Set<String> hidden;
    private Section section = Section.SHUFFLE;
    private boolean loading;
    private boolean loadFailed;
    private boolean chooserOpen;
    private boolean active;
    private int loadVersion;
    private Future<?> indexTask;
    private FrameLayout root;
    private GridView grid;
    private LinearLayout viewerHeader;
    private LinearLayout viewerFooter;
    private TextView favoriteControl;
    private boolean viewerControls = true;
    private int gridPosition;
    private int gridTop;
    private int tileHeight;
    private List<MediaLibrary.Item> viewerItems;
    private int viewerIndex;
    private int viewerVersion;
    private Future<?> photoTask;
    private VideoView video;
    private boolean slideshow;
    private boolean resumeVideo;
    private int videoPosition;
    private List<MediaLibrary.Item> pendingDelete;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("gallery", MODE_PRIVATE);
        favorites = new HashSet<>(preferences.getStringSet("favorites", Collections.emptySet()));
        hidden = new HashSet<>(preferences.getStringSet("hidden", Collections.emptySet()));
        library = new MediaLibrary(this);
        root = new FrameLayout(this);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer);
        getContentResolver().registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer);
        showGallery();
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        if (video != null && resumeVideo) video.start();
        scheduleSlide();
        loadMedia();
    }

    @Override protected void onPause() {
        active = false;
        main.removeCallbacks(advance);
        if (video != null) {
            resumeVideo = video.isPlaying();
            video.pause();
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        getContentResolver().unregisterContentObserver(observer);
        clearViewerMedia();
        main.removeCallbacksAndMessages(null);
        indexer.shutdownNow();
        thumbnails.shutdownNow();
        viewerLoader.shutdownNow();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (viewerItems != null) {
            videoPosition = video == null ? 0 : video.getCurrentPosition();
            showViewer();
        } else {
            rememberGrid();
            showGallery();
        }
    }

    @Override public void onBackPressed() {
        if (viewerItems != null) closeViewer();
        else if (!selectedMedia.isEmpty()) {
            selectedMedia.clear();
            showGallery();
        } else if (section != Section.SHUFFLE) switchSection(Section.SHUFFLE);
        else super.onBackPressed();
    }

    private boolean canReadPhotos() {
        return granted(Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE)
                || hasLimitedAccess();
    }

    private boolean canReadVideos() {
        return granted(Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_VIDEO : Manifest.permission.READ_EXTERNAL_STORAGE)
                || hasLimitedAccess();
    }

    private boolean hasLimitedAccess() {
        return Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestLibrary() {
        String[] permissions;
        if (Build.VERSION.SDK_INT >= 34) {
            permissions = new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED};
        } else if (Build.VERSION.SDK_INT >= 33) {
            permissions = new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO};
        } else {
            permissions = new String[]{Manifest.permission.READ_EXTERNAL_STORAGE};
        }
        requestPermissions(permissions, READ);
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == READ) {
            loadMedia();
            if (!canReadPhotos() && !canReadVideos()
                    && !shouldShowRequestPermissionRationale(permissions.length > 0
                    ? permissions[0] : Manifest.permission.READ_EXTERNAL_STORAGE)) {
                new AlertDialog.Builder(this).setTitle("Gallery access")
                        .setMessage("Allow access to photos and videos in Android settings.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Open settings", (dialog, which) -> startActivity(new Intent(
                                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())))).show();
            }
        }
        if (requestCode == WRITE && pendingDelete != null) {
            if (granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) deleteLegacy(pendingDelete);
            else {
                pendingDelete = null;
                notifyUser("Storage permission is needed to delete these files.");
            }
        }
    }

    private void loadMedia() {
        boolean photos = canReadPhotos();
        boolean videos = canReadVideos();
        int version = ++loadVersion;
        if (indexTask != null) indexTask.cancel(true);
        if (!photos && !videos) {
            media.clear();
            loading = false;
            if (viewerItems != null) closeViewer();
            else showGallery();
            return;
        }
        loading = true;
        loadFailed = false;
        if (media.isEmpty() && viewerItems == null && !chooserOpen) showGallery();
        indexTask = indexer.submit(() -> {
            List<MediaLibrary.Item> found;
            try {
                found = library.query(photos, videos);
            } catch (RuntimeException error) {
                android.util.Log.w("Stillroom", "Unable to read media", error);
                found = null;
            }
            List<MediaLibrary.Item> items = found;
            main.post(() -> {
                if (isDestroyed() || version != loadVersion) return;
                loading = false;
                loadFailed = items == null;
                if (items != null) {
                    media.clear();
                    media.addAll(items);
                }
                if (viewerItems == null && !chooserOpen) {
                    rememberGrid();
                    showGallery();
                }
            });
        });
    }

    private void switchSection(Section next) {
        if (section == next) return;
        section = next;
        selectedMedia.clear();
        resetGrid();
        showGallery();
    }

    private Set<String> folderSelection() {
        if (!preferences.contains("folders")) return null;
        return new HashSet<>(preferences.getStringSet("folders", Collections.emptySet()));
    }

    private void updateVisible() {
        visible.clear();
        Set<String> folders = folderSelection();
        boolean photosOnly = preferences.getBoolean("photosOnly", false);
        for (MediaLibrary.Item item : media) {
            boolean isHidden = hidden.contains(item.key());
            if (section == Section.HIDDEN) {
                if (isHidden) visible.add(item);
                continue;
            }
            if (isHidden) continue;
            if (section == Section.SAVED) {
                if (favorites.contains(item.key())) visible.add(item);
                continue;
            }
            if (photosOnly && item.video) continue;
            if (folders != null && !folders.contains(item.folder)) continue;
            if (preferences.getBoolean("excludeFavorites", false) && favorites.contains(item.key())) continue;
            visible.add(item);
        }
        if (section != Section.SHUFFLE) return;
        Map<String, MediaLibrary.Item> byKey = new HashMap<>();
        for (MediaLibrary.Item item : visible) byKey.put(item.key(), item);
        visible.clear();
        shuffled.removeIf(key -> !byKey.containsKey(key));
        for (String key : shuffled) visible.add(byKey.remove(key));
        List<MediaLibrary.Item> added = new ArrayList<>(byKey.values());
        Collections.shuffle(added);
        for (MediaLibrary.Item item : added) shuffled.add(item.key());
        visible.addAll(added);
    }

    private void shuffle() {
        if (visible.size() < 2) return;
        String oldFirst = visible.get(0).key();
        Collections.shuffle(shuffled);
        if (shuffled.get(0).equals(oldFirst)) Collections.swap(shuffled, 0, 1);
        resetGrid();
        showGallery();
    }

    private void rememberGrid() {
        if (grid == null) return;
        gridPosition = grid.getFirstVisiblePosition();
        View child = grid.getChildAt(0);
        gridTop = child == null ? 0 : child.getTop();
    }

    private void resetGrid() {
        grid = null;
        gridPosition = 0;
        gridTop = 0;
    }

    private void showGallery() {
        setSystemColors(false);
        updateVisible();
        root.removeAllViews();
        root.setBackgroundColor(PAPER);
        grid = null;
        LinearLayout page = column();
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout header = row();
        header.setPadding(dp(20), dp(4), dp(16), dp(2));
        ImageView mark = new ImageView(this);
        mark.setImageResource(mv.stillroom.gallery.R.drawable.stillroom);
        mark.setBackground(shape(GREEN, 10));
        mark.setClipToOutline(true);
        header.addView(mark, new LinearLayout.LayoutParams(dp(34), dp(34)));
        TextView wordmark = label("Stillroom", 22, INK);
        bold(wordmark);
        LinearLayout.LayoutParams wordmarkParams = new LinearLayout.LayoutParams(0, -2, 1);
        wordmarkParams.leftMargin = dp(9);
        header.addView(wordmark, wordmarkParams);
        header.addView(button("Folders", INK, LEAF, this::showFolders));
        addGap(header, 6);
        header.addView(button("Settings", INK, Color.TRANSPARENT, this::showSettings));
        page.addView(header, new LinearLayout.LayoutParams(-1, dp(62)));

        LinearLayout intro = column();
        intro.setPadding(dp(20), dp(9), dp(20), dp(14));
        TextView title = label(section.title, 36, INK);
        title.setTypeface(Typeface.create("serif", Typeface.NORMAL));
        intro.addView(title);
        TextView note = label(galleryStatus(), 14, MUTED);
        intro.addView(note);
        page.addView(intro);
        if (!visible.isEmpty()) page.addView(galleryActions());

        if (visible.isEmpty()) {
            page.addView(emptyView(), new LinearLayout.LayoutParams(-1, 0, 1));
        } else {
            grid = new GridView(this);
            int columns = preferences.getInt("columns", 3);
            if (getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE) {
                columns += 2;
            }
            tileHeight = Math.max(dp(52), (getResources().getDisplayMetrics().widthPixels - dp(40)
                    - (columns - 1) * dp(5)) / columns);
            grid.setNumColumns(columns);
            grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
            grid.setPadding(dp(20), 0, dp(20), dp(12));
            grid.setClipToPadding(false);
            grid.setHorizontalSpacing(dp(5));
            grid.setVerticalSpacing(dp(5));
            grid.setVerticalScrollBarEnabled(false);
            grid.setAdapter(new TileAdapter());
            grid.setOnItemClickListener((parent, view, position, id) -> {
                if (!selectedMedia.isEmpty()) toggleSelection(position);
                else openViewer(position, false);
            });
            grid.setOnItemLongClickListener((parent, view, position, id) -> {
                toggleSelection(position);
                return true;
            });
            addGridGestures();
            page.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1));
            grid.setSelectionFromTop(Math.min(gridPosition, visible.size() - 1), gridTop);
        }
        page.addView(navigation());
        root.requestApplyInsets();
    }

    private String galleryStatus() {
        if (!canReadPhotos() && !canReadVideos()) return "Photos and videos on this device";
        if (loading && media.isEmpty()) return "Loading your library…";
        if (loadFailed) return "Couldn’t read your library";
        int count = visible.size();
        String amount = count + (count == 1 ? " item" : " items");
        if (section == Section.SHUFFLE || section == Section.RECENT) {
            Set<String> filters = folderSelection();
            amount += filters == null ? "  ·  All folders" : "  ·  " + filters.size()
                    + (filters.size() == 1 ? " folder" : " folders");
        }
        return amount;
    }

    private View galleryActions() {
        LinearLayout actions = row();
        actions.setPadding(dp(20), 0, dp(20), dp(12));
        if (!selectedMedia.isEmpty()) {
            actions.addView(button(selectedMedia.size() + " selected", INK, LEAF, () -> {
                rememberGrid();
                selectedMedia.clear();
                showGallery();
            }));
            addGap(actions, 6);
            actions.addView(button("Actions", WHITE, GREEN, this::selectionActions));
        } else {
            if (section == Section.SHUFFLE) {
                actions.addView(button("Shuffle again", WHITE, GREEN, this::shuffle));
                addGap(actions, 8);
            }
            actions.addView(button("Slideshow", INK, LEAF, () -> openViewer(0, true)));
        }
        return actions;
    }

    private View emptyView() {
        LinearLayout box = column();
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(30), dp(8), dp(30), dp(16));
        String heading;
        String detail;
        if (!canReadPhotos() && !canReadVideos()) {
            heading = "Open your photo library";
            detail = "Give Stillroom access to the photos and videos you want to browse.";
        } else if (loading) {
            heading = "Looking for media";
            detail = "";
        } else if (loadFailed) {
            heading = "Library unavailable";
            detail = "Try loading your photos and videos again.";
        } else if (section == Section.SAVED) {
            heading = "No favourites yet";
            detail = "Open a photo or video and tap the heart to save it here.";
        } else if (section == Section.HIDDEN) {
            heading = "Nothing hidden";
            detail = "Items you hide in Stillroom appear here.";
        } else {
            heading = "No photos or videos here";
            detail = "Choose another folder or check your photo access.";
        }
        TextView title = label(heading, 21, INK);
        bold(title);
        title.setGravity(Gravity.CENTER);
        box.addView(title);
        if (!detail.isEmpty()) {
            TextView description = label(detail, 15, MUTED);
            description.setGravity(Gravity.CENTER);
            description.setPadding(0, dp(7), 0, dp(14));
            box.addView(description);
        }
        if (!canReadPhotos() && !canReadVideos()) {
            box.addView(button("Allow access", WHITE, GREEN, this::requestLibrary));
        } else if (loadFailed) {
            box.addView(button("Try again", WHITE, GREEN, this::loadMedia));
        } else if (!loading && (section == Section.SHUFFLE || section == Section.RECENT)) {
            box.addView(button(hasLimitedAccess() ? "Manage access" : "Choose folders",
                    WHITE, GREEN, hasLimitedAccess() ? this::requestLibrary : this::showFolders));
        }
        return box;
    }

    private View navigation() {
        LinearLayout nav = row();
        nav.setPadding(dp(12), dp(5), dp(12), dp(5));
        for (Section tab : Section.values()) {
            TextView text = button(tab.label, tab == section ? WHITE : MUTED,
                    tab == section ? GREEN : Color.TRANSPARENT, () -> switchSection(tab));
            text.setTextSize(13);
            text.setPadding(0, 0, 0, 0);
            text.setSelected(tab == section);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(46), 1);
            params.setMargins(dp(3), 0, dp(3), 0);
            nav.addView(text, params);
        }
        return nav;
    }

    private void addGridGestures() {
        ScaleGestureDetector pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            private float scale;
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                scale = 1;
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector detector) {
                scale *= detector.getScaleFactor();
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector detector) {
                if (scale > 1.18f) main.post(() -> changeColumns(-1));
                if (scale < 0.84f) main.post(() -> changeColumns(1));
            }
        });
        grid.setOnTouchListener(new View.OnTouchListener() {
            float x;
            float y;
            boolean multi;
            @Override public boolean onTouch(View view, MotionEvent event) {
                pinch.onTouchEvent(event);
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        x = event.getX();
                        y = event.getY();
                        multi = false;
                        break;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        multi = true;
                        MotionEvent cancel = MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        view.onTouchEvent(cancel);
                        cancel.recycle();
                        break;
                    case MotionEvent.ACTION_UP:
                        float dx = event.getX() - x;
                        float dy = event.getY() - y;
                        if (!multi && section == Section.SHUFFLE && selectedMedia.isEmpty()
                                && Math.abs(dx) > dp(70) && Math.abs(dx) > Math.abs(dy) * 1.7f) {
                            MotionEvent stop = MotionEvent.obtain(event);
                            stop.setAction(MotionEvent.ACTION_CANCEL);
                            view.onTouchEvent(stop);
                            stop.recycle();
                            shuffle();
                            return true;
                        }
                        break;
                    default:
                        break;
                }
                return multi;
            }
        });
    }

    private void changeColumns(int delta) {
        if (viewerItems != null) return;
        int old = preferences.getInt("columns", 3);
        int columns = Math.max(2, Math.min(5, old + delta));
        if (columns == old) return;
        rememberGrid();
        preferences.edit().putInt("columns", columns).apply();
        showGallery();
    }

    private final class TileAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public MediaLibrary.Item getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Tile tile = convertView instanceof Tile ? (Tile) convertView : new Tile();
            tile.bind(getItem(position));
            return tile;
        }
    }

    private final class Tile extends FrameLayout {
        final ImageView image;
        final TextView videoBadge;
        final TextView marker;
        Future<?> task;
        String key;

        Tile() {
            super(GalleryActivity.this);
            setLayoutParams(new GridView.LayoutParams(-1, tileHeight));
            setBackground(shape(0xffdfe6db, 8));
            setClipToOutline(true);
            image = new ImageView(GalleryActivity.this);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            addView(image, new FrameLayout.LayoutParams(-1, -1));
            videoBadge = badge("▶", Gravity.BOTTOM | Gravity.START);
            marker = badge("", Gravity.TOP | Gravity.END);
        }

        private TextView badge(String value, int gravity) {
            TextView badge = label(value, 14, Color.WHITE);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(shape(0xb71b2c25, 8));
            FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(dp(29), dp(26), gravity);
            params.setMargins(dp(5), dp(5), dp(5), dp(5));
            addView(badge, params);
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            return badge;
        }

        void bind(MediaLibrary.Item item) {
            if (task != null) task.cancel(false);
            key = item.key();
            setContentDescription(item.name + (item.video ? ", video" : ", photo"));
            videoBadge.setVisibility(item.video ? VISIBLE : GONE);
            boolean selected = selectedMedia.contains(key);
            marker.setText(selected ? "✓" : "♥");
            marker.setVisibility(selected || favorites.contains(key) ? VISIBLE : GONE);
            image.setAlpha(selected ? 0.57f : 1);
            Bitmap found = thumbnailCache.get(key);
            image.setImageBitmap(found);
            if (found != null) return;
            task = thumbnails.submit(() -> {
                Bitmap bitmap;
                try {
                    bitmap = library.thumbnail(item);
                } catch (IOException | RuntimeException error) {
                    return;
                }
                if (bitmap == null) return;
                thumbnailCache.put(item.key(), bitmap);
                main.post(() -> {
                    if (item.key().equals(key) && !isDestroyed()) image.setImageBitmap(bitmap);
                });
            });
        }
    }

    private void showFolders() {
        if (!canReadPhotos() && !canReadVideos()) {
            requestLibrary();
            return;
        }
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Integer> counts = new HashMap<>();
        for (MediaLibrary.Item item : media) {
            names.put(item.folder, item.album);
            counts.put(item.folder, counts.getOrDefault(item.folder, 0) + 1);
        }
        if (names.isEmpty()) {
            notifyUser(loading ? "Still reading your folders…" : "No media folders are available.");
            return;
        }
        Set<String> current = folderSelection();
        Set<String> checked = current == null ? new HashSet<>(names.keySet()) : new HashSet<>(current);
        List<String> keys = new ArrayList<>(names.keySet());
        keys.sort((a, b) -> names.get(a).compareToIgnoreCase(names.get(b)));
        LinearLayout content = column();
        content.setPadding(dp(22), 0, dp(22), 0);
        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("Search folders");
        content.addView(search, new LinearLayout.LayoutParams(-1, dp(52)));
        LinearLayout actions = row();
        content.addView(actions);
        ScrollView scroll = new ScrollView(this);
        LinearLayout folderList = column();
        scroll.addView(folderList);
        content.addView(scroll, new LinearLayout.LayoutParams(-1,
                dp(Math.min(330, 56 * Math.max(1, keys.size())))));
        Runnable render = () -> {
            folderList.removeAllViews();
            String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
            for (String key : keys) {
                String album = names.get(key);
                if (!album.toLowerCase(Locale.ROOT).contains(query)
                        && !key.toLowerCase(Locale.ROOT).contains(query)) continue;
                CheckBox check = new CheckBox(this);
                check.setText(album + "  ·  " + counts.get(key));
                check.setMinHeight(dp(48));
                check.setChecked(checked.contains(key));
                check.setOnCheckedChangeListener((view, value) -> {
                    if (value) checked.add(key);
                    else checked.remove(key);
                });
                folderList.addView(check);
                if (Build.VERSION.SDK_INT >= 29 && Collections.frequency(names.values(), album) > 1) {
                    TextView path = label(key, 12, MUTED);
                    path.setPadding(dp(32), 0, 0, dp(4));
                    folderList.addView(path);
                }
            }
        };
        actions.addView(button("Select all", INK, LEAF, () -> {
            checked.addAll(keys);
            render.run();
        }));
        addGap(actions, 6);
        actions.addView(button("Clear", INK, Color.TRANSPARENT, () -> {
            checked.clear();
            render.run();
        }));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                render.run();
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        render.run();
        chooserOpen = true;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Gallery folders")
                .setView(content).setNegativeButton("Cancel", null)
                .setPositiveButton("Apply", (window, which) -> {
                    SharedPreferences.Editor edit = preferences.edit();
                    if (checked.containsAll(keys)) edit.remove("folders");
                    else edit.putStringSet("folders", checked);
                    edit.apply();
                    selectedMedia.clear();
                    if (section == Section.SAVED || section == Section.HIDDEN) section = Section.SHUFFLE;
                    resetGrid();
                }).create();
        dialog.setOnDismissListener(window -> {
            chooserOpen = false;
            showGallery();
        });
        dialog.show();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        content.setFocusableInTouchMode(true);
        content.requestFocus();
    }

    private void showSettings() {
        LinearLayout list = column();
        list.setPadding(dp(22), dp(4), dp(22), dp(10));
        setting(list, "Photos only in Shuffle and Recent", "photosOnly", false);
        setting(list, "Keep favourites out of Shuffle and Recent", "excludeFavorites", false);
        setting(list, "Mute videos", "muted", false);
        setting(list, "Loop videos outside slideshows", "loop", true);
        setting(list, "Double-tap photos to toggle favourites", "doubleFavorite", true);
        setting(list, "Swipe up in the viewer to request deletion", "swipeToDelete", false);
        addNumberSetting(list, "Grid size", "columns", 3, new int[]{2, 3, 4, 5}, " columns");
        addNumberSetting(list, "Slideshow", "interval", 5, new int[]{2, 3, 5, 10, 15, 30}, " seconds");
        list.addView(button("Manage photo and video access", INK, Color.TRANSPARENT, this::requestLibrary));
        TextView copyright = label(getString(R.string.copyright), 12, MUTED);
        copyright.setGravity(Gravity.END);
        copyright.setPadding(0, dp(12), 0, 0);
        list.addView(copyright);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        new AlertDialog.Builder(this).setTitle("Settings").setView(scroll).setPositiveButton("Done", null)
                .setOnDismissListener(dialog -> {
                    rememberGrid();
                    showGallery();
                }).show();
    }

    private void setting(LinearLayout list, String label, String key, boolean initial) {
        CheckBox check = new CheckBox(this);
        check.setText(label);
        check.setMinHeight(dp(48));
        check.setChecked(preferences.getBoolean(key, initial));
        check.setOnCheckedChangeListener((view, value) -> preferences.edit().putBoolean(key, value).apply());
        list.addView(check);
    }

    private void addNumberSetting(LinearLayout list, String title, String key, int initial, int[] values, String unit) {
        TextView control = button("", INK, Color.TRANSPARENT, () -> {});
        control.setText(title + " · " + preferences.getInt(key, initial) + unit);
        control.setOnClickListener(view -> chooseNumber(title, key, initial, values, unit, control));
        list.addView(control);
    }

    private void chooseNumber(String title, String key, int initial, int[] values, String unit, TextView control) {
        String[] options = new String[values.length];
        int selected = -1;
        for (int i = 0; i < values.length; i++) {
            options[i] = values[i] + unit;
            if (values[i] == preferences.getInt(key, initial)) selected = i;
        }
        new AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(options, selected, (dialog, position) -> {
            preferences.edit().putInt(key, values[position]).apply();
            control.setText(title + " · " + options[position]);
            dialog.dismiss();
        }).setNegativeButton("Cancel", null).show();
    }

    private void openViewer(int position, boolean runSlideshow) {
        if (visible.isEmpty()) return;
        rememberGrid();
        viewerItems = new ArrayList<>(visible);
        viewerIndex = position;
        slideshow = runSlideshow;
        viewerControls = true;
        videoPosition = 0;
        showViewer();
    }

    private void closeViewer() {
        clearViewerMedia();
        viewerItems = null;
        slideshow = false;
        viewerHeader = null;
        viewerFooter = null;
        favoriteControl = null;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        showGallery();
    }

    private void clearViewerMedia() {
        main.removeCallbacks(advance);
        viewerVersion++;
        if (photoTask != null) photoTask.cancel(true);
        if (video != null) {
            video.stopPlayback();
            video = null;
        }
        resumeVideo = false;
    }

    private void goTo(int offset) {
        if (viewerItems == null) return;
        int position = viewerIndex + offset;
        if (position < 0 || position >= viewerItems.size()) return;
        viewerIndex = position;
        videoPosition = 0;
        showViewer();
    }

    private void advanceSlideshow() {
        if (!active || !slideshow || viewerItems == null) return;
        if (viewerIndex < viewerItems.size() - 1) goTo(1);
        else {
            slideshow = false;
            showViewer();
        }
    }

    private void scheduleSlide() {
        main.removeCallbacks(advance);
        if (active && slideshow && viewerItems != null && !viewerItems.get(viewerIndex).video) {
            main.postDelayed(advance, preferences.getInt("interval", 5) * 1000L);
        }
    }

    private void showViewer() {
        clearViewerMedia();
        MediaLibrary.Item item = viewerItems.get(viewerIndex);
        setSystemColors(true);
        if (slideshow) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root.removeAllViews();
        root.setBackgroundColor(BLACK);
        LinearLayout page = column();
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout header = row();
        header.setPadding(dp(10), dp(3), dp(10), dp(3));
        header.addView(button("Back", WHITE, Color.TRANSPARENT, this::closeViewer));
        TextView file = label(item.name, 14, WHITE);
        file.setMaxLines(1);
        file.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        file.setGravity(Gravity.CENTER);
        header.addView(file, new LinearLayout.LayoutParams(0, -2, 1));
        TextView favorite = button(favorites.contains(item.key()) ? "♥" : "♡", WHITE, Color.TRANSPARENT,
                () -> toggleFavorite(item));
        favorite.setTextSize(24);
        updateFavoriteLabel(favorite, item);
        favoriteControl = favorite;
        header.addView(favorite);
        header.addView(button("More", WHITE, Color.TRANSPARENT, () -> itemActions(item)));
        page.addView(header, new LinearLayout.LayoutParams(-1, dp(55)));

        FrameLayout stage = new FrameLayout(this);
        page.addView(stage, new LinearLayout.LayoutParams(-1, 0, 1));
        if (item.video) showVideo(stage, item);
        else showPhoto(stage, item);
        viewerGestures(stage, item);

        LinearLayout footer = row();
        footer.setPadding(dp(12), dp(4), dp(12), dp(8));
        TextView previous = button("‹", WHITE, 0xff26332e, () -> goTo(-1));
        previous.setContentDescription("Previous item");
        previous.setTextSize(26);
        previous.setEnabled(viewerIndex > 0);
        previous.setAlpha(viewerIndex > 0 ? 1 : 0.4f);
        footer.addView(previous, new LinearLayout.LayoutParams(dp(51), dp(46)));
        LinearLayout center = column();
        center.setGravity(Gravity.CENTER);
        TextView position = label((viewerIndex + 1) + " / " + viewerItems.size(), 12, 0xffb9c9c0);
        center.addView(position);
        center.addView(button(slideshow ? "Stop slideshow" : "Start slideshow", WHITE, Color.TRANSPARENT,
                this::toggleSlideshow));
        footer.addView(center, new LinearLayout.LayoutParams(0, -2, 1));
        TextView next = button("›", WHITE, 0xff26332e, () -> goTo(1));
        next.setContentDescription("Next item");
        next.setTextSize(26);
        next.setEnabled(viewerIndex < viewerItems.size() - 1);
        next.setAlpha(viewerIndex < viewerItems.size() - 1 ? 1 : 0.4f);
        footer.addView(next, new LinearLayout.LayoutParams(dp(51), dp(46)));
        page.addView(footer);
        viewerHeader = header;
        viewerFooter = footer;
        applyViewerControls();
        root.requestApplyInsets();
        scheduleSlide();
    }

    private void toggleSlideshow() {
        videoPosition = video == null ? 0 : video.getCurrentPosition();
        slideshow = !slideshow;
        if (slideshow && viewerIndex == viewerItems.size() - 1) {
            viewerIndex = 0;
            videoPosition = 0;
        }
        showViewer();
    }

    private void showPhoto(FrameLayout stage, MediaLibrary.Item item) {
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setImageBitmap(thumbnailCache.get(item.key()));
        stage.addView(image, new FrameLayout.LayoutParams(-1, -1));
        int version = viewerVersion;
        int size = Math.min(4096, 2 * Math.max(getResources().getDisplayMetrics().widthPixels,
                getResources().getDisplayMetrics().heightPixels));
        photoTask = viewerLoader.submit(() -> {
            Bitmap result;
            try {
                result = library.photo(item, size);
            } catch (IOException | RuntimeException error) {
                result = null;
            }
            Bitmap bitmap = result;
            main.post(() -> {
                if (viewerVersion != version || isDestroyed()) return;
                if (bitmap != null) image.setImageBitmap(bitmap);
                else if (image.getDrawable() == null) {
                    TextView error = label("This photo is unavailable", 17, WHITE);
                    stage.addView(error, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
                }
            });
        });
    }

    private void showVideo(FrameLayout stage, MediaLibrary.Item item) {
        VideoView player = new VideoView(this);
        video = player;
        stage.addView(player, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        TextView toggle = button("Pause", WHITE, 0xb7242f29, () -> {});
        FrameLayout.LayoutParams control = new FrameLayout.LayoutParams(-2, dp(44), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        control.bottomMargin = dp(12);
        toggle.setOnClickListener(view -> {
            if (player.isPlaying()) {
                player.pause();
                toggle.setText("Play");
            } else {
                player.start();
                toggle.setText("Pause");
            }
        });
        stage.addView(toggle, control);
        player.setOnPreparedListener(engine -> {
            if (player != video) return;
            engine.setLooping(!slideshow && preferences.getBoolean("loop", true));
            float volume = preferences.getBoolean("muted", false) ? 0 : 1;
            engine.setVolume(volume, volume);
            if (videoPosition > 0) player.seekTo(videoPosition);
            if (active) player.start();
            else resumeVideo = true;
        });
        player.setOnCompletionListener(engine -> {
            if (slideshow) advanceSlideshow();
            else toggle.setText("Replay");
        });
        player.setOnErrorListener((engine, what, extra) -> {
            toggle.setVisibility(View.GONE);
            TextView error = label("This video couldn’t be played", 17, WHITE);
            stage.addView(error, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
            if (slideshow) main.postDelayed(advance, 1500);
            return true;
        });
        player.setVideoURI(item.uri);
    }

    private void viewerGestures(FrameLayout stage, MediaLibrary.Item item) {
        View touchTarget = item.video ? stage : stage.getChildAt(0);
        View photo = item.video ? null : touchTarget;
        ScaleGestureDetector pinch = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                    @Override public boolean onScale(ScaleGestureDetector detector) {
                        if (photo == null) return false;
                        float zoom = Math.max(1, Math.min(4, photo.getScaleX() * detector.getScaleFactor()));
                        photo.setScaleX(zoom);
                        photo.setScaleY(zoom);
                        if (zoom == 1) {
                            photo.setTranslationX(0);
                            photo.setTranslationY(0);
                        }
                        return true;
                    }
                });
        touchTarget.setOnTouchListener(new View.OnTouchListener() {
            float x;
            float y;
            float lastX;
            float lastY;
            long lastTap;
            boolean pinched;
            boolean awaitingTap;
            final Runnable singleTap = () -> {
                if (viewerItems == null || !touchTarget.isAttachedToWindow()) return;
                viewerControls = !viewerControls;
                applyViewerControls();
                awaitingTap = false;
            };

            @Override public boolean onTouch(View view, MotionEvent event) {
                if (photo != null) pinch.onTouchEvent(event);
                float screenX = event.getRawX();
                float screenY = event.getRawY();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        x = lastX = screenX;
                        y = lastY = screenY;
                        pinched = false;
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        pinched = true;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (photo != null && photo.getScaleX() > 1 && !pinched) {
                            float limitX = photo.getWidth() * (photo.getScaleX() - 1) / 2;
                            float limitY = photo.getHeight() * (photo.getScaleY() - 1) / 2;
                            photo.setTranslationX(clamp(photo.getTranslationX() + screenX - lastX, limitX));
                            photo.setTranslationY(clamp(photo.getTranslationY() + screenY - lastY, limitY));
                        }
                        lastX = screenX;
                        lastY = screenY;
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (pinched) return true;
                        float dx = screenX - x;
                        float dy = screenY - y;
                        if ((photo == null || photo.getScaleX() == 1)
                                && Math.abs(dx) > dp(58) && Math.abs(dx) > Math.abs(dy)) {
                            goTo(dx < 0 ? 1 : -1);
                        } else if (dy < -dp(65) && Math.abs(dy) > Math.abs(dx)
                                && (photo == null || photo.getScaleX() == 1)
                                && preferences.getBoolean("swipeToDelete", false)) {
                            confirmDelete(Collections.singletonList(item));
                        } else if (Math.abs(dx) < dp(12) && Math.abs(dy) < dp(12)) {
                            long time = event.getEventTime();
                            if (photo != null && awaitingTap && time - lastTap < 300) {
                                main.removeCallbacks(singleTap);
                                awaitingTap = false;
                                toggleFavorite(item);
                            } else if (photo != null && preferences.getBoolean("doubleFavorite", true)) {
                                main.removeCallbacks(singleTap);
                                awaitingTap = true;
                                lastTap = time;
                                main.postDelayed(singleTap, 300);
                            } else {
                                singleTap.run();
                            }
                        }
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    private void applyViewerControls() {
        int visibility = viewerControls ? View.VISIBLE : View.GONE;
        viewerHeader.setVisibility(visibility);
        viewerFooter.setVisibility(visibility);
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                int bars = android.view.WindowInsets.Type.systemBars();
                controller.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                if (viewerControls) controller.show(bars);
                else controller.hide(bars);
            }
        } else {
            getWindow().getDecorView().setSystemUiVisibility(viewerControls ? 0
                    : View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    private float clamp(float value, float limit) {
        return Math.max(-limit, Math.min(limit, value));
    }

    private void updateFavoriteLabel(TextView button, MediaLibrary.Item item) {
        boolean saved = favorites.contains(item.key());
        button.setText(saved ? "♥" : "♡");
        button.setContentDescription(saved ? "Remove from favourites" : "Add to favourites");
    }

    private void toggleFavorite(MediaLibrary.Item item) {
        boolean saved = favorites.add(item.key());
        if (!saved) favorites.remove(item.key());
        persistMarks();
        if (favoriteControl != null) updateFavoriteLabel(favoriteControl, item);
        notifyUser(saved ? "Added to favourites" : "Removed from favourites");
    }

    private void toggleSelection(int position) {
        String key = visible.get(position).key();
        if (!selectedMedia.add(key)) selectedMedia.remove(key);
        rememberGrid();
        showGallery();
    }

    private void selectionActions() {
        List<MediaLibrary.Item> items = new ArrayList<>();
        for (MediaLibrary.Item item : visible) {
            if (selectedMedia.contains(item.key())) items.add(item);
        }
        if (items.isEmpty()) return;
        boolean restore = section == Section.HIDDEN;
        String[] actions = {"Share", "Add to favourites", "Remove from favourites",
                restore ? "Unhide in Stillroom" : "Hide in Stillroom", "Delete from device"};
        new AlertDialog.Builder(this).setTitle(items.size() + " selected").setItems(actions, (dialog, choice) -> {
            switch (choice) {
                case 0: share(items); break;
                case 1:
                case 2:
                    for (MediaLibrary.Item item : items) {
                        if (choice == 1) favorites.add(item.key());
                        else favorites.remove(item.key());
                    }
                    persistMarks();
                    selectedMedia.clear();
                    showGallery();
                    break;
                case 3: setHidden(items, restore); break;
                case 4: confirmDelete(items); break;
                default: break;
            }
        }).show();
    }

    private void itemActions(MediaLibrary.Item item) {
        boolean restore = hidden.contains(item.key());
        ArrayList<String> actions = new ArrayList<>();
        actions.add("Share");
        actions.add(restore ? "Unhide in Stillroom" : "Hide in Stillroom");
        actions.add("Details");
        actions.add(item.video ? "Open in another player" : "Set as wallpaper");
        actions.add("Delete from device");
        new AlertDialog.Builder(this).setTitle(item.name)
                .setItems(actions.toArray(new String[0]), (dialog, choice) -> {
                    switch (choice) {
                        case 0: share(Collections.singletonList(item)); break;
                        case 1: setHidden(Collections.singletonList(item), restore); break;
                        case 2: showDetails(item); break;
                        case 3: openExternally(item); break;
                        case 4: confirmDelete(Collections.singletonList(item)); break;
                        default: break;
                    }
                }).show();
    }

    private void showDetails(MediaLibrary.Item item) {
        String date = item.added > 0 ? DateFormat.getDateTimeInstance().format(new Date(item.added * 1000)) : "Unknown";
        new AlertDialog.Builder(this).setTitle(item.name)
                .setMessage("Folder: " + item.album + "\nAdded: " + date + "\nType: " + item.mime)
                .setPositiveButton("Done", null).show();
    }

    private void openExternally(MediaLibrary.Item item) {
        try {
            Intent intent = item.video ? new Intent(Intent.ACTION_VIEW).setDataAndType(item.uri, item.mime)
                    : WallpaperManager.getInstance(this).getCropAndSetWallpaperIntent(item.uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (item.video) intent = Intent.createChooser(intent, "Play video");
            startActivity(intent);
        } catch (RuntimeException error) {
            notifyUser(item.video ? "No compatible video player is available." : "Wallpaper cropping is unavailable.");
        }
    }

    private void share(List<MediaLibrary.Item> items) {
        Intent intent;
        if (items.size() == 1) {
            MediaLibrary.Item item = items.get(0);
            intent = new Intent(Intent.ACTION_SEND).setType(item.mime).putExtra(Intent.EXTRA_STREAM, item.uri);
        } else {
            ArrayList<Uri> uris = new ArrayList<>();
            boolean videos = false;
            boolean photos = false;
            for (MediaLibrary.Item item : items) {
                uris.add(item.uri);
                videos |= item.video;
                photos |= !item.video;
            }
            intent = new Intent(Intent.ACTION_SEND_MULTIPLE)
                    .setType(videos && photos ? "*/*" : videos ? "video/*" : "image/*")
                    .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        ClipData clip = ClipData.newUri(getContentResolver(), "Stillroom", items.get(0).uri);
        for (int i = 1; i < items.size(); i++) clip.addItem(new ClipData.Item(items.get(i).uri));
        intent.setClipData(clip);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(intent, "Share media"));
    }

    private void setHidden(List<MediaLibrary.Item> items, boolean restore) {
        Set<String> keys = new HashSet<>();
        for (MediaLibrary.Item item : items) {
            keys.add(item.key());
            if (restore) hidden.remove(item.key());
            else hidden.add(item.key());
        }
        persistMarks();
        removeFromViewer(keys);
        notifyUser(restore ? "Visible in Stillroom again" : "Hidden in Stillroom");
    }

    private void persistMarks() {
        preferences.edit().putStringSet("favorites", new HashSet<>(favorites))
                .putStringSet("hidden", new HashSet<>(hidden)).apply();
    }

    private void confirmDelete(List<MediaLibrary.Item> items) {
        String count = items.size() == 1 ? "Delete this item?" : "Delete " + items.size() + " items?";
        new AlertDialog.Builder(this).setTitle(count)
                .setMessage("This removes the original file from your device.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (dialog, which) -> requestDelete(items)).show();
    }

    private void requestDelete(List<MediaLibrary.Item> items) {
        if (pendingDelete != null) return;
        pendingDelete = new ArrayList<>(items);
        if (Build.VERSION.SDK_INT >= 30) {
            ArrayList<Uri> uris = new ArrayList<>();
            for (MediaLibrary.Item item : items) uris.add(item.uri);
            try {
                PendingIntent request = MediaStore.createDeleteRequest(getContentResolver(), uris);
                startIntentSenderForResult(request.getIntentSender(), DELETE, null, 0, 0, 0);
            } catch (Exception error) {
                pendingDelete = null;
                notifyUser("Android couldn’t start the delete request.");
            }
        } else if (Build.VERSION.SDK_INT == 29) {
            deleteLegacy(items);
        } else if (granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            deleteLegacy(items);
        } else {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, WRITE);
        }
    }

    private void deleteLegacy(List<MediaLibrary.Item> items) {
        List<MediaLibrary.Item> deleted = new ArrayList<>();
        for (MediaLibrary.Item item : items) {
            try {
                if (getContentResolver().delete(item.uri, null, null) > 0) deleted.add(item);
            } catch (SecurityException error) {
                if (Build.VERSION.SDK_INT == 29 && error instanceof RecoverableSecurityException && items.size() == 1) {
                    try {
                        PendingIntent request = ((RecoverableSecurityException) error).getUserAction().getActionIntent();
                        startIntentSenderForResult(request.getIntentSender(), DELETE_RETRY, null, 0, 0, 0);
                        return;
                    } catch (Exception ignored) {
                        break;
                    }
                }
            } catch (RuntimeException error) {
                android.util.Log.w("Stillroom", "Unable to delete item", error);
            }
        }
        pendingDelete = null;
        if (!deleted.isEmpty()) finishDelete(deleted);
        if (deleted.size() < items.size()) {
            notifyUser("Android couldn’t delete every item. On Android 10, try deleting one item at a time.");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (pendingDelete == null || (request != DELETE && request != DELETE_RETRY)) return;
        List<MediaLibrary.Item> items = pendingDelete;
        pendingDelete = null;
        if (result != RESULT_OK) return;
        if (request == DELETE) {
            finishDelete(items);
            return;
        }
        try {
            if (getContentResolver().delete(items.get(0).uri, null, null) > 0) finishDelete(items);
            else notifyUser("Android couldn’t delete this item.");
        } catch (RuntimeException error) {
            notifyUser("Android couldn’t delete this item.");
        }
    }

    private void finishDelete(List<MediaLibrary.Item> items) {
        Set<String> keys = new HashSet<>();
        for (MediaLibrary.Item item : items) {
            keys.add(item.key());
            favorites.remove(item.key());
            hidden.remove(item.key());
            thumbnailCache.remove(item.key());
        }
        media.removeIf(item -> keys.contains(item.key()));
        persistMarks();
        removeFromViewer(keys);
        loadMedia();
        notifyUser(items.size() == 1 ? "Item deleted" : items.size() + " items deleted");
    }

    private void removeFromViewer(Set<String> keys) {
        selectedMedia.clear();
        if (viewerItems == null) {
            rememberGrid();
            showGallery();
            return;
        }
        viewerItems.removeIf(item -> keys.contains(item.key()));
        if (viewerItems.isEmpty()) {
            closeViewer();
            return;
        }
        viewerIndex = Math.min(viewerIndex, viewerItems.size() - 1);
        videoPosition = 0;
        showViewer();
    }

    private void setSystemColors(boolean dark) {
        int color = dark ? BLACK : PAPER;
        getWindow().setStatusBarColor(color);
        getWindow().setNavigationBarColor(color);
        int visibility = dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (!dark && Build.VERSION.SDK_INT >= 26) visibility |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        getWindow().getDecorView().setSystemUiVisibility(visibility);
        if (!dark && Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
            getWindow().getInsetsController().show(android.view.WindowInsets.Type.systemBars());
        }
        if (Build.VERSION.SDK_INT >= 29) getWindow().setNavigationBarContrastEnforced(false);
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setOrientation(LinearLayout.HORIZONTAL);
        return view;
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private TextView label(String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private TextView button(String text, int color, int background, Runnable onClick) {
        TextView view = label(text, 14, color);
        bold(view);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(44));
        view.setPadding(dp(13), 0, dp(13), 0);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x220e3026), shape(background, 16), shape(-1, 16)));
        view.setFocusable(true);
        view.setOnClickListener(ignored -> onClick.run());
        view.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return view;
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private void bold(TextView view) {
        view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    }

    private void addGap(LinearLayout row, int width) {
        row.addView(new View(this), new LinearLayout.LayoutParams(dp(width), 1));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void notifyUser(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
