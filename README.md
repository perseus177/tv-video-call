# videohovor-tv

TV-to-TV video calling for Android TV (first target: NVIDIA SHIELD + Logitech C920 USB webcam).
A replacement for Google Duo / Meet on Android TV, which Google discontinued.

> **Status: prototype, step S1 — camera test.** No calling yet.
>
> This code is written by an AI assistant (Claude) together with the project owner.

## Current prototype (S1)

Verifies on the real device, before building the call itself:

- USB webcam opened directly via libuvc ([UVCAndroid](https://github.com/shiyinghan/UVCAndroid)),
  1080p30 MJPEG, live preview, frame rate, time to first frame
- camera watchdog with step-by-step self-recovery (restart preview → reopen → full USB reset)
- stress test: 30× close/reopen the camera, measure start time and failures
- microphone level meter (USB mic), test tone to the audio output (HDMI)
- device info: USB devices, Camera2 cameras, audio devices, video codecs (HW/SW, 1080p30)
- structured diagnostic log (JSON lines in app storage + logcat tag `VH`)

Requirements and architecture (Slovak): see the owner's planning documents.

## Build

JDK 17, Android SDK (platform 35).

```sh
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Logs: `adb logcat -s VH` or `adb shell run-as sk.videohovor.tv cat files/diag/diag-$(date -u +%F).jsonl`

## License

MIT
