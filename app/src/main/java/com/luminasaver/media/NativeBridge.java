package com.luminasaver.media;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import com.yausername.youtubedl_android.YoutubeDL;
import com.yausername.youtubedl_android.YoutubeDLRequest;
import com.yausername.youtubedl_android.mapper.VideoInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * JavaScript bridge that implements all native functionality for the web UI.
 *
 * <p>Injected into the WebView as {@code window.LuminaNative}. Every
 * {@code @JavascriptInterface} method is invoked from app.js on a WebView background
 * thread, not the UI thread. Long-running work (link inspection and saving) runs on a
 * two-thread executor. Results are pushed back to the page by calling the global
 * callbacks listed in app.js via {@code evaluateJavascript}.
 *
 * <p>Supported save modes:
 * <ul>
 *   <li>{@code direct_file}: streams the original file over HTTP(S) (fast path for direct links).</li>
 *   <li>{@code audio}: yt-dlp extracts MP3 at 192K through FFmpeg.</li>
 *   <li>{@code video}: yt-dlp downloads at the requested height, or up to 1080p for "best", and merges to MP4.</li>
 * </ul>
 *
 * <p>YouTube hosts are rejected in both inspection and saving, to comply with Google Play policy.
 * Saved files go to {@code Downloads/LuminaSaver}. The library is stored in SharedPreferences.
 */
public class NativeBridge {

    private static final String TAG = "LuminaNativeBridge";
    private static final String PREFS_HISTORY = "LuminaSaverHistory";
    private static final String KEY_HISTORY_JSON = "items_json";
    private static final int MAX_HISTORY_ITEMS = 50;

    /** Callbacks from the bridge to the hosting activity. Implemented by {@link MainActivity}. */
    public interface HostCallback {
        void onThemeChanged(boolean isDark);
        void onDownloadCompletedForAd();
        boolean isPrivacyOptionsRequired();
        void openPrivacyOptionsForm();
    }

    private final Activity activity;
    private final WebView webView;
    private final HostCallback hostCallback;
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final SharedPreferences historyPrefs;

    public NativeBridge(Activity activity, WebView webView, HostCallback hostCallback) {
        this.activity = activity;
        this.webView = webView;
        this.hostCallback = hostCallback;
        this.historyPrefs = activity.getSharedPreferences(PREFS_HISTORY, Context.MODE_PRIVATE);
    }

    /**
     * Returns whether the on-device yt-dlp and FFmpeg engine has finished initializing.
     *
     * @return {@code true} if the engine is ready
     */
    @JavascriptInterface
    public boolean isEngineReady() {
        return LuminaSaverApp.isEngineReady();
    }

    /**
     * Returns the app version name for display on the Info tab.
     *
     * @return {@code BuildConfig.VERSION_NAME}
     */
    @JavascriptInterface
    public String getAppVersion() {
        return BuildConfig.VERSION_NAME;
    }

    /**
     * Returns whether the ad privacy options card should be shown (required for EEA and UK users).
     *
     * @return {@code true} if UMP requires a privacy options entry point
     */
    @JavascriptInterface
    public boolean isPrivacyOptionsRequired() {
        return hostCallback != null && hostCallback.isPrivacyOptionsRequired();
    }

    /** Opens the UMP privacy options form. */
    @JavascriptInterface
    public void openPrivacySettings() {
        if (hostCallback != null) {
            hostCallback.openPrivacyOptionsForm();
        }
    }

    /**
     * Syncs the status bar, navigation bar, and ad banner colors with the web theme.
     *
     * @param isDark {@code true} for the dark theme, {@code false} for the light theme
     */
    @JavascriptInterface
    public void setSystemTheme(boolean isDark) {
        if (hostCallback != null) {
            activity.runOnUiThread(() -> hostCallback.onThemeChanged(isDark));
        }
    }

