# tv-video-call

TV-to-TV video calling for Android TV. First target: NVIDIA SHIELD TV + Logitech C920 USB webcam
on both ends. A replacement for Google Duo / Meet on Android TV, which Google discontinued.

> **Status: prototype (0.6), in real use.** Video calls between two SHIELD TVs in different cities
> (Tailscale, 1080p at 6–8 Mbps each way, calls of several minutes) work. Tested on SHIELD TVs, briefly on a Xiaomi TV,
> with Logitech C920-class cameras. There is no automatic reconnect after the media link fails completely.
>
> This code is written by an AI assistant (Claude) together with the project owner.

## What it does

- **Camera** — USB webcam opened directly via libuvc ([UVCAndroid](https://github.com/shiyinghan/UVCAndroid)),
  1080p MJPEG decoded to memory (NV21). No GL textures on the capture path: on Tegra X1, sharing
  OES textures across GL contexts produced black frames and eventually stalled the GPU.
- **Video** — WebRTC ([stream-webrtc-android](https://github.com/GetStream/webrtc-android)),
  hardware H.264 encoder/decoder with byte-buffer input/output, resolution kept at 1080p.
- **Audio** — Opus; echo cancellation by a bundled **AEC3** (`webrtc-audio-processing`, built with the
  NDK and plugged in through `ExternalAudioProcessingFactory`). Stock WebRTC on Android hard-codes
  the mobile echo canceller (AECM), which cannot cope with TV speakers behind an AV receiver.
- **Signaling** — no server. Devices keep one authenticated TCP link per contact (JSON lines).
  The side that knows the other's address dials; either side can then place a call over that link,
  so a device that is only reachable in one direction can still call back.
  Both ends must run the same app version, otherwise the link is refused and the UI says so.
- **Reliability** — camera watchdog with stepwise self-recovery, stall watchdog that dumps thread
  stacks, structured diagnostic log (JSON lines, never audio or video content).
- **UI** — D-pad only: one "Call <contact>" button per configured contact with link status,
  camera test (live preview, mic meter, test tone, 30× open/close stress test), loopback call.
  A device without a camera sends a test pattern, which is enough to test a call at home.
- **Languages** — English (default) and Slovak, chosen by the TV's system language. To add one, translate
  `app/src/main/res/values/strings.xml` into `values-<lang>/`. Logs are always in English.

## Build

Requirements: JDK 17, Android SDK (platform 34, NDK 27.2.12479018, CMake 3.22.1), Python 3 with `venv`.

```sh
# 1) one-time: build the AEC3 static libraries into app/src/main/cpp/prebuilt/ (not in git)
ANDROID_SDK=/path/to/sdk scripts/build-aec3.sh

# 2) the app
echo "sdk.dir=/path/to/sdk" > local.properties
./gradlew testDebugUnitTest assembleDebug
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

Keep the signing keystore: an update signed with a different key cannot be installed over the
existing app (it would have to be uninstalled, which also removes its configuration).

## Configuration

Contacts are not in the code. Upload them over ADB (only the ADB shell may do this):

```sh
adb shell am broadcast --include-stopped-packages \
  -a sk.videohovor.tv.SET_CONFIG -n sk.videohovor.tv/.config.ConfigReceiver \
  --es json '{"deviceId":"living-room","displayName":"Living room","contacts":[
    {"id":"parents","label":"Parents","host":"192.168.1.50","key":"<shared secret, 16+ chars>"}]}'
```

- `deviceId` — this device; the other side must list it as a contact `id`.
- `host` — optional. Leave it out on the side that cannot reach the other one; it will wait for
  the incoming link.
- `key` — shared secret per contact pair. It is sent in clear text inside the link, so run the link
  over a trusted network (LAN, WireGuard/Tailscale).

The app is reachable only while it is on screen. Leaving it ends the call and takes the device offline.

## Diagnostics

```sh
adb logcat -s VH
adb shell run-as sk.videohovor.tv cat files/diag/diag-$(date -u +%F).jsonl
```

## License

MIT — see [LICENSE](LICENSE). Third-party components: see [NOTICE](NOTICE).
