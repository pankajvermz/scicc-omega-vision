# SCICC-OMEGA Vision

On-device Android gallery analyzer (Kotlin + Jetpack Compose, Material 3 dark).

- Scans every image via `MediaStore`, incrementally or with a full re-analyze.
- Offline ML Kit **Image Labeling** (threshold 0.55) and **Latin OCR**.
- Weighted classifier groups images into 10 categories.
- Results stored in Room (`scicc_omega_vision.db`).
- Ask AI about one image or the whole gallery (Gemini `gemini-3.5-flash-lite` via the Interactions API), optionally grounded with Google Search. Without an API key it falls back to a local keyword search.

Package: `com.scicc.omega.vision` - minSdk 26, compile/target SDK 35, Kotlin 2.0.21, AGP 8.7.2, JVM 17.

## Get a Gemini API key (optional)

Create a free key at https://aistudio.google.com/apikey and paste it into the in-app **Settings** (gear icon). The key is stored only on your device (DataStore) and is never hardcoded or committed.

## Build the APK with GitHub Actions

1. Push this repo to GitHub (branch `main` or `master`).
2. Open the **Actions** tab, choose **Build APK**. It runs automatically on every push, or click **Run workflow** (`workflow_dispatch`).
3. When the run is green, open it and download the artifact **scicc-omega-vision-debug-apk** (contains `app-debug.apk`).
4. Unzip, copy `app-debug.apk` to the phone and install it (allow *Install unknown apps*).

## Build with Android Studio

1. Install Android Studio Ladybug (2024.2) or newer with JDK 17.
2. **File > Open** and select this folder; let Gradle sync (Android Studio creates the wrapper using its bundled Gradle, or use Gradle 8.10.2).
3. Select the `app` configuration and press **Run**, or use **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

## Command line

```
gradle assembleDebug --no-daemon
```

(Gradle 8.10.2, JDK 17, Android SDK 35.)

## Privacy

Image analysis runs fully on-device. Network is used only when you save a Gemini API key; then your question, metadata/labels/OCR text (and, for single-image questions, one downscaled JPEG) are sent to Google's Gemini API.