    /**
     * Returns the trimmed text of the primary clipboard item.
     *
     * @return the clipboard text, or an empty string if it is unavailable or not text
     */
    @JavascriptInterface
    public String getClipboardText() {
        try {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null && cm.hasPrimaryClip()) {
                ClipData clip = cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence text = clip.getItemAt(0).coerceToText(activity);
                    if (text != null) {
                        return text.toString().trim();
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Clipboard read failed: " + e.getMessage());
        }
        return "";
    }

    /**
     * Returns the saved library as a JSON array string, newest first. Each entry has the
     * fields {@code id}, {@code title}, {@code filename}, {@code uri}, {@code mimeType},
     * {@code format}, {@code size}, and {@code timestamp}.
     *
     * @return JSON array text, or {@code "[]"} if the library is empty
     */
    @JavascriptInterface
    public String getDownloadHistory() {
        return historyPrefs.getString(KEY_HISTORY_JSON, "[]");
    }

    /** Clears the library list. Files already saved in Downloads are not deleted. */
    @JavascriptInterface
    public void clearDownloadHistory() {
        historyPrefs.edit().putString(KEY_HISTORY_JSON, "[]").apply();
    }

    /**
     * Opens a saved file with a chooser using {@code ACTION_VIEW}.
     *
     * @param uriString the URI recorded when the file was saved; an empty value shows a hint toast
     * @param mimeType  the MIME type, or {@code null} to fall back to {@code *}/any type
     */
    @JavascriptInterface
    public void openSavedMedia(String uriString, String mimeType) {
        activity.runOnUiThread(() -> {
            try {
                if (uriString == null || uriString.isEmpty()) {
                    Toast.makeText(activity, "File saved in Downloads folder", Toast.LENGTH_SHORT).show();
                    return;
                }
                Intent intent = new Intent(Intent.ACTION_VIEW);
                intent.setDataAndType(Uri.parse(uriString), mimeType != null && !mimeType.isEmpty() ? mimeType : "*/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(Intent.createChooser(intent, "Open with"));
            } catch (Exception e) {
                Toast.makeText(activity, "Open your Downloads folder to view this file", Toast.LENGTH_SHORT).show();
            }
        });
    }

    /**
     * Shares a saved file with a chooser using {@code ACTION_SEND}.
     *
     * @param uriString the URI recorded when the file was saved; an empty value does nothing
     * @param mimeType  the MIME type, or {@code null} to fall back to {@code *}/any type
     */
    @JavascriptInterface
    public void shareSavedMedia(String uriString, String mimeType) {
        activity.runOnUiThread(() -> {
            try {
                if (uriString == null || uriString.isEmpty()) return;
                Intent share = new Intent(Intent.ACTION_SEND);
                share.setType(mimeType != null && !mimeType.isEmpty() ? mimeType : "*/*");
                share.putExtra(Intent.EXTRA_STREAM, Uri.parse(uriString));
                share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                activity.startActivity(Intent.createChooser(share, "Share media"));
            } catch (Exception e) {
                Toast.makeText(activity, "Unable to share file", Toast.LENGTH_SHORT).show();
            }
        });
    }

    /**
     * Validates a link and resolves its metadata and the output options to show.
     *
     * <p>Steps: validate the http(s) scheme, block YouTube hosts, and for direct media file
     * extensions try a HEAD request first. Otherwise wait up to 45 seconds for the engine and
     * call yt-dlp's {@code getInfo}. The result goes to {@code window.renderVideoData}, and
     * failures go to {@code window.showAlert}.
     *
     * @param url  the link pasted or shared by the user
     * @param lang {@code "ar"} for Arabic messages; any other value gives English
     */
    @JavascriptInterface
    public void inspectUrl(String url, String lang) {
        final boolean isAr = "ar".equalsIgnoreCase(lang);
        if (url == null || url.trim().isEmpty()) {
            sendErrorToWeb(isAr ? "يرجى إدخال رابط وسائط صالح." : "Please enter a valid media link.");
            return;
        }

        final String trimmedUrl = url.trim();
        if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
            sendErrorToWeb(isAr ? "يجب أن يبدأ الرابط بـ https:// أو http://" : "Link must start with https:// or http://");
            return;
        }

        // Play Store policy compliance: strictly block YouTube URLs
        if (isBlockedPlatformUrl(trimmedUrl)) {
            sendErrorToWeb(isAr
                    ? "تنزيل محتوى يوتيوب غير مدعوم التزاماً بسياسات Google Play وحقوق الملكية."
                    : "YouTube links are not supported in compliance with Google Play policies.");
            return;
        }

        executor.execute(() -> {
            // Fast path for direct media file links (.mp4, .mp3, .webm, .m4a, .wav, etc.)
            if (isDirectMediaUrl(trimmedUrl)) {
                JSONObject directInfo = inspectDirectMediaUrl(trimmedUrl, isAr);
                if (directInfo != null) {
                    sendInspectResultToWeb(directInfo.toString());
                    return;
                }
            }

            // Wait for on-device engine readiness (avoids first-launch race condition)
            if (!LuminaSaverApp.awaitEngineReady(45_000L)) {
                sendErrorToWeb(isAr
                        ? "المحرك الداخلي لا يزال قيد التهيئة. حاول مرة أخرى بعد ثوانٍ."
                        : "On-device media engine is still initializing. Please try again shortly.");
                return;
            }

            try {
                Log.d(TAG, "Inspecting public media URL: " + trimmedUrl);
                YoutubeDLRequest request = new YoutubeDLRequest(trimmedUrl);
                request.addOption("--no-warnings");
                request.addOption("--no-playlist");

                VideoInfo info = YoutubeDL.getInstance().getInfo(request);
                if (info == null) {
                    sendErrorToWeb(isAr
                            ? "تعذر قراءة بيانات الرابط. تأكد أن الرابط عام ومتاح."
                            : "Could not read media details. Make sure the link is public and accessible.");
                    return;
                }

                JSONObject result = new JSONObject();
                result.put("title", info.getTitle() != null && !info.getTitle().isEmpty()
                        ? info.getTitle()
                        : (isAr ? "ملف وسائط" : "Media File"));
                result.put("thumbnail", info.getThumbnail() != null ? info.getThumbnail() : "");
                result.put("duration", formatDuration(info.getDuration()));
                result.put("uploader", info.getUploader() != null && !info.getUploader().isEmpty()
                        ? info.getUploader()
                        : extractHostName(trimmedUrl));
                result.put("platform", extractHostName(trimmedUrl));
                result.put("url", trimmedUrl);

                JSONArray options = new JSONArray();

                JSONObject bestOpt = new JSONObject();
                bestOpt.put("id", "video-best");
                bestOpt.put("type", "video");
                bestOpt.put("quality", "best");
                bestOpt.put("label", isAr ? "أعلى جودة متوافقة (HD MP4)" : "Best Compatible HD (MP4)");
                bestOpt.put("badge", isAr ? "موصى به" : "Recommended");
                bestOpt.put("ext", "mp4");
                options.put(bestOpt);

                JSONObject hd720 = new JSONObject();
                hd720.put("id", "video-720");
                hd720.put("type", "video");
                hd720.put("quality", "720");
                hd720.put("label", isAr ? "فيديو 720p HD" : "720p HD Video");
                hd720.put("badge", "720p");
                hd720.put("ext", "mp4");
                options.put(hd720);

                JSONObject sd480 = new JSONObject();
                sd480.put("id", "video-480");
                sd480.put("type", "video");
                sd480.put("quality", "480");
                sd480.put("label", isAr ? "فيديو 480p موفر للبيانات" : "480p Data Saver");
                sd480.put("badge", "480p");
                sd480.put("ext", "mp4");
                options.put(sd480);

                JSONObject mp3Opt = new JSONObject();
                mp3Opt.put("id", "mp3-best");
                mp3Opt.put("type", "audio");
                mp3Opt.put("quality", "mp3");
                mp3Opt.put("label", isAr ? "استخراج صوت MP3 نقي" : "Extract MP3 Audio (192kbps)");
                mp3Opt.put("badge", "FFmpeg MP3");
                mp3Opt.put("ext", "mp3");
                options.put(mp3Opt);

                result.put("options", options);
                sendInspectResultToWeb(result.toString());

            } catch (Exception e) {
                Log.e(TAG, "Inspect failed: " + e.getMessage(), e);
                sendErrorToWeb(isAr
                        ? "تعذر تحليل الرابط: تأكد أنه رابط وسائط عام مدعوم."
                        : "Unable to analyze this link. Please verify it is a supported public media URL.");
            }
        });
    }

    /**
     * Starts a save job on the background executor. Progress goes to
     * {@code window.updateNativeProgress}. Success goes to {@code window.onNativeDownloadReady}
     * after the entry is recorded in the library. Failure goes to {@code window.onNativeDownloadFailed}.
     *
     * @param url        the media link to save
     * @param formatType {@code "direct_file"}, {@code "audio"}, or {@code "video"}
     * @param quality    for video, {@code "best"} or a maximum height such as {@code "720"}; ignored otherwise
     * @param titleHint  preferred base name for the saved file and its library title
     * @param lang       {@code "ar"} for Arabic messages; any other value gives English
     */
    @JavascriptInterface
    public void startDownload(String url, String formatType, String quality, String titleHint, String lang) {
        final boolean isAr = "ar".equalsIgnoreCase(lang);
        if (url == null || url.trim().isEmpty()) {
            sendDownloadFailed(isAr ? "الرابط غير صالح." : "Invalid media link.");
            return;
        }
        final String trimmedUrl = url.trim();
        if (isBlockedPlatformUrl(trimmedUrl)) {
            sendDownloadFailed(isAr
                    ? "تنزيل محتوى يوتيوب غير مدعوم التزاماً بسياسات Google Play."
                    : "YouTube links are not supported in compliance with Google Play policies.");
            return;
        }

        executor.execute(() -> {
            try {
                // Fast direct HTTP download when saving original direct file (no transcode needed)
                if ("direct_file".equals(formatType)) {
                    downloadDirectFile(trimmedUrl, quality, titleHint, isAr);
                    return;
                }

                if (!LuminaSaverApp.awaitEngineReady(45_000L)) {
                    sendDownloadFailed(isAr
                            ? "المحرك الداخلي غير جاهز بعد. يرجى المحاولة مجدداً."
                            : "Media engine is still initializing. Please retry in a moment.");
                    return;
                }

                String taskId = "lumina_" + System.currentTimeMillis();
                File tempDir = new File(activity.getCacheDir(), taskId);
                tempDir.mkdirs();

                updateDownloadProgress(10, isAr ? "جاري تحضير المحرك المدمج..." : "Preparing on-device engine...");

                YoutubeDLRequest request = new YoutubeDLRequest(trimmedUrl);
                request.addOption("-o", new File(tempDir, "%(title).60s.%(ext)s").getAbsolutePath());
                request.addOption("--no-playlist");

                boolean isAudio = "audio".equals(formatType);
                if (isAudio) {
                    request.addOption("-x");
                    request.addOption("--audio-format", "mp3");
                    request.addOption("--audio-quality", "192K");
                } else {
                    if ("best".equals(quality)) {
                        request.addOption("-f", "bestvideo[vcodec^=avc1][height<=1080]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/best[height<=1080]/best");
                    } else {
                        try {
                            int h = Integer.parseInt(quality);
                            request.addOption("-f", "bestvideo[vcodec^=avc1][height<=" + h + "]+bestaudio[ext=m4a]/bestvideo[height<=" + h + "]+bestaudio/best[height<=" + h + "]/best");
                        } catch (Exception ex) {
                            request.addOption("-f", "bestvideo[vcodec^=avc1]+bestaudio/best");
                        }
                    }
                    request.addOption("--merge-output-format", "mp4");
                }

                YoutubeDL.getInstance().execute(request, taskId, (progress, etaInSeconds, line) -> {
                    if (progress != null) {
                        int p = Math.max(10, Math.min(96, progress.intValue()));
                        updateDownloadProgress(p, isAr
                                ? "جاري الحفظ المباشر (" + p + "%)"
                                : "Saving on-device (" + p + "%)");
                    }
                    return kotlin.Unit.INSTANCE;
                });

                updateDownloadProgress(98, isAr ? "جاري الحفظ في مجلد التنزيلات..." : "Saving to Downloads gallery...");

                File[] files = tempDir.listFiles();
                if (files != null && files.length > 0) {
                    File producedFile = files[0];
                    String targetName = sanitizeFileName(producedFile.getName(), isAudio ? ".mp3" : ".mp4");
                    long sizeBytes = producedFile.length();
                    String mimeType = isAudio ? "audio/mpeg" : "video/mp4";

                    Uri savedUri = saveToPublicDownloads(producedFile, targetName, mimeType);
                    cleanupDir(tempDir);

                    if (savedUri != null) {
                        recordHistoryItem(titleHint != null && !titleHint.isEmpty() ? titleHint : targetName,
                                targetName, savedUri.toString(), mimeType, isAudio ? "MP3" : "MP4", sizeBytes);
                        notifyDownloadComplete(targetName, savedUri.toString(), mimeType, isAr);
                    } else {
                        sendDownloadFailed(isAr ? "تعذر حفظ الملف في مجلد التنزيلات." : "Could not save file to Downloads.");
                    }
                } else {
                    cleanupDir(tempDir);
                    sendDownloadFailed(isAr ? "لم يتم العثور على الملف بعد المعالجة." : "Output file was not produced.");
                }

            } catch (Exception e) {
                Log.e(TAG, "Download failed: " + e.getMessage(), e);
                sendDownloadFailed(isAr ? "فشل الحفظ: " + e.getMessage() : "Save failed: " + e.getMessage());
            }
        });
    }

    /**
     * Sends a HEAD request to confirm that a direct media file is reachable, and reads its
     * size and extension. This is the fast path for direct links that skips yt-dlp.
     *
     * @param url the direct file URL
     * @param isAr whether to build Arabic labels
     * @return the inspection result in the same shape as {@link #inspectUrl}, or {@code null}
     *         on HTTP 400 and above or on any error, so the caller falls back to yt-dlp
     */
    private JSONObject inspectDirectMediaUrl(String url, boolean isAr) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) LuminaSaver/1.0");

