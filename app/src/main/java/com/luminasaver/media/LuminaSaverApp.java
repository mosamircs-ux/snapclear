package com.luminasaver.media;

import android.app.Application;
import android.util.Log;

import com.yausername.ffmpeg.FFmpeg;
import com.yausername.youtubedl_android.YoutubeDL;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Application entry point for Lumina Saver.
 *
 * <p>On process start, this class initializes the on-device media engine on a
 * background thread: yt-dlp (via {@code youtubedl-android}) for link inspection and
 * downloads, and FFmpeg (via the {@code ffmpeg} module) for MP3 extraction. Starting
 * this work early means the first link analysis or download does not block on
 * extraction.
 *
 * <p>Readiness is published through static state. Callers that need the engine should
 * call {@link #awaitEngineReady(long)} instead of polling {@link #isEngineReady()}.
 */
public class LuminaSaverApp extends Application {
    private static final String TAG = "LuminaSaverApp";

    /** Released once initialization finishes, whether it succeeded or failed. */
    private static final CountDownLatch engineLatch = new CountDownLatch(1);
    private static volatile boolean engineReady = false;
    /** Message from the initialization failure, or {@code null} if none has occurred. */
    private static volatile String engineError = null;

    /**
     * Starts engine initialization on a dedicated background thread
     * ({@code LuminaEngineInit}) so that app startup is not delayed.
     */
    @Override
    public void onCreate() {
        super.onCreate();
        new Thread(() -> {
            try {
                YoutubeDL.getInstance().init(this);
                FFmpeg.getInstance().init(this);
                engineReady = true;
                Log.d(TAG, "On-device media engine & FFmpeg initialized successfully.");
            } catch (Exception e) {
                engineError = e.getMessage();
                Log.e(TAG, "Failed to initialize on-device engine: " + e.getMessage(), e);
            } finally {
                engineLatch.countDown();
            }
        }, "LuminaEngineInit").start();
    }

    /**
     * Returns whether yt-dlp and FFmpeg finished initializing successfully.
     *
     * @return {@code true} once the engine is ready; {@code false} while it is still
     *         initializing or if initialization failed
     */
    public static boolean isEngineReady() {
        return engineReady;
    }

    /**
     * Returns the error message from a failed engine initialization.
     *
     * @return the failure message, or {@code null} if initialization has not failed
     */
    public static String getEngineError() {
        return engineError;
    }

    /**
     * Blocks the calling thread until the engine is ready, the initialization attempt
     * finishes (successfully or not), or the timeout elapses. Must not be called on the
     * main thread.
     *
     * @param timeoutMs maximum time to wait, in milliseconds
     * @return {@code true} if the engine is ready, {@code false} otherwise
     */
    public static boolean awaitEngineReady(long timeoutMs) {
        if (engineReady) return true;
        try {
            engineLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return engineReady;
    }
}
