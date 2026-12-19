package mv.stillroom.gallery;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

final class DisplayPlayback extends FrameLayout {
    interface Listener {
        void onClip(DisplaySource.Clip clip, int position, int total);
        void onExhausted();
    }

    private static final long FADE_MS = 650L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService decoder = Executors.newSingleThreadExecutor();
    private final List<DisplaySource.Clip> clips;
    private final MediaLibrary media;
    private final Listener listener;
    private final boolean fill;
    private final boolean mute;
    private final boolean shuffle;
    private final int photoDuration;
    private final ImageView imageA;
    private final ImageView imageB;
    private final TextureView texture;
    private final Runnable next = () -> step(1);
    private final Runnable stalled = this::failed;

    private ImageView activeImage;
    private Runnable fadeFrame;
    private int fadeToken;
    private MediaPlayer player;
    private Surface surface;
    private Future<?> photo;
    private int clipIndex;
    private int generation;
    private int failures;
    private boolean running;
    private boolean started;
    private boolean released;
    private boolean ready;
    private boolean photoReady;
    private boolean clipFailed;
    private int videoWidth;
    private int videoHeight;

    DisplayPlayback(Context context, List<DisplaySource.Clip> clips, boolean fill, boolean mute,
                    boolean shuffle, int photoSeconds, Listener listener) {
        super(context);
        this.clips = new ArrayList<>(clips);
        this.fill = fill;
        this.mute = mute;
        this.shuffle = shuffle;
        this.photoDuration = photoSeconds * 1000;
        this.listener = listener;
        this.media = new MediaLibrary(context);
        setBackgroundColor(Color.BLACK);
        texture = new TextureView(context);
        texture.setAlpha(0);
        addView(texture, new LayoutParams(-1, -1));
        ImageView.ScaleType scaleType = fill ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER;
        imageA = new ImageView(context);
        imageA.setScaleType(scaleType);
        imageA.setAlpha(0f);
        imageA.setVisibility(View.INVISIBLE);
        addView(imageA, new LayoutParams(-1, -1));
        imageB = new ImageView(context);
        imageB.setScaleType(scaleType);
        imageB.setAlpha(0f);
        imageB.setVisibility(View.INVISIBLE);
        addView(imageB, new LayoutParams(-1, -1));
        activeImage = imageA;
        texture.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture target, int width, int height) {
                if (started && !released && !clipFailed && current().video && player == null) {
                    prepareVideo(target);
                }
            }

            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture target, int width, int height) {
                sizeVideo();
            }

            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture target) {
                releaseVideo();
                return true;
            }

            @Override public void onSurfaceTextureUpdated(SurfaceTexture target) {}
        });
    }

    void start() {
        started = true;
        running = true;
        setClip();
    }

    void pause() {
        running = false;
        handler.removeCallbacks(next);
        handler.removeCallbacks(stalled);
        if (player != null && ready && player.isPlaying()) player.pause();
    }

    void resume() {
        if (released || running) return;
        running = true;
        if (clipFailed) {
            handler.postDelayed(next, 1200);
        } else if (current().video) {
            if (player != null && ready) player.start();
            else handler.postDelayed(stalled, 15_000);
        } else if (photoReady) {
            scheduleNext();
        }
    }

    void step(int direction) {
        if (released) return;
        int following = clipIndex + direction;
        if (following >= clips.size() && shuffle && clips.size() > 1) {
            DisplaySource.Clip last = current();
            Collections.shuffle(clips);
            if (clips.get(0) == last) Collections.swap(clips, 0, 1);
        }
        clipIndex = Math.floorMod(following, clips.size());
        setClip();
    }

    void release() {
        released = true;
        generation++;
        cancelFade();
        handler.removeCallbacksAndMessages(null);
        if (photo != null) photo.cancel(true);
        decoder.shutdownNow();
        releaseVideo();
    }

    private DisplaySource.Clip current() {
        return clips.get(clipIndex);
    }

    private void setClip() {
        handler.removeCallbacks(next);
        handler.removeCallbacks(stalled);
        cancelFade();
        ImageView standby = activeImage == imageA ? imageB : imageA;
        standby.setImageDrawable(null);
        standby.setAlpha(0f);
        standby.setVisibility(View.INVISIBLE);
        if (photo != null) photo.cancel(true);
        releaseVideo();
        generation++;
        photoReady = false;
        clipFailed = false;
        DisplaySource.Clip clip = current();
        listener.onClip(clip, clipIndex + 1, clips.size());
        if (clip.video) {
            texture.setAlpha(0);
            if (texture.isAvailable()) prepareVideo(texture.getSurfaceTexture());
            if (running) handler.postDelayed(stalled, 15_000);
        } else {
            if (activeImage.getDrawable() == null) texture.setAlpha(0);
            loadPhoto(clip, generation);
        }
    }

    private void loadPhoto(DisplaySource.Clip clip, int request) {
        int maxSide = Math.max(1080, Math.min(4096,
                Math.max(getResources().getDisplayMetrics().widthPixels,
                        getResources().getDisplayMetrics().heightPixels)));
        photo = decoder.submit(() -> {
            Bitmap result;
            try {
                result = media.photo(clip.uri, maxSide);
            } catch (IOException | RuntimeException error) {
                result = null;
            }
            Bitmap bitmap = result;
            handler.post(() -> {
                if (released || generation != request) return;
                if (bitmap == null) {
                    failed();
                    return;
                }
                failures = 0;
                photoReady = true;
                ImageView incoming = activeImage == imageA ? imageB : imageA;
                View outgoing = texture.getAlpha() > 0f ? texture
                        : (activeImage.getDrawable() != null ? activeImage : null);
                incoming.setImageBitmap(bitmap);
                animateFade(incoming, outgoing, () -> {
                    if (outgoing instanceof ImageView) {
                        ImageView old = (ImageView) outgoing;
                        old.setImageDrawable(null);
                        old.setVisibility(View.INVISIBLE);
                    } else if (outgoing == texture) {
                        texture.setAlpha(0f);
                    }
                    activeImage = incoming;
                });
                scheduleNext();
            });
        });
    }

    private void cancelFade() {
        fadeToken++;
        if (fadeFrame != null) {
            removeCallbacks(fadeFrame);
            fadeFrame = null;
        }
    }

    private void animateFade(View incoming, View outgoing, Runnable onDone) {
        cancelFade();
        int token = ++fadeToken;
        long start = SystemClock.uptimeMillis();
        incoming.bringToFront();
        incoming.setAlpha(0f);
        incoming.setVisibility(View.VISIBLE);
        if (outgoing == null || outgoing == incoming) {
            // Keep first frame crisp or fade smoothly from black.
        }
        fadeFrame = new Runnable() {
            @Override public void run() {
                if (released || token != fadeToken) return;
                float t = Math.min(1f, (SystemClock.uptimeMillis() - start) / (float) FADE_MS);
                float ease = t * t * (3f - 2f * t);
                incoming.setAlpha(ease);
                if (outgoing != null && outgoing != incoming) {
                    outgoing.setAlpha(1f - ease * ease);
                }
                if (t < 1f) {
                    postOnAnimation(this);
                } else {
                    fadeFrame = null;
                    incoming.setAlpha(1f);
                    if (outgoing != null && outgoing != incoming) outgoing.setAlpha(0f);
                    if (onDone != null) onDone.run();
                }
            }
        };
        postOnAnimation(fadeFrame);
    }

    private void scheduleNext() {
        handler.removeCallbacks(next);
        if (running && (clips.size() > 1 || current().video)) handler.postDelayed(next, photoDuration);
    }

    private void prepareVideo(SurfaceTexture target) {
        if (target == null || released) return;
        MediaPlayer pending = new MediaPlayer();
        player = pending;
        surface = new Surface(target);
        try {
            pending.setSurface(surface);
            android.net.Uri clipUri = current().uri;
            if ("file".equals(clipUri.getScheme()) && clipUri.getPath() != null) {
                pending.setDataSource(clipUri.getPath());
            } else {
                pending.setDataSource(getContext(), clipUri);
            }
            pending.setLooping(clips.size() == 1);
            pending.setVolume(mute ? 0f : 1f, mute ? 0f : 1f);
            pending.setOnVideoSizeChangedListener((engine, width, height) -> {
                if (player != engine) return;
                videoWidth = width;
                videoHeight = height;
                sizeVideo();
            });
            pending.setOnPreparedListener(engine -> {
                if (player != engine) return;
                ready = true;
                videoWidth = engine.getVideoWidth();
                videoHeight = engine.getVideoHeight();
                sizeVideo();
                if (running) engine.start();
            });
            pending.setOnInfoListener((engine, what, detail) -> {
                if (player == engine && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    failures = 0;
                    handler.removeCallbacks(stalled);
                    View outgoing = activeImage.getDrawable() != null ? activeImage : null;
                    animateFade(texture, outgoing, () -> {
                        activeImage.setImageDrawable(null);
                        activeImage.setVisibility(View.INVISIBLE);
                        activeImage.setAlpha(0f);
                    });
                }
                return false;
            });
            pending.setOnCompletionListener(engine -> {
                if (player == engine) {
                    failures = 0;
                    step(1);
                }
            });
            pending.setOnErrorListener((engine, what, detail) -> {
                if (player == engine) failed();
                return true;
            });
            pending.prepareAsync();
        } catch (IOException | RuntimeException error) {
            int request = generation;
            handler.post(() -> {
                if (request == generation && !released) failed();
            });
        }
    }

    private void sizeVideo() {
        int width = texture.getWidth();
        int height = texture.getHeight();
        if (width == 0 || height == 0 || videoWidth == 0 || videoHeight == 0) return;
        float horizontal = width / (float) videoWidth;
        float vertical = height / (float) videoHeight;
        float scale = fill ? Math.max(horizontal, vertical) : Math.min(horizontal, vertical);
        Matrix transform = new Matrix();
        transform.setScale(videoWidth * scale / width, videoHeight * scale / height, width / 2f, height / 2f);
        texture.setTransform(transform);
    }

    private void failed() {
        if (released) return;
        clipFailed = true;
        handler.removeCallbacks(stalled);
        handler.removeCallbacks(next);
        releaseVideo();
        failures++;
        if (failures >= clips.size()) listener.onExhausted();
        else if (running) handler.postDelayed(next, 1200);
    }

    private void releaseVideo() {
        ready = false;
        videoWidth = 0;
        videoHeight = 0;
        if (player != null) {
            player.release();
            player = null;
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
    }
}
