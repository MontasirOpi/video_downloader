# VideoSaver

VideoSaver is a Kotlin Android app that saves videos from shared or pasted links to the gallery. It requires Android 10 or newer.

## Use the app

- In a browser or another app, share a video link and select **VideoSaver**. Tap **Download video** after the link appears.
- You can also open VideoSaver, use **Paste link**, and tap **Download video**.
- After the download finishes, choose **Open video** or find the video in your gallery under **Movies / VideoSaver**.

Use a direct HTTP or HTTPS video file link. This version supports MP4, WebM, MKV, MOV and 3GP when Android can read the file. Instagram Reels and similar social post pages require a direct video file link. Links that require signing in and playlist streams such as HLS are outside this version’s support. Keep the app open until the download finishes if your device tends to close background apps.

For a quick test, use the [flower sample MP4](https://interactive-examples.mdn.mozilla.net/media/cc0-videos/flower.mp4).

## Build

Open this folder in Android Studio with Android SDK Platform 35 installed. Use JDK 17 or newer. Run the `app` configuration on an Android 10+ phone or emulator, or build a debug APK from the command line.

```sh
./gradlew assembleDebug
```

The APK is generated at `app/build/outputs/apk/debug/app-debug.apk`.
