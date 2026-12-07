package com.luminasaver.media;

import android.annotation.SuppressLint;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-screen host for the Lumina Saver UI.
 *
 * <p>Hosts a full-screen {@link WebView} that loads the bundled web UI from
 * {@code assets/www/index.html}, and exposes a {@link NativeBridge} to that page as
 * {@code window.LuminaNative}. This activity also handles:
 * <ul>
 *   <li>Edge-to-edge insets so system bars never overlap the UI or the ad banner.</li>
 *   <li>Syncing the system bar and ad banner colors with the web theme.</li>
 *   <li>Back navigation through WebView history.</li>
 *   <li>Opening non-file links in the external browser.</li>
 *   <li>Handling {@code ACTION_SEND} share intents that contain a media URL.</li>
 *   <li>Forwarding lifecycle events to {@link AdManager}.</li>
 * </ul>
 */
public class MainActivity extends AppCompatActivity implements NativeBridge.HostCallback {

    private LinearLayout rootContainer;
    private WebView webView;
    private FrameLayout adBannerContainer;
    private NativeBridge nativeBridge;
    private AdManager adManager;

    private static final String INDEX_URL = "file:///android_asset/www/index.html";

    /**
     * Builds the UI and WebView, registers the {@code LuminaNative} JavaScript bridge,
     * starts ad consent and initialization, then processes any incoming share intent.
     *
     * @param savedInstanceState the previously saved state, or {@code null}
     */
    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        rootContainer = findViewById(R.id.root_container);
        webView = findViewById(R.id.main_webview);
        adBannerContainer = findViewById(R.id.ad_banner_container);

        // Apply Edge-to-Edge system bar insets so status bar & nav bar never overlap UI or ads
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        applySystemBarTheme(true);

        // Configure WebView
        webView.setBackgroundColor(Color.parseColor("#060B14"));
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setVerticalScrollBarEnabled(false);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);

        nativeBridge = new NativeBridge(this, webView, this);
        webView.addJavascriptInterface(nativeBridge, "LuminaNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return false;
                String scheme = uri.getScheme();
                if ("file".equals(scheme)) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    return true;
                } catch (Exception e) {
                    return true;
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                // Only ignore sub-resource errors (e.g., offline thumbnails); never show legacy server dialog
                super.onReceivedError(view, request, error);
            }
        });

        webView.setWebChromeClient(new WebChromeClient());

        // Modern predictive-back handling
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });

        // Initialize Google UMP Consent + AdMob Banner & Interstitial
        adManager = new AdManager(this, adBannerContainer);
        adManager.initialize();

        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    /**
     * Routes an {@code ACTION_SEND} share intent that contains a media URL.
     *
     * <p>If the web UI is already loaded, the URL is passed to {@code window.handleExternalUrl}.
     * Otherwise the index page is loaded with a {@code shared_url} query parameter, which
     * {@code app.js} reads on startup. Intents without a URL leave the current page unchanged.
     *
     * @param intent the incoming intent, which may be {@code null}
     */
    private void handleIncomingIntent(Intent intent) {
        String targetUrl = INDEX_URL;

        if (intent != null && Intent.ACTION_SEND.equals(intent.getAction())) {
            String sharedText = intent.getStringExtra(Intent.EXTRA_TEXT);
            if (sharedText == null) {
                CharSequence subj = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
                if (subj != null) sharedText = subj.toString();
            }
            String extractedUrl = extractUrl(sharedText);
            if (extractedUrl != null) {
                if (webView.getUrl() != null && webView.getUrl().startsWith("file:///android_asset")) {
                    webView.evaluateJavascript(
                            "window.handleExternalUrl && window.handleExternalUrl(" + JSONObject.quote(extractedUrl) + ");",
                            null);
                    return;
                }
                targetUrl = INDEX_URL + "?shared_url=" + Uri.encode(extractedUrl);
            }
        }

        if (webView.getUrl() == null) {
            webView.loadUrl(targetUrl);
        } else if (!targetUrl.equals(INDEX_URL)) {
            webView.loadUrl(targetUrl);
        }
    }

    /**
     * Returns the first {@code http://} or {@code https://} URL found in the text.
     *
     * @param text the shared text, which may be {@code null}
     * @return the first matching URL, or {@code null} if none is found
     */
    private String extractUrl(String text) {
        if (text == null) return null;
        Pattern pattern = Pattern.compile("(https?://[\\w\\d:#@%/;$()~_?\\+-=\\\\\\.&]+)");
        Matcher matcher = pattern.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Applies the dark or light palette to the root container, the WebView, the ad banner
     * area, and the status and navigation bar icons.
     *
     * @param isDark {@code true} for the dark theme, {@code false} for the light theme
     */
    private void applySystemBarTheme(boolean isDark) {
        int bgColor = Color.parseColor(isDark ? "#060B14" : "#F4F7FA");
        if (rootContainer != null) rootContainer.setBackgroundColor(bgColor);
        if (webView != null) webView.setBackgroundColor(bgColor);
        if (adManager != null) adManager.updateBannerBackground(isDark);

        WindowInsetsControllerCompat controller = ViewCompat.getWindowInsetsController(getWindow().getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(!isDark);
            controller.setAppearanceLightNavigationBars(!isDark);
        }
    }

    /**
     * Called by {@link NativeBridge} when the web UI switches theme.
     *
     * @param isDark {@code true} for the dark theme, {@code false} for the light theme
     */
    @Override
    public void onThemeChanged(boolean isDark) {
        applySystemBarTheme(isDark);
    }

    /**
     * Notifies the ad layer that a save finished, so a frequency-capped interstitial
     * can be shown.
     */
    @Override
    public void onDownloadCompletedForAd() {
        if (adManager != null) {
            adManager.onDownloadCompleted();
        }
    }

    /**
     * Reports whether the UMP privacy options entry point must be offered (for example, to
     * EEA and UK users). The web UI uses this to show the "Manage Ad Consent" card.
     *
     * @return {@code true} if a privacy options form is required
     */
    @Override
    public boolean isPrivacyOptionsRequired() {
        return adManager != null && adManager.isPrivacyOptionsRequired();
    }

    /** Opens the UMP privacy options form so the user can change ad consent. */
    @Override
    public void openPrivacyOptionsForm() {
        if (adManager != null) {
            adManager.showPrivacyOptionsForm();
        }
    }

    /** Resumes the banner ad when the activity returns to the foreground. */
    @Override
    protected void onResume() {
        super.onResume();
        if (adManager != null) adManager.onResume();
    }

    /** Pauses the banner ad when the activity leaves the foreground. */
    @Override
    protected void onPause() {
        if (adManager != null) adManager.onPause();
        super.onPause();
    }

    /**
     * Releases the ad views, shuts down the native bridge's executor, and destroys the
     * WebView so its resources are freed.
     */
    @Override
    protected void onDestroy() {
        if (adManager != null) adManager.onDestroy();
        if (nativeBridge != null) nativeBridge.shutdown();
        if (webView != null) {
            webView.removeJavascriptInterface("LuminaNative");
            webView.destroy();
        }
        super.onDestroy();
    }
}
