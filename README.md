# VideoSaver

VideoSaver is a Kotlin Android app for saving and playing media. It requires Android 10 or newer.

## Download and play

1. In another app, share a video link to **VideoSaver**. The bottom sheet automatically loads the available qualities. Select a resolution or **Audio only** and tap the download button. The sheet closes and a foreground data sync service continues the download. Allow notifications to see progress, failures and completion. Tap a completed download to play it.
2. For a pasted link, open **Home**, paste the link, and tap **Download** to see available options.
3. Open the file from **Library**. Videos also appear under **Movies / VideoSaver** and audio under **Music / VideoSaver**.
4. Use the **Open file** folder icon to play a video or audio file already on your device.

The in-app player supports seeking, a library queue, shuffle, repeat, speed, volume, audio and subtitle selection when tracks are present, portrait and fullscreen playback, picture-in-picture for video, and resume position.

Tap the video to hide or reveal the controls. Swipe horizontally to seek, vertically on the left for brightness, or vertically on the right for playback volume. The lock icon disables touch controls until you unlock them. The player menu lets you add SRT or WebVTT subtitles. The Home settings button lets you disable swipe controls or automatic resume.

Icons adapted from [Lucide](https://lucide.dev/) are distributed under the [included license](app/src/main/res/raw/lucide_license.txt).

VideoSaver uses [yt-dlp](https://github.com/yt-dlp/yt-dlp) through [Chaquopy](https://chaquo.com/chaquopy/) to inspect links on the phone. It supports direct files, public Instagram and Facebook links, and other sites when the resolver finds compatible public media. It can fetch compatible public HLS or DASH files and combine supported video and audio tracks. Site rules, sign-in requirements, DRM, live playback, and format availability affect whether a link can be saved. VideoSaver checks the start of each candidate file or the first stream fragment and filters incompatible audio and video combinations before offering a resolution. A direct file keeps its original quality. Both screens hide the video quality selector when only one choice is available. A failed transfer can use one verified backup at the same resolution. Access, format or merge failures temporarily exclude the affected numbered source for up to ten minutes in the current app process. Later segments and expiring links can still fail.

Try the [flower sample MP4](https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4).
Player artwork uses a [landscape photo from Unsplash](https://images.unsplash.com/photo-1470252649378-9c29740c9fa8).

## Build

Open this folder in Android Studio with Android SDK Platform 35, JDK 17 or newer, and Python 3.11 installed. If needed, set `VIDEOSAVER_BUILD_PYTHON` to your Python 3.11 executable.

```sh
./gradlew assembleDebug
```

The APK is generated at `app/build/outputs/apk/debug/app-debug.apk`. In-app playback uses [AndroidX Media3](https://developer.android.com/media/media3).


## Quality selection tests

With the yt-dlp version from `app/build.gradle.kts` installed, run the local tests from the repository root.

```sh
PYTHONDONTWRITEBYTECODE=1 PYTHONPATH=app/src/main/python python -m unittest discover -s app/src/test/python -v
```