            int code = conn.getResponseCode();
            long length = conn.getContentLengthLong();
            String contentType = conn.getContentType();
            conn.disconnect();

            if (code >= 400) return null;

            Uri uri = Uri.parse(url);
            String lastSeg = uri.getLastPathSegment();
            if (lastSeg == null || lastSeg.isEmpty()) lastSeg = "media_file.mp4";
            String lower = lastSeg.toLowerCase(Locale.US);
            boolean isAudioFile = lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".wav") || lower.endsWith(".ogg") || lower.endsWith(".aac");
            String ext = getExtension(lower, isAudioFile ? "mp3" : "mp4");
            String sizeLabel = length > 0 ? formatBytes(length) : (isAr ? "رابط مباشر" : "Direct Link");

            JSONObject result = new JSONObject();
            result.put("title", lastSeg);
            result.put("thumbnail", "");
            result.put("duration", sizeLabel);
            result.put("uploader", extractHostName(url));
            result.put("platform", isAr ? "ملف وسائط مباشر" : "Direct Media");
            result.put("url", url);

            JSONArray options = new JSONArray();

            JSONObject orig = new JSONObject();
            orig.put("id", "direct-original");
            orig.put("type", "direct_file");
            orig.put("quality", ext);
            orig.put("label", isAr ? "حفظ الملف الأصلي (" + ext.toUpperCase(Locale.US) + ")" : "Save Original File (" + ext.toUpperCase(Locale.US) + ")");
            orig.put("badge", sizeLabel);
            orig.put("ext", ext);
            options.put(orig);

            if (!isAudioFile) {
                JSONObject audioOpt = new JSONObject();
                audioOpt.put("id", "direct-mp3");
                audioOpt.put("type", "audio");
                audioOpt.put("quality", "mp3");
                audioOpt.put("label", isAr ? "استخراج صوت MP3 عبر FFmpeg" : "Extract MP3 Audio (FFmpeg)");
                audioOpt.put("badge", "192kbps MP3");
                audioOpt.put("ext", "mp3");
                options.put(audioOpt);
            }

            result.put("options", options);
            return result;
        } catch (Exception e) {
            Log.w(TAG, "Direct HEAD inspect failed, falling back: " + e.getMessage());
            return null;
        }
    }

    /**
     * Streams a direct file to the app cache, reporting progress from 12% to 96%, then copies
     * it to Downloads through {@link #saveToPublicDownloads}. The cache copy is deleted in {@code finally}.
     *
     * @param directUrl the file URL
     * @param ext       the file extension, without the leading dot
     * @param titleHint preferred base name for the saved file
     * @param isAr      whether to build Arabic messages
     */
    private void downloadDirectFile(String directUrl, String ext, String titleHint, boolean isAr) {
        File tempFile = null;
        try {
            updateDownloadProgress(12, isAr ? "جاري الاتصال المباشر بالملف..." : "Connecting to media file...");
            HttpURLConnection conn = (HttpURLConnection) new URL(directUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) LuminaSaver/1.0");
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(25_000);

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                sendDownloadFailed(isAr ? "تعذر الوصول للملف (كود " + code + ")" : "Could not reach media file (HTTP " + code + ")");
                return;
            }

            long totalLength = conn.getContentLengthLong();
            String safeExt = (ext != null && !ext.isEmpty()) ? "." + ext.replace(".", "") : ".mp4";
            String baseTitle = (titleHint != null && !titleHint.isEmpty()) ? titleHint : ("Lumina_" + System.currentTimeMillis());
            String finalName = sanitizeFileName(baseTitle, safeExt);
            String mimeType = guessMimeFromExt(safeExt);

            tempFile = new File(activity.getCacheDir(), "direct_" + System.currentTimeMillis() + safeExt);
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(tempFile)) {
                byte[] buf = new byte[16384];
                int read;
                long downloaded = 0;
                int lastPct = 12;
                while ((read = in.read(buf)) != -1) {
                    out.write(buf, 0, read);
                    downloaded += read;
                    if (totalLength > 0) {
                        int pct = (int) ((downloaded * 82) / totalLength) + 12;
                        if (pct > lastPct && pct <= 96) {
                            lastPct = pct;
                            updateDownloadProgress(pct, isAr ? "جاري التنزيل (" + pct + "%)" : "Downloading (" + pct + "%)");
                        }
                    }
                }
                out.flush();
            }

            updateDownloadProgress(98, isAr ? "جاري الحفظ في التنزيلات..." : "Saving to Downloads...");
            long sizeBytes = tempFile.length();
            Uri savedUri = saveToPublicDownloads(tempFile, finalName, mimeType);
            if (savedUri != null) {
                recordHistoryItem(baseTitle, finalName, savedUri.toString(), mimeType,
                        safeExt.replace(".", "").toUpperCase(Locale.US), sizeBytes);
                notifyDownloadComplete(finalName, savedUri.toString(), mimeType, isAr);
            } else {
                sendDownloadFailed(isAr ? "تعذر حفظ الملف." : "Failed to save file.");
            }
        } catch (Exception e) {
            Log.e(TAG, "Direct download failed: " + e.getMessage(), e);
            sendDownloadFailed(isAr ? "فشل التنزيل: " + e.getMessage() : "Download failed: " + e.getMessage());
        } finally {
            if (tempFile != null && tempFile.exists()) {
                tempFile.delete();
            }
        }
    }

    /**
     * Copies a file into the public {@code Downloads/LuminaSaver} folder.
     *
     * <p>On Android 10 and later (API 29+), the file goes through {@code MediaStore} with
     * {@code IS_PENDING} set during the copy. On Android 7 to 9 (API 24 to 28), the file is
     * written directly to the legacy external storage path and then scanned.
     *
     * @param sourceFile  the completed file in the app cache
     * @param displayName the file name to use in Downloads
     * @param mimeType    the MIME type to record
     * @return the URI of the saved file, or {@code null} if the copy failed
     */
    private Uri saveToPublicDownloads(File sourceFile, String displayName, String mimeType) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                ContentResolver resolver = activity.getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, displayName);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LuminaSaver");
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);

                Uri itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (itemUri != null) {
                    try (InputStream in = new FileInputStream(sourceFile);
                         OutputStream out = resolver.openOutputStream(itemUri)) {
                        if (out == null) return null;
                        byte[] buf = new byte[16384];
                        int len;
                        while ((len = in.read(buf)) > 0) {
                            out.write(buf, 0, len);
                        }
                        out.flush();
                    }
                    values.clear();
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    resolver.update(itemUri, values, null, null);
                    return itemUri;
                }
            } catch (Exception e) {
                Log.e(TAG, "MediaStore save error: " + e.getMessage(), e);
            }
        }

        // Legacy fallback for Android 7–9 (API 24–28)
        try {
            File downloadDir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "LuminaSaver");
            if (!downloadDir.exists()) downloadDir.mkdirs();
            File dest = new File(downloadDir, displayName);
            try (InputStream in = new FileInputStream(sourceFile);
                 OutputStream out = new FileOutputStream(dest)) {
                byte[] buf = new byte[16384];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                out.flush();
            }
            MediaScannerConnection.scanFile(activity, new String[]{dest.getAbsolutePath()}, new String[]{mimeType}, null);
            return Uri.fromFile(dest);
        } catch (Exception e) {
            Log.e(TAG, "Legacy file save error: " + e.getMessage(), e);
        }
        return null;
    }

    /**
     * Adds a completed save to the top of the library. The list is capped at
     * {@link #MAX_HISTORY_ITEMS}, and older entries are dropped.
     *
     * @param title     the display title
     * @param filename  the saved file name
     * @param uri       the URI string of the saved file
     * @param mimeType  the MIME type
     * @param format    a short label such as {@code "MP4"} or {@code "MP3"}
     * @param sizeBytes the file size in bytes
     */
    private void recordHistoryItem(String title, String filename, String uri, String mimeType, String format, long sizeBytes) {
        try {
            JSONArray arr = new JSONArray(historyPrefs.getString(KEY_HISTORY_JSON, "[]"));
            JSONObject item = new JSONObject();
            item.put("id", String.valueOf(System.currentTimeMillis()));
            item.put("title", title);
            item.put("filename", filename);
            item.put("uri", uri);
            item.put("mimeType", mimeType);
            item.put("format", format);
            item.put("size", formatBytes(sizeBytes));
            item.put("timestamp", System.currentTimeMillis());

            JSONArray updated = new JSONArray();
            updated.put(item);
            for (int i = 0; i < Math.min(arr.length(), MAX_HISTORY_ITEMS - 1); i++) {
                updated.put(arr.get(i));
            }
            historyPrefs.edit().putString(KEY_HISTORY_JSON, updated.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "Failed to update download history: " + e.getMessage());
        }
    }

    /**
     * Returns whether the URL points to a YouTube host. These hosts are blocked for both
     * inspection and saving, to comply with Google Play policy. Subdomains are blocked too.
     *
     * @param url the URL to check
     * @return {@code true} if the host is youtube.com, youtu.be, youtube-nocookie.com, or youtubekids.com
     */
    private boolean isBlockedPlatformUrl(String url) {
        try {
            String host = new URI(url).getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.US);
            return host.equals("youtube.com") || host.endsWith(".youtube.com")
                    || host.equals("youtu.be") || host.endsWith(".youtu.be")
                    || host.equals("youtube-nocookie.com") || host.endsWith(".youtube-nocookie.com")
                    || host.equals("youtubekids.com") || host.endsWith(".youtubekids.com");
        } catch (Exception e) {
            String lower = url.toLowerCase(Locale.US);
            return lower.contains("youtube.com") || lower.contains("youtu.be");
        }
    }

    /**
     * Returns whether the URL path ends with a known audio or video extension.
     *
     * @param url the URL to check
     * @return {@code true} for direct media file links
     */
    private boolean isDirectMediaUrl(String url) {
        try {
            String path = new URI(url).getPath();
            if (path == null) return false;
            String lower = path.toLowerCase(Locale.US);
            return lower.endsWith(".mp4") || lower.endsWith(".webm") || lower.endsWith(".mov")
                    || lower.endsWith(".m4v") || lower.endsWith(".mp3") || lower.endsWith(".m4a")
                    || lower.endsWith(".wav") || lower.endsWith(".ogg") || lower.endsWith(".aac");
        } catch (Exception e) {
            return false;
        }
    }

    private String extractHostName(String url) {
        try {
            String host = new URI(url).getHost();
            if (host != null) {
                return host.startsWith("www.") ? host.substring(4) : host;
            }
        } catch (Exception ignored) {}
        return "Web";
    }

    /**
     * Makes a name safe for the file system. Characters that are illegal in file names are
     * replaced with underscores. If the name is empty, a timestamped name is used. If the
     * name has no extension, {@code fallbackExt} is appended.
     *
     * @param raw         the name to clean
     * @param fallbackExt the extension to add when none is present, including the dot
     * @return the cleaned file name
     */
    private String sanitizeFileName(String raw, String fallbackExt) {
        String cleaned = raw.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (cleaned.isEmpty()) {
            cleaned = "Lumina_" + System.currentTimeMillis() + fallbackExt;
        } else if (!cleaned.contains(".")) {
            cleaned = cleaned + fallbackExt;
        }
        return cleaned;
    }

    private String getExtension(String lowerName, String fallback) {
        int idx = lowerName.lastIndexOf('.');
        if (idx > 0 && idx < lowerName.length() - 1) {
            return lowerName.substring(idx + 1);
        }
        return fallback;
    }

    private String guessMimeFromExt(String ext) {
        String lower = ext.toLowerCase(Locale.US);
        if (lower.endsWith("mp3")) return "audio/mpeg";
        if (lower.endsWith("m4a") || lower.endsWith("aac")) return "audio/mp4";
        if (lower.endsWith("wav")) return "audio/wav";
        if (lower.endsWith("ogg")) return "audio/ogg";
        if (lower.endsWith("webm")) return "video/webm";
        if (lower.endsWith("mov")) return "video/quicktime";
        return "video/mp4";
    }

    private String formatBytes(long bytes) {
        if (bytes <= 0) return "";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb);
        double mb = kb / 1024.0;
        return String.format(Locale.US, "%.1f MB", mb);
    }

    private String formatDuration(long seconds) {
        if (seconds <= 0) return "--:--";
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        if (h > 0) return String.format(Locale.US, "%02d:%02d:%02d", h, m, s);
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private void cleanupDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File f : children) {
                f.delete();
            }
        }
        dir.delete();
    }

    /** Passes an inspection result to {@code window.renderVideoData} on the UI thread. */
    private void sendInspectResultToWeb(String jsonString) {
        activity.runOnUiThread(() ->
                webView.evaluateJavascript("window.renderVideoData && window.renderVideoData(" + jsonString + ");", null));
    }

    private void sendErrorToWeb(String msg) {
        activity.runOnUiThread(() ->
                webView.evaluateJavascript("window.showAlert && window.showAlert(" + JSONObject.quote(msg) + ");", null));
    }

    private void updateDownloadProgress(int percent, String statusText) {
        activity.runOnUiThread(() ->
                webView.evaluateJavascript(
                        "window.updateNativeProgress && window.updateNativeProgress(" + percent + ", " + JSONObject.quote(statusText) + ");",
                        null));
    }

    /**
     * Shows a confirmation toast, calls {@code window.onNativeDownloadReady}, and tells the host
     * that a save finished so the ad layer can react. Runs on the UI thread.
     */
    private void notifyDownloadComplete(String filename, String uriString, String mimeType, boolean isAr) {
        activity.runOnUiThread(() -> {
            Toast.makeText(activity,
                    (isAr ? "تم الحفظ في التنزيلات: " : "Saved to Downloads: ") + filename,
                    Toast.LENGTH_SHORT).show();
            webView.evaluateJavascript(
                    "window.onNativeDownloadReady && window.onNativeDownloadReady("
                            + JSONObject.quote(filename) + ", "
                            + JSONObject.quote(uriString) + ", "
                            + JSONObject.quote(mimeType) + ");",
                    null);
            if (hostCallback != null) {
                hostCallback.onDownloadCompletedForAd();
            }
        });
    }

    private void sendDownloadFailed(String error) {
        activity.runOnUiThread(() ->
                webView.evaluateJavascript("window.onNativeDownloadFailed && window.onNativeDownloadFailed(" + JSONObject.quote(error) + ");", null));
    }

    /**
     * Stops the download executor and interrupts running jobs. Called from
     * {@code MainActivity.onDestroy()}.
     */
    public void shutdown() {
        executor.shutdownNow();
    }
}
