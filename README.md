# Recorder

A simple voice recorder. Part of [System Replacements](https://github.com/systemreplacements/SystemReplacements).

## Build

```bash
./gradlew assembleRelease    # JDK 17, Android SDK 35
```

The APK is in `app/build/outputs/apk/release/`. `common/` is the settings screen, theme and
updater shared by all System Replacements apps.

Updates are published on the `updates` branch; the app checks it and updates itself.

## License

GPL-3.0, see LICENSE.
