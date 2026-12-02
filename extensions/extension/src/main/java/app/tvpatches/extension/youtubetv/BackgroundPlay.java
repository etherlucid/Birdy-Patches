package app.tvpatches.extension.youtubetv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.hardware.HardwareBuffer;
import android.media.AudioManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.lang.ref.WeakReference;
import java.util.List;

/**
 * Background play for BirdyTV.
 *
 * While the "Play in the background" switch is on (the script reports "@bgplay 1") and audio is
 * playing when the app is left:
 * <ul>
 * <li>the page stays "visible" (CobaltActivity.updateShellActivityVisible is not told false) and
 * Cobalt does not freeze the WebContents, so the web player keeps running; the script also keeps
 * telling YouTube the page is visible and focused;</li>
 * <li>a mediaPlayback foreground service keeps Android from freezing or killing the process; it
 * stops once the audio has been silent for a while, or when the app comes back to the front;</li>
 * <li>Android destroys the video surface while the app is hidden, and Cobalt tears the video
 * decoder down with it. The player gets an off-screen surface that drops every frame instead, and
 * the video is reloaded at the same position so a new decoder is built on it. Back in the front,
 * the video is reloaded again so it draws to the real surface.</li>
 * </ul>
 * Cobalt also starts Chromium in low-end device mode, which drops every graphics context 5 seconds
 * after the screen goes away; the page kept running then stalls and stops buffering. While the
 * switch is on, the app starts without that mode (it takes effect from the next app start).
 */
@SuppressWarnings("unused")
public final class BackgroundPlay {
    /** Silence (buffering, the gap before the next video) tolerated before the service stops. */
    private static final long SILENCE_LIMIT_MS = 60_000;
    private static final long CHECK_INTERVAL_MS = 5_000;
    /** Wait for the new video surface before reloading the video. */
    private static final long RELOAD_DELAY_MS = 1_000;
    private static final String PREFS = "birdytv_background_play";
    private static final String LOW_END_DEVICE_MODE = "--enable-low-end-device-mode";

    private static volatile boolean enabled = false;
    /** Decided in onPause: the app was left while audio played. */
    private static volatile boolean keepRunning = false;
    /** The video moved to the off-screen surface; it is reloaded when the app is back. */
    private static volatile boolean videoOffscreen = false;
    private static long lastAudioAt = 0;
    private static WeakReference<Context> contextRef = new WeakReference<>(null);
    private static final Handler handler = new Handler(Looper.getMainLooper());
    /** Off-screen sink for video frames while in the background; kept for reuse. */
    private static ImageReader offscreenReader;

    private BackgroundPlay() {
    }

    /** "@bgplay 1" / "@bgplay 0" from the script: the switch in BirdyTV > Player. */
    static void setEnabled(boolean value) {
        enabled = value;
        Log.i(TvScripts.TAG, "bgplay: enabled=" + value);
        if (value != savedEnabled()) saveEnabled(value);
        if (!value && keepRunning) stop();
    }

    /** Called from CobaltActivity.onCreate with the Chromium command line arguments. */
    public static void addCommandLineSwitches(List<String> args) {
        try {
            if (savedEnabled() && args.remove(LOW_END_DEVICE_MODE)) {
                Log.i(TvScripts.TAG, "bgplay: low-end device mode off");
            }
        } catch (Throwable t) {
            Log.w(TvScripts.TAG, "bgplay: could not change the command line: " + t);
        }
    }

    /** Called from CobaltActivity.updateShellActivityVisible: the visibility to apply. */
    public static boolean visibility(boolean visible) {
        if (!visible && keepRunning) {
            Log.i(TvScripts.TAG, "bgplay: keeping page visible in background");
            return true;
        }
        return visible;
    }

    /** Called from CobaltActivity.shouldFreezeOnBackground: false keeps the page running. */
    public static boolean allowFreeze() {
        return !keepRunning;
    }

    /** Called at the start of CobaltActivity.onPause, while the activity is still visible. */
    public static void onPause(Activity activity) {
        Context context = activity.getApplicationContext();
        contextRef = new WeakReference<>(context);
        boolean audio = isAudioPlaying(context);
        Log.i(TvScripts.TAG, "bgplay: onPause enabled=" + enabled + " audio=" + audio);
        if (!enabled || !audio) return;
        keepRunning = true;
        TvScripts.evaluate("window.birdyBackgroundPlaySetActive && window.birdyBackgroundPlaySetActive(true);");
        lastAudioAt = System.currentTimeMillis();
        startService(context);
        handler.removeCallbacks(CHECK_AUDIO);
        handler.postDelayed(CHECK_AUDIO, CHECK_INTERVAL_MS);
    }

