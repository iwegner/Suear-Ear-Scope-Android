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

Tested on an **Outact N6** ear scope (same hardware family as the LEIPUT X6) and a **Samsung SM-T580 tablet running LineageOS 24.0** as the client device.

1. Power on the ear scope and connect your phone or tablet to its WiFi, usually named something like `Suear-xxxx`. The device's WiFi has no internet access, so leave mobile data or your home WiFi alone - the app binds its sockets to the device's network specifically.
2. Open the app. It connects and starts streaming automatically. Streaming stops the moment the app leaves the foreground.
3. Controls in the bottom panel:
   - **Zoom** slider (0.5x to 2.5x). Note: zoom above 1x costs latency, because each frame is rescaled on the CPU before display. At 1.0x the view is as fast as the link allows.
   - **Circular view** checkbox: crops the video to a circle, which some people find easier to orient than the raw rectangle.
   - **Auto-rotate** checkbox: rotates the video using the device's built-in orientation sensor.
   - **Reverse rotation direction** checkbox: flips the rotation direction. On the test unit, reversed was the direction that compensated correctly, so it is the default.
   - **Rotation offset** slider (-180° to +180°, default +90°): manual fine-tuning of the rotation on top of auto-rotate, for units whose sensor mounting differs.
4. The status line under the video is a live diagnostic: frame counter, applied zoom, circle on/off, applied rotation angle, sensor gravity reading, receive-queue depth and dropped-datagram count, and the source and output bitmap sizes. If the picture misbehaves, this line usually says why (e.g. `src`/`out` sizes disagreeing means a transform misfired, queue growth means the display can't keep up with the stream).
5. **Wi-Fi settings** button opens the system WiFi panel; **Reconnect** restarts the stream (useful after switching networks or if the device rebooted).

## Known Issues

- Only one phone or PC may be connected to the device at a time. A second client will be refused or silently starved; if streaming won't start, close any other viewer (the vendor app, a browser-based viewer) first.
- If your VPN has Always-on VPN plus "Block connections without VPN" enabled, local network access will not work, even with the VPN app's own "allow local network access" setting turned on. That is an Android OS level kill switch, enforced below the VPN app itself, and it can override an app's attempt to exclude local traffic from the tunnel. Turn off the system-level toggle under Settings → Network & internet → VPN → gear icon next to your VPN to reach the device.
- **Zoom above 1x adds latency.** Rescaling every 480×480 frame in software is measurable on modest hardware; the tradeoff is sharpness vs. lag. 1.0x is the lowest-latency setting.
- **Graphics-stack quirks on some Android builds.** On the test tablet (and likely other cheap or custom ROM devices), the platform's matrix-based image transforms misrender: matrix rotation produced bitmaps of varying sizes for a constant 480×480 source, and other accelerated paths (Porter-Duff masking, matrix scaling) silently produced wrong output or stalled. This app therefore avoids those paths entirely: the circular crop uses simple canvas clipping, and rotation is done by a pure-CPU pixel remap (integer-array reads plus float math, no Skia involvement), so output size is exact at every angle regardless of device. If you run into visual glitches, they are almost certainly this stack, not the video pipeline - the `src=`/`out=` fields in the status line will confirm the pipeline itself is sound.
- **Frames are normalized to the first frame's size** (480×480 on the test device). If the device ever changes resolution mid-stream, later frames are rescaled to match rather than reshaping the layout.

## License

GPL-2.0, matching the license of the upstream project this protocol is ported from. See `LICENSE`.
