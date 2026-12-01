# Per-App Volume

Native Android per-app volume mixer **no Accessibility service** and **no hooks inside app or game processes, safe for anticheats**.
Made for personal use with an llm, should work in every aosp based rom may also work in stock roms.

My main use case was listening podcasts while playing games and set the volumes according to what i want to focus more, other than that may need some troubleshooting

## Features

- **Per-app volume & mute** change volumes easily, without searching for a volume slider in every app
- **Material 3 / Material You UI** matches your themes colors with a basic stock look

## Requirements

- Android 10–15 (`minSdk 29`, `targetSdk 35`)
- Root with **LSPosed**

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
