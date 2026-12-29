# Stereo2Quad (LSPosed Module)

Minimal classic-Xposed (`IXposedHookLoadPackage`, API 82) LSPosed module that promotes stereo (`CHANNEL_OUT_STEREO`) `USAGE_MEDIA` / `STREAM_MUSIC` `AudioTrack` streams (`ENCODING_PCM_16BIT` and `ENCODING_PCM_FLOAT`) to 4.0 `CHANNEL_OUT_QUAD` (`FL = L, FR = R, BL = 0, BR = 0`).

This anchors stereo music cleanly in front of the listener while engaging the Pixel head-tracked Spatializer (`mSpatOutput: 149`) when used with LibrePods.

## Default Scope
Defined in `app/src/main/res/values/arrays.xml`:
- `com.metrolist.music` (Metrolist)
- `com.google.android.apps.youtube.music` (YouTube Music)
- `com.spotify.music` (Spotify)

You can enable/disable additional media apps directly inside LSPosed Manager.

## Build Options

### Option 1: GitHub Actions (No Android Studio needed)
1. Push this folder to a new GitHub repository.
2. Open the **Actions** tab and run **Build Stereo2Quad APK** (or let the push trigger it).
3. Download `Stereo2Quad-APK` (`app-release.apk`, signed with the standard debug keystore so it installs directly).

### Option 2: Android Studio / Local Gradle
```bash
gradle assembleRelease
```
Output: `app/build/outputs/apk/release/app-release.apk`

## Install & Verify on Pixel 6 Pro (Android 17)
1. Install `app-release.apk`.
2. Open LSPosed Manager → **Modules** → enable **Stereo2Quad**.
3. Confirm your target apps (e.g., Metrolist) are checked in scope.
4. Force-stop the target app and start stereo playback.
5. Verify via ADB:
   ```bash
   adb logcat -s LSPosed-Bridge | grep Stereo2Quad
   adb shell dumpsys audio | grep -E "mSpatOutput|CHANNEL_OUT_QUAD|headtracker"
   ```
   You should see `Stereo2Quad: promoted AudioTrack ... ch=4` in the LSPosed log and active spatialization in `dumpsys audio`.

## Notes
- Uses `Collections.synchronizedMap(new WeakHashMap<>())` for tracking promoted tracks and `ThreadLocal` scratch buffers to avoid audio-thread GC churn.
- Doubles `bufferSizeInBytes` (ensuring at least `AudioTrack.getMinBufferSize` for quad, frame-aligned) so `bufferSizeInFrames` and `getPlaybackHeadPosition()` remain unchanged.
- Scales `AudioTrack.write()` return values by `/ 2` and advances `ByteBuffer.position()` by the original stereo byte count so ExoPlayer/Media3 timing stays accurate.
- Classic Xposed API (`api:82`) runs through LSPosed's compatibility layer on libxposed API 101 forks.
- Not yet compiled or runtime-tested in this environment (sandbox lacked `javac`/`d8`/`aapt2`); verify on-device behavior with Android 17 and your specific media apps (especially apps that inspect `getChannelCount()` or bypass `AudioTrack` via AAudio/Oboe).
