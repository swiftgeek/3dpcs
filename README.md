# 3D Printer Control Stick

A small, native Android application written in Kotlin. It has no Gradle project and declares no third-party libraries. The UI uses Android framework views; printer communication uses a plain TCP socket.

## Build (no dependency downloads)

Install the Android SDK and a standalone Kotlin command-line compiler yourself. Set `ANDROID_HOME` (or `ANDROID_SDK_ROOT`) and ensure `kotlinc` is on `PATH`. The Makefile selects the newest installed Android platform and build-tools version and packages the Kotlin runtime from the local compiler installation; it does not download tools or dependencies.

```sh
make
```

The unsigned APK is written to `build/3dpcs-unsigned.apk`. Install it with `adb install -r build/3dpcs-unsigned.apk`. The Kotlin standard library is dexed separately and reused on subsequent builds; `make clean` removes that cache. If `kotlinc` is a wrapper outside its Kotlin installation, set `KOTLIN_STDLIB` to the path of that installation's `lib/kotlin-stdlib.jar`.

## Notes

- Connection is a direct TCP socket to the configured printer IP and port. The app expects the printer or a serial-to-network bridge to accept newline-terminated G-code over that socket; telnet negotiation is not used.
- Use the Z slider by touching and releasing within its bounds. Moving outside its bounds visibly disables the track; releasing outside cancels the command.
- Printer settings and panel ordering are stored locally on the device. The video panel is a placeholder; history graphs populate from `M105`/`M114` replies and periodic polling.
- This is an initial control UI. Confirm printer configuration and keep a hand near the physical stop before moving axes.
