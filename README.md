# FrameLink · Advanced Network Camera (development build)

Native Kotlin / Compose application `cam.frame`, min SDK 30, compile and target SDK 35. Designed for Android phones including Android 16, not tested on a Galaxy S22+ or any Android device. Unaffiliated with Samsung. No internet service or account required for operation. This is an experimental signed debug build, not a production or Profile S certified camera.

## Installation

1. Download AdvancedNetworkCamera-debug.apk to the phone. Open it from Downloads. If permitted by your device policy, allow installs from this source temporarily, install, then revoke that permission. No root is needed. Do not disable device security to force installation. If a differently signed build is installed, uninstall it first (deletes local preferences).
2. Launch FrameLink, grant Camera permission. Microphone is optional and only used by the in-app meter. The foreground camera service displays a notification where permitted. The screen stays on while the app is open.
3. Start with 720p/30 and 4 Mbps. Select formats under the resolution control; settings shows camera IDs exposed by CameraManager. Switch facing using the circular arrows. Format and camera changes are disabled while broadcasting.
4. Check preview orientation, rotate, tap to autofocus, pinch to adjust zoom, or choose the zoom ratio. Zoom ratios are logical Camera2 zoom, not claims of optical magnification. Vendor-hidden physical cameras cannot necessarily be selected. The network image is the raw sensor stream, not the transformed preview; orient the phone horizontally for best results or rotate the source in OBS.
5. Tap ISO or SPEED. Manual exposure disables AE and initializes both ISO and shutter from the last sensor reading. Set both manually. Auto restores both. EV and AE lock are for auto exposure. WB uses the camera's supported presets.
6. Focus uses the selected camera's reported minimum focus distance as the near endpoint, 0 as the far endpoint. A far endpoint is not a guarantee of focus. Use +/- to fine tune, AF to reset, and the preview magnifier and peaking to inspect the subject. On uncalibrated hardware units do not represent reliable physical distances. This is range mapping, not measured per-lens calibration. Peaking is a low-resolution contrast heuristic. Neither aid is encoded.

## RTSP and OBS Studio

Use a private, trusted Wi-Fi network with a private IPv4 address and no client isolation. No forwarding or public access. Use LIVE or Network, set an ASCII session password (8+ characters; use a unique strong alphanumeric password), port 8554 by default, then Start RTSP. Username: camera. Copy the URL from Network. The password is kept in process memory only. Enable optional ONVIF before starting. The stream uses hardware AVC video only. Stop in the camera app. If the network changes, stop and start again and recopy the URL. Keep the app visible for first tests.

OBS: Sources → + → Media Source → clear Local File. Enter `rtsp://camera:PASSWORD@PHONE_IP:8554/live` with your own values. Use RTSP transport TCP if supported by the client, or UDP. Test a direct URL in VLC separately if necessary. Remove saved credentials from OBS profiles before sharing them. There is no built-in virtual webcam driver. OBS Virtual Camera is a separate option after successful playback.

Security: RTSP and SOAP use HTTP-style Digest challenges. Media is not encrypted. Avoid untrusted networks, public Wi-Fi or guest access. Discovery advertises the service and device ID on the LAN. No TLS, persistent password storage, IP allowlist or production hardening. The SDK debug signing key is not bundled. Do not deploy this build for sensitive surveillance.

## Windows 11 integration — experimental, not verified

See https://learn.microsoft.com/en-us/windows-hardware/drivers/stream/network-cameras . Windows requires compatible ONVIF Profile S behavior, Digest or no authentication, and MJPEG or H.264 over RTP/UDP. Windows network camera integration does not provide audio. Use the same subnet and permit LAN multicast, UDP discovery 3702, HTTP TCP 8080, the selected RTSP TCP port (not 8080), and negotiated local RTP/UDP ports. Do not disable your firewall.

1. Enable ONVIF beta, then start RTSP. Check WS-Discovery independently with an ONVIF client. Device service: `http://PHONE_IP:8080/onvif/device_service`; media: `/onvif/media_service`. Verify GetServices, GetCapabilities, GetProfiles and GetStreamUri. This build implements only a subset, not full ONVIF conformance.
2. In Windows 11 open Settings → Bluetooth & devices → Cameras → Search for cameras. Select FrameLink if listed and supply the session credentials. A discovery response is not registration. Windows may reject this build.
3. Independently verify registered device preview in Camera, then the video input in each calling app. Test direct OBS RTSP separately. No Windows registration, third-party compatibility or playback has been established here.

## Building

Open the extracted folder containing settings.gradle in Android Studio. Use JDK 17, Android SDK platform 35, Build Tools 35.0.0 and platform-tools; configure ANDROID_HOME or local.properties. Accept SDK licenses through Android Studio. First build needs access to Google Maven, Maven Central and Gradle distributions. Linux/macOS: `chmod +x gradlew && ./gradlew assembleDebug`. Windows: `gradlew.bat assembleDebug`. Output `app/build/outputs/apk/debug/app-debug.apk`. Verify using `apksigner verify --verbose --print-certs app/build/outputs/apk/debug/app-debug.apk` from Build Tools. Install via `adb install -r app/build/outputs/apk/debug/app-debug.apk` on a personally authorized test phone. No release signing has been configured. Local rebuilds use a different debug key.

## Implementation and test limits

Camera.kt handles Camera2 requests, format detection and the preview/encoder session. MainActivity.kt contains Compose UI, mic monitor and preview-only focus aids. Stream.kt contains MediaCodec, foreground notification, RTSP, RTP packetization and authentication. Onvif.kt contains multicast discovery and a read-only SOAP subset. Camera ID, size, rate, bitrate and port preferences persist. Rotation is handled by the activity without orientation lock; the camera engine is activity-owned, not fully service-owned. Background operation, screen lock, thermal stability and resumption after resource loss are not guaranteed. Some hardware combinations may fail even if individual capabilities are reported. Fps is a request, not a measurement. Actual encoder throughput is reported in Network.

Not included: complete Profile S, remote configuration, RTCP reporting, guaranteed client interoperability, audio encoding, independent per-parameter auto exposure, Kelvin/tint or post-processing controls, H.265, forced physical lens routing, automated lens calibration, automatic network recovery, thermal adaptation or advanced diagnostics. The device and network test matrix remains open: installation/launch, permissions, camera switching, all manual controls, focus endpoints, repeated portrait/landscape changes with adjustment panels and active stream, locked-screen streaming, client authentication, OBS playback, ONVIF operations, Windows discovery, registration, network changes and sustained load. Build and signature checks are not device tests.
