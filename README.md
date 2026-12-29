# Suear Ear Scope (Android)

A native Android viewer for "smart" WiFi earwax-cleaner cameras built on the Suear platform (`libWifiCamera.so` and the `com.i4season.bkCamera` app). This covers the LEIPUT X6 and the many other rebrands of the same hardware, including AIDELF, BEBIRD, Carenart, COSLUS, and others.

## What it does

Connects to the device over its own WiFi access point, speaks its UDP control and video protocol (device info query, video stream handshake, chunked JPEG frame reassembly), and displays a live view with zoom controls.

## Credit

The protocol here, including UDP ports, message framing, and struct layouts, was reverse engineered by Sean Pesce and is ported from his [Suear-Web-Viewer](https://github.com/SeanPesce/Suear-Web-Viewer) project. This app reimplements that protocol natively in Kotlin so it runs directly on a phone instead of needing a PC.

## Privacy

- No analytics, crash reporting, or ad SDKs. Only AndroidX and Material UI libraries.
- No network access beyond the device's own fixed local IP (`192.168.1.1`). INTERNET is required by Android for any socket use, but the app never talks to an external server.
- Minimal permissions: INTERNET, ACCESS_WIFI_STATE, ACCESS_NETWORK_STATE. No location, storage, contacts, or ad ID access.
- allowBackup is disabled, so nothing syncs to cloud backup.
- Streaming stops the instant the app leaves the foreground.

## Building

GitHub Actions builds a signed release APK on every push and publishes it as a release. Check the Actions tab, then Releases.

To build locally, open the project in Android Studio, let Gradle sync, then use Build > Build APK(s). From the command line, with a JDK 17+ and Android SDK installed:

```
gradle wrapper --gradle-version 9.7.1
./gradlew assembleRelease
```

The APK lands in `app/build/outputs/apk/release/app-release.apk`. A release build needs a signing key. See `app/build.gradle.kts`: it reads `RELEASE_KEYSTORE_PATH`, `RELEASE_KEYSTORE_PASSWORD`, `RELEASE_KEY_ALIAS`, and `RELEASE_KEY_PASSWORD` from the environment, and builds unsigned if they are not set.

## Local Builds using Docker
with docker installed, call
```
# Debug build (default)
docker run --rm -v ${PWD}:/workspace suear-builder

# Release build (unsigned, since no keystore env vars are set)
docker run --rm -v ${PWD}:/workspace suear-builder gradle assembleRelease --no-daemon

# Signed release, mirroring the CI workflow
docker run --rm -v ${PWD}:/workspace `
  -v ${PWD}\release.keystore:/keystore/release.keystore `
  -e RELEASE_KEYSTORE_PATH=/keystore/release.keystore `
  -e RELEASE_KEYSTORE_PASSWORD=... `
  -e RELEASE_KEY_ALIAS=... `
  -e RELEASE_KEY_PASSWORD=... `
  suear-builder gradle assembleRelease --no-daemon
```

If you build often, add a cache volume:
```
docker run --rm -v ${PWD}:/workspace -v suear-gradle-cache:/root/.gradle suear-builder
```


## Using it

1. Power on the device and connect your phone to its WiFi, usually named something like `Suear-xxxx`.
2. Open the app. It connects and starts streaming automatically.
3. Adjust zoom from the bottom panel.
4. Toggle auto-rotate in case device rotation data is not working

## Known limitations

- Only one phone or PC may be connected to the device at a time.
- If your VPN has Always-on VPN plus Block connections without VPN enabled, local network access will not work, even with the VPN app's own "allow local network access" setting turned on. That is an Android OS level kill switch, enforced below the VPN app itself, and it can override an app's own attempt to exclude local traffic from the tunnel. Turn off the system level "Block connections without VPN" toggle under Settings, Network and internet, VPN, and the gear icon next to your VPN, to reach the device.

## License

GPL-2.0, matching the license of the upstream project this protocol is ported from. See `LICENSE`.
