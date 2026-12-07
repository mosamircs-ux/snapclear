# Lumina Saver: Personal Media Saver & Audio Extractor

**Package ID:** `com.luminasaver.saver`
**Namespace:** `com.luminasaver.media`
**Version:** 1.0.1 (versionCode 2)
**Compile / Target SDK:** Android 16 (API 36) • **Min SDK:** Android 7.0 (API 24)
**Language:** Java 17 (app logic) + vanilla HTML/CSS/JS (UI)

Lumina Saver is a standalone, on-device Android media saver and audio extractor from the Lumina utility suite. Downloads and MP3 conversion run entirely on the phone. Files are saved to the public `Downloads/LuminaSaver` folder.

## Features

- **On-device engine:** Direct file downloads, plus yt-dlp for public media links and embedded FFmpeg for 192 kbps MP3 extraction. No external server is needed.
- **Play-policy compliance:** YouTube hosts are blocked for both inspection and saving.
- **Bilingual UI:** English (LTR) and Arabic (RTL), with a dark (Obsidian) and a light (Crisp) theme.
- **Native integration:** Clipboard paste, Android share-sheet input, and Open/Share for saved files.
- **Library tab:** Stores the last 50 saves, with Open, Share, and Clear actions.
- **Ads and consent:** Google AdMob adaptive banner and a frequency-capped interstitial (at most one per 90 seconds, shown after a completed save). Google UMP handles GDPR/EEA consent and exposes a privacy options form.

## Architecture

The app is a single activity with a full-screen WebView. The UI is plain web code bundled in `assets/`. Native capabilities are reached through a JavaScript bridge.

```
                ┌──────────────────────────── Android process ─────────────────────────────┐
 Share intent → │ MainActivity ── WebView (assets/www/index.html + app.js + style.css)     │
 Clipboard  →   │      │              │  window.LuminaNative.*  (JS → native)             │
                │      │              ▼                                                    │
                │      │         NativeBridge ──► YoutubeDL / FFmpeg (youtubedl-android)   │
                │      │              │          ──► MediaStore / Downloads/LuminaSaver    │
                │      │              │          ──► SharedPreferences (library)           │
                │      │              ▼  window.renderVideoData(), showAlert(),            │
                │      │                 updateNativeProgress(), onNativeDownload*()       │
                │      ▼  (native → JS callbacks via evaluateJavascript)                   │
                │  AdManager ── UMP consent, AdMob banner + interstitial                   │
                │  LuminaSaverApp ── starts engine init on a background thread at launch    │
                └──────────────────────────────────────────────────────────────────────────┘
```

### Save flow

1. The user pastes or shares a link. `app.js` calls `LuminaNative.inspectUrl(url, lang)`.
2. `NativeBridge` checks the scheme and blocks YouTube. For direct file extensions it sends a HEAD request first. Otherwise it waits for the engine (up to 45 s) and calls yt-dlp `getInfo`.
3. The result goes to `window.renderVideoData(...)`, which shows the output options (best HD MP4, 720p, 480p, MP3, or the original file for direct links).
4. The user picks an option. `app.js` calls `LuminaNative.startDownload(...)`.
5. Progress arrives through `window.updateNativeProgress`. On success, the file is copied to Downloads, a library entry is recorded, and `window.onNativeDownloadReady` runs. `AdManager` may then show an interstitial.

## Project Structure

```
snapclear/
├── app/
│   ├── build.gradle                       # Android module config, AdMob IDs, dependencies
│   ├── proguard-rules.pro                 # R8 keep rules for release builds
│   └── src/main/
│       ├── AndroidManifest.xml            # Activities, application class, AdMob app ID
│       ├── java/com/luminasaver/media/
│       │   ├── LuminaSaverApp.java        # Application: starts engine init at launch
│       │   ├── MainActivity.java          # WebView host, insets, theme, back, share intents
│       │   ├── NativeBridge.java          # window.LuminaNative: inspect, download, library
│       │   └── AdManager.java             # UMP consent, AdMob banner and interstitial
│       ├── assets/www/
│       │   ├── index.html                 # UI markup (tabs: Save, Library, Info)
│       │   ├── app.js                     # UI logic, i18n (en/ar), bridge callbacks
│       │   └── style.css                  # Dark/light themes, RTL support
│       └── res/                           # Layouts, drawables, strings, icons
├── .github/workflows/ci-android-build.yml # CI: assembleDebug and upload debug APKs
├── store_assets/                          # Play Store listing and screenshot assets
├── PRIVACY_POLICY.md                      # Privacy policy
├── admob.properties                       # AdMob IDs for release builds
├── build.gradle / settings.gradle         # Root Gradle configuration
└── LICENSE
```

