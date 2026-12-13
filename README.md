# VideoSaver

VideoSaver is a Kotlin Android app that saves videos from shared or pasted links to the gallery. It requires Android 10 or newer.

## Use the app

- In a browser or another app, share a video link and select **VideoSaver**. Tap **Download video** after the link appears.
- You can also open VideoSaver, use **Paste link**, and tap **Download video**.
- After the download finishes, choose **Open video** or find the video in your gallery under **Movies / VideoSaver**.

VideoSaver supports public Instagram Reels, Instagram video posts, Facebook Reels, and Facebook video posts when the site provides downloadable video to a signed-out visitor. For direct file links, Android can save supported MP4, WebM, MKV, MOV, and 3GP files. Some posts, live streams, and sign-in-only videos may be unavailable. Keep the app open until the download finishes if your device tends to close background apps.

Social link resolution runs on the phone using [yt-dlp](https://github.com/yt-dlp/yt-dlp) through [Chaquopy](https://chaquo.com/chaquopy/).

For a quick test, use the [flower sample MP4](https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4).

## Build

Open this folder in Android Studio with Android SDK Platform 35 installed. Use JDK 17 or newer and install Python 3.11 for the embedded resolver build. If needed, set `VIDEOSAVER_BUILD_PYTHON` to your Python 3.11 executable. Run the `app` configuration on an Android 10+ phone or emulator, or build a debug APK from the command line.

```sh
./gradlew assembleDebug
```

The APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