    /** Called at the start of CobaltActivity.onResume. */
    public static void onResume(Activity activity) {
        contextRef = new WeakReference<>(activity.getApplicationContext());
        if (keepRunning) stop();
        TvScripts.evaluate("window.birdyBackgroundPlaySetActive && window.birdyBackgroundPlaySetActive(false);");
        if (videoOffscreen) {
            videoOffscreen = false;
            handler.removeCallbacks(RELOAD_VIDEO);
            handler.postDelayed(RELOAD_VIDEO, RELOAD_DELAY_MS);
        }
    }

    /**
     * Called from VideoSurfaceView's surfaceDestroyed with the surface Cobalt is about to use
     * (null). Returns an off-screen surface instead while playing in the background.
     */
    public static Surface videoSurfaceFallback(Surface surface) {
        if (surface != null || !keepRunning) return surface;
        try {
            if (offscreenReader == null) offscreenReader = createOffscreenReader();
            Log.i(TvScripts.TAG, "bgplay: video now decodes off-screen");
            videoOffscreen = true;
            // Cobalt tears the video decoder down whenever the surface changes and does not build
            // a new one on its own; reloading the video builds it on the off-screen surface.
            handler.removeCallbacks(RELOAD_VIDEO);
            handler.postDelayed(RELOAD_VIDEO, RELOAD_DELAY_MS);
            return offscreenReader.getSurface();
        } catch (Throwable t) {
            Log.w(TvScripts.TAG, "bgplay: no off-screen surface: " + t);
            return surface;
        }
    }

    private static ImageReader createOffscreenReader() {
        ImageReader reader;
        if (Build.VERSION.SDK_INT >= 29) {
            reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 4,
                    HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE);
        } else {
            reader = ImageReader.newInstance(1920, 1080, ImageFormat.PRIVATE, 4);
        }
        HandlerThread thread = new HandlerThread("BirdyOffscreenVideo");
        thread.start();
        reader.setOnImageAvailableListener(r -> {
            try {
                Image image = r.acquireLatestImage();
                if (image != null) image.close();
            } catch (Throwable ignored) {
            }
        }, new Handler(thread.getLooper()));
        return reader;
    }

    private static final Runnable RELOAD_VIDEO = () -> TvScripts.evaluate(
            "window.birdyBackgroundPlayResume && window.birdyBackgroundPlayResume();");

    private static final Runnable CHECK_AUDIO = new Runnable() {
        @Override
        public void run() {
            if (!keepRunning) return;
            Context context = contextRef.get();
            long now = System.currentTimeMillis();
            if (context != null && isAudioPlaying(context)) lastAudioAt = now;
            if (now - lastAudioAt > SILENCE_LIMIT_MS) {
                Log.i(TvScripts.TAG, "bgplay: audio silent, stopping");
                stop();
                return;
            }
            handler.postDelayed(this, CHECK_INTERVAL_MS);
        }
    };

    private static boolean isAudioPlaying(Context context) {
        try {
            AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            return audio != null && audio.isMusicActive();
        } catch (Throwable t) {
            return false;
        }
    }

    private static Context appContext() {
        Context context = contextRef.get();
        if (context != null) return context;
        try {
            return (Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean savedEnabled() {
        Context context = appContext();
        return context != null
                && context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false);
    }

    private static void saveEnabled(boolean value) {
        Context context = appContext();
        if (context == null) return;
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", value).apply();
    }

    private static void stop() {
        keepRunning = false;
        handler.removeCallbacks(CHECK_AUDIO);
        Context context = contextRef.get();
        if (context == null) return;
        try {
            context.stopService(new Intent(context, BackgroundPlayService.class));
            Log.i(TvScripts.TAG, "bgplay: foreground service stopped");
        } catch (Throwable t) {
            Log.w(TvScripts.TAG, "bgplay: could not stop foreground service: " + t);
        }
    }

    private static void startService(Context context) {
        try {
            Intent intent = new Intent(context, BackgroundPlayService.class);
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
            else context.startService(intent);
            Log.i(TvScripts.TAG, "bgplay: foreground service started");
        } catch (Throwable t) {
            Log.w(TvScripts.TAG, "bgplay: could not start foreground service: " + t);
        }
    }
}
