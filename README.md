# Per-App Volume

Native Android per-app volume mixer (`com.cepheus.perappvolume`) implemented as an Xposed / LSPosed / Vector module — **no Accessibility service** and **no hooks inside app or game processes**.

## Features

- **Per-app volume & mute** via `PlaybackActivityMonitor` (`IPlayer.setVolume`) in `system_server`
- **Simultaneous multi-app audio** toggle (`MediaFocusControl`) so games and media don't auto-pause each other
- **Translucent SystemUI volume overlay** attached alongside the stock volume dialog (`VolumeDialogImpl`)
  - Live **Overlay scale** (`80%`, `90%`, `100%`, `110%`) and **Overlay opacity** (`20%`–`100%` in `5%` steps) controls under **Appearance**
- **Material 3 / Material You UI** with adaptive & monochrome launcher icon, saved presets, and direct Binder IPC between `system_server`, `SystemUI`, and the app

## Requirements

- Android 10–15 (`minSdk 29`, `targetSdk 35`)
- Root access with **LSPosed** or **Vector**

## Installation

1. Download `PerAppVolume.apk` from [Releases](../../releases) and install it.
2. Open **LSPosed / Vector Manager**, enable **Per-App Volume**, and scope it to:
   - **System Framework** (`android` / `system`)
   - **System UI** (`com.android.systemui`)
3. Reboot once to load the module hooks.

## Building from Source

Requires Android SDK 35 and JDK 17:

```bash
./gradlew :app:assembleRelease
```

The release APK is written to `app/build/outputs/apk/release/app-release.apk`.

## License

Licensed under the [GNU General Public License v3.0](LICENSE).
