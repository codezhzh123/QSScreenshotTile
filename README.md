# QS Screenshot Tile

A lightweight LSPosed module that adds a **Screenshot** tile to the Quick Settings panel on PixelOS-AOSP.

Tap the tile to collapse the notification shade and take a screenshot using the system screenshot service. The native screenshot preview retains the **Capture more** button for scrolling screenshots.

## Features

- Adds a system-style Screenshot tile to Quick Settings.
- Automatically collapses the notification shade before capturing.
- Supports native screenshot preview and long screenshots.
- Available in the Quick Settings tile editor.
- No launcher icon, app UI, or network access.

## Requirements

- Android 17 (tested on PixelOS).
- LSPosed with libxposed API 101+.
- Scope: `com.android.systemui`.

## Installation

1. Install the APK.
2. Enable the module in LSPosed Manager.
3. Set the scope to `com.android.systemui`.
4. Restart System UI or reboot.
5. Add and use the Screenshot tile in Quick Settings if necessary.

## Building

Requirements: JDK 21+ and Android SDK Platform 37.

```bash
./gradlew assembleDebug
# or
./gradlew assembleRelease
```

APK output: `app/build/outputs/apk/`.

## Compatibility

- Tested on PixelOS / Redmi K70 Pro (`manet`).
- Designed for ROMs using the legacy `QSTileImpl` / `QSFactoryImpl` pipeline.
- ROMs using the Compose tile framework may require additional adaptation.

## License

[MIT](LICENSE)