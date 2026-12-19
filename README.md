# Stillroom

Stillroom is an open-source Android app for running digital signage offline. Loop menus, promotions, and announcements on a display using photos and videos from a local folder, USB drive, or SD card.

## Install on your display

1. Download [Stillroom-1.3.3.apk](https://github.com/mohomohamed/stillroom-android/releases/download/v1.3.3-preview/Stillroom-1.3.3.apk) (or browse [GitHub Releases](https://github.com/mohomohamed/stillroom-android/releases)).
2. Copy the APK to the display and open it with the device file manager. If Android asks, allow that file manager to install the APK, subject to your device administrator’s policy.
3. Open **Stillroom** from the app launcher.

Stillroom requires Android 7.0 or later. Your display or player must be able to install Android APKs. USB and SD support depends on what the device can mount. Validate installation and playback with your display model and remote before deploying across multiple screens.

## Get your first playlist on screen

1. Put only the ads for this screen in a dedicated folder. Name them `01-Welcome.jpg`, `02-Menu.mp4`, and `03-Offer.jpg` to control playback order.
2. In Stillroom, select **Choose ad folder** and pick that folder. Media in subfolders is included. **Entire drive** is available for photos and videos that Android has indexed on a removable drive.
3. Set your photo duration, playback order, screen fit, orientation, and video sound. Stillroom defaults to 8 seconds per photo, filename order, **Fit**, and muted video. Videos play to completion.
4. Select **Review & start** and check the filenames in playback order. Select **Start display** to go live. Playback loops and Stillroom keeps the screen awake while playing.

When **Shuffle** is selected, the review shows the first loop. Later loops reshuffle.

### Choose the right screen fit

| Setting | What to expect |
| --- | --- |
| **Fit** | Shows the whole ad. Black bars can appear if the aspect ratios differ. Use this for ads with prices, QR codes, or text near the edges. |
| **Fill** | Covers the screen and may crop the sides or the top and bottom. Use this after checking the result on the board. |
| **Orientation** | Follow the screen’s orientation, or request Portrait or Landscape where the device supports it. |

Export for the screen’s shape. For a Full HD display, use **1080 × 1920** in portrait or **1920 × 1080** in landscape. JPEG photos and H.264 video in an MP4 container are good starting formats. Test a sample because decoding support varies by device.

## Operate the display

- Press **Back** on the remote to leave fullscreen. Press **OK** or tap the display to reveal the player controls. Use **Left** or **Right** to change ads while the controls are hidden.
- To replace ads, return to setup, update the files in the selected folder, then select **Refresh**. Review the list before restarting playback.
- **Start when app opens** starts the saved playlist when Stillroom launches. After a reboot, open Stillroom again unless your device is configured separately to launch the app.
- **Gallery** opens the separate media browser and is optional for running ads.

| If you see | Check |
| --- | --- |
| The USB drive or SD card is missing | Confirm the device shows the drive in its file manager, then return to Stillroom and select **Refresh**. |
| The playlist is empty | Check the selected folder and file types. Grant access if prompted. If **Entire drive** is empty, try **Choose ad folder** to read the folder directly. |
| An ad is missing or fails to play | Verify the filename in the review list and check that the file plays on the same device. If needed, re-export it in a supported format. |
| An ad is cropped or rotated | Switch to **Fit** or adjust **Orientation**, then preview the result on the board. |

## Privacy

Playback uses files on the device or on attached storage. Stillroom has no account requirement or Android internet permission. Grant access to the folder or media you want to display.

## Build from source

Open the repository in Android Studio, or use JDK 17 and Android SDK Platform 35 with the included Gradle wrapper.

```sh
./gradlew :app:assembleDebug
```

On Windows, run `gradlew.bat :app:assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Android requires matching signing certificates for in-place updates. Keep your signing key outside the repository.

## Contribute and report issues

Open a GitHub issue with the display model, Android and Stillroom versions, source type, media format, and steps to reproduce. Use sample media that you have permission to share. Pull requests that improve remote navigation, storage compatibility, or playback reliability are welcome.

## License

Stillroom is available under the [Apache License 2.0](LICENSE). See [NOTICE](NOTICE) for attribution.

© 2026 www.notion.mv