## Native Bridge API

`NativeBridge` is exposed to the page as `window.LuminaNative`. The table lists the methods that JavaScript calls. Calls run off the UI thread.

| Method | Purpose |
|---|---|
| `isEngineReady()` | `true` once yt-dlp and FFmpeg are initialized |
| `getAppVersion()` | Version name for the Info tab |
| `inspectUrl(url, lang)` | Resolves metadata and output options for a link |
| `startDownload(url, formatType, quality, titleHint, lang)` | Saves a file. `formatType` is `direct_file`, `audio`, or `video` |
| `getClipboardText()` | Returns the trimmed clipboard text |
| `getDownloadHistory()` | Returns the library as a JSON array string |
| `clearDownloadHistory()` | Clears the library list (files are kept) |
| `openSavedMedia(uri, mime)` | Opens a saved file in a chooser |
| `shareSavedMedia(uri, mime)` | Shares a saved file in a chooser |
| `setSystemTheme(isDark)` | Syncs native bar and ad colors with the web theme |
| `isPrivacyOptionsRequired()` / `openPrivacySettings()` | Ad privacy options for EEA and UK users |

The native side calls these global functions in the page:

| Callback | Purpose |
|---|---|
| `window.renderVideoData(info)` | Shows inspection results |
| `window.showAlert(message)` | Shows an error message |
| `window.updateNativeProgress(percent, status)` | Updates the progress bar |
| `window.onNativeDownloadReady(filename, uri, mime)` | Marks a save as complete |
| `window.onNativeDownloadFailed(message)` | Marks a save as failed |
| `window.handleExternalUrl(url)` | Analyzes a URL received from a share intent |

## Building

### 1. Configure AdMob (optional for debug builds)

Edit `admob.properties`:

```properties
ADMOB_APP_ID=ca-app-pub-XXXX~YYYY
ADMOB_BANNER_ID=ca-app-pub-XXXX/ZZZZ
ADMOB_INTERSTITIAL_ID=ca-app-pub-XXXX/WWWW
```

If these keys are missing, release builds fall back to Google's test IDs and `USING_TEST_ADS` is set to `true`. Debug builds always use the official test IDs.

### 2. Configure release signing (optional)

Create `keystore.properties` in the project root. It is excluded from git.

```properties
storeFile=path/to/keystore.jks
storePassword=...
keyAlias=...
keyPassword=...
```

Without this file, release variants are built unsigned.

### 3. Run Gradle

```bash
./gradlew assembleDebug        # Debug APK
./gradlew assembleRelease      # Release APK
./gradlew bundleRelease        # Play Store app bundle
```

Key dependencies (`app/build.gradle`):

| Library | Version | Role |
|---|---|---|
| `io.github.junkfood02.youtubedl-android:library` | 0.18.1 | yt-dlp runtime |
| `io.github.junkfood02.youtubedl-android:ffmpeg` | 0.18.1 | FFmpeg for MP3 extraction |
| `com.google.android.gms:play-services-ads` | 23.6.0 | AdMob banner and interstitial |
| `com.google.android.ump:user-messaging-platform` | 3.1.0 | GDPR/EEA consent |

The NDK ABI filters are `arm64-v8a`, `armeabi-v7a`, and `x86_64`. Release builds use R8 with `shrinkResources`.

## Continuous Integration

`.github/workflows/ci-android-build.yml` runs on manual dispatch and on pushes to the `ci-build` branch. It uses Temurin JDK 17, runs `./gradlew assembleDebug`, and uploads the debug APKs as the `debug-apks` artifact. If the build fails, it surfaces the Gradle error lines as workflow annotations. Release signing is handled separately.

## Usage Policy

Use Lumina Saver only for media you own, royalty-free content, or public links you are allowed to save. Copyrighted content must not be downloaded without permission. See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for data handling details.

## License

See [LICENSE](LICENSE).
