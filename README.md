# TV Video Call

TV-to-TV video calling for Android TV: a USB webcam on the TV box, a remote control, and one big
"Call" button. Made for calling parents from the living room, as a replacement for Google Duo / Meet
on Android TV, which Google discontinued.

> **Status: prototype (0.6), in real use between two homes.** 1080p video at 6–8 Mbps each way.
> It is set up over ADB, so you need to be comfortable with a command line.
>
> This code is written by an AI assistant (Claude) together with the project owner.

## Who can call whom

**There is no directory, no account, no phone number and no server.** A fresh install has **no contacts**:
it cannot call anybody and nobody can call it. It only ever talks to the devices *you* configure,
and only if all of this is true:

- both devices list each other as a contact, with the **same secret key that you generate**,
- one of them can reach the other's IP address (same LAN, or your own VPN),
- the app is open on both TVs.

A connection from an unknown device, or with a wrong key, is refused before anything rings.
All addresses, names and keys in this README and in the tests are made-up examples.

## Hardware we use

The same set on both ends:

| Part | What we have | Notes |
|---|---|---|
| TV box | **NVIDIA SHIELD TV** (2017, Tegra X1, 3 GB RAM), Android 11 | hardware H.264 encoder and decoder are used |
| Camera + microphone | **Logitech C920** USB webcam (USB ids `046d:0892` and `046d:08e5`) | plugged directly into the SHIELD; 1080p30 MJPEG |
| Sound | TV with a Denon AV receiver and 5.1 speakers | loud speakers are why the app bundles its own echo canceller |
| Network | wired gigabit LAN; Tailscale between the homes | about 10 Mbps up and down per call is plenty |

**Other hardware:** the app needs Android 8.0+ on ARM (64- or 32-bit) with USB host. Other UVC webcams that
offer 1080p MJPEG should work, but are untested. We briefly tested one other box, a Xiaomi TV. Use the built-in
*Camera test* and *Loopback call* to find out how yours does.

Placement tips that made a real difference:

- keep the camera **at least 1 m away from a Wi-Fi router** (it causes a buzz in the microphone) and not on a speaker,
- put a lamp in front of you; in the dark the camera drops to 15 fps and the picture is noisy.

## Getting it running

You do steps 1 and 2 once, and steps 3–5 **for each TV**.

### 1. Build the app

There is no ready-made APK. You need **Linux on x86-64** (or WSL), JDK 17, git, Python 3 with `venv`, and the
Android SDK with platform 34, NDK 27.2.12479018 and CMake 3.22.1:

```sh
sdkmanager "platforms;android-34" "platform-tools" "ndk;27.2.12479018" "cmake;3.22.1"

# one-time: build the AEC3 echo canceller into app/src/main/cpp/prebuilt/ (not in git)
ANDROID_SDK=/path/to/sdk scripts/build-aec3.sh

# the app
echo "sdk.dir=/path/to/sdk" > local.properties
./gradlew testDebugUnitTest assembleDebug
```

The result is `app/build/outputs/apk/debug/app-debug.apk`. Install **the same build on both TVs**; different
versions refuse to connect and the app says so.

Keep the signing key (`~/.android/debug.keystore`). An update signed with a different key cannot be installed over
the existing app; you would have to uninstall it, which also deletes its configuration.

### 2. Connect the two homes

The app has no relay and uses no STUN/TURN servers, so the TVs need a direct IP route:

- **same home:** nothing to do, use the LAN address,
- **two homes:** a VPN such as [Tailscale](https://tailscale.com) or WireGuard. Either run it on both TV boxes, or run
  it on one box and use a subnet router in the other home (our setup).

**Do not forward port 47100 on your router to the internet.** Signaling, including the key, is not encrypted by the app;
it relies on your LAN or VPN for that. (Audio and video are encrypted by WebRTC.)

### 3. Install

On the TV: *Settings → Device Preferences → About*, press *Build* 7 times, then enable
*Developer options → Network debugging*. On the computer:

```sh
adb connect <tv-ip>:5555        # confirm the question on the TV
adb -s <tv-ip>:5555 install -r -g app/build/outputs/apk/debug/app-debug.apk
```

Turn network debugging off again when you have finished the setup.

### 4. Configure contacts

Generate **one key for the pair** and keep it private. Never reuse a key from an example:

```sh
openssl rand -hex 24
```

Write one file for each TV. A contact's `id` must be the **other** TV's `deviceId`; the `key` is the same in both files.

`living-room.json`, the TV that can reach the other one and therefore has its `host`:

```json
{"deviceId": "living-room", "displayName": "Living room",
 "contacts": [{"id": "parents", "label": "Parents", "host": "192.168.1.50", "key": "YOUR-KEY"}]}
```

`parents.json`, no `host` needed; it waits for the other TV to connect, and can still place calls:

```json
{"deviceId": "parents", "displayName": "Parents",
 "contacts": [{"id": "living-room", "label": "Living room", "key": "YOUR-KEY"}]}
```

Upload each file to its TV (only the ADB shell is allowed to do this). It replaces the whole previous configuration:

```sh
TV=<tv-ip>:5555
adb -s $TV push living-room.json /data/local/tmp/vh.json
adb -s $TV shell 'am broadcast --include-stopped-packages -a sk.videohovor.tv.SET_CONFIG \
  -n sk.videohovor.tv/.config.ConfigReceiver --es json "$(cat /data/local/tmp/vh.json)"; rm /data/local/tmp/vh.json'
```

The output must contain `OK:`. `ERROR:` says what is wrong (for example a key shorter than 16 characters).

### 5. Test and call

1. Open the app, plug in the camera and allow USB access. The SHIELD asks again after every restart.
2. *Camera test*: you should see yourself, and the microphone bar should move when you speak.
3. *Loopback call*: the whole call path on one TV. You hear yourself with a short delay; that is intended.
4. Open the app on both TVs. The contact shows **● connected**; press **Call**.

**The app is reachable only while it is on screen.** Leaving it ends the call and takes the TV offline, so agree on a
time or phone first.

In a call, the arrows move your own picture between corners and OK or Back returns to *End call*.

| You see | What to do |
|---|---|
| ○ unavailable | Is the app open there? Is the VPN on? Can you ping the `host`? |
| ⚠ not paired | `id`/`deviceId` do not match, or the keys differ |
| ⚠ different app version | install the same APK on both TVs |
| Camera microphone is not working | unplug the camera and plug it in again |

## How it works

- **Camera** — opened directly via libuvc ([UVCAndroid](https://github.com/shiyinghan/UVCAndroid)),
  1080p MJPEG decoded to memory (NV21). No GL textures on the capture path: on Tegra X1, sharing
  OES textures across GL contexts produced black frames and eventually stalled the GPU.
- **Video** — WebRTC ([stream-webrtc-android](https://github.com/GetStream/webrtc-android)),
  hardware H.264 encoder/decoder with byte-buffer input/output, resolution kept at 1080p.
- **Audio** — Opus; echo cancellation by a bundled **AEC3** (`webrtc-audio-processing`, built with the
  NDK and plugged in through `ExternalAudioProcessingFactory`). Stock WebRTC on Android hard-codes
  the mobile echo canceller (AECM), which cannot cope with TV speakers behind an AV receiver.
- **Signaling** — one TCP link per contact (JSON lines, port 47100). The side that knows the other's
  address dials; either side can then place a call over that link.
- **Reliability** — camera watchdog with stepwise self-recovery, stall watchdog that dumps thread
  stacks, structured diagnostic log.
- **Languages** — English (default) and Slovak, chosen by the TV's system language. To add one, translate
  `app/src/main/res/values/strings.xml` into `values-<lang>/`. Code comments are in Slovak.

Known limits: one call at a time, two participants, no automatic reconnect after the media link fails completely.

## Diagnostics

```sh
adb logcat -s VH
adb shell run-as sk.videohovor.tv cat files/diag/diag-$(date -u +%F).jsonl
```

The log stays on the TV and never contains audio, video or keys. It does contain contact names and IP addresses,
so check it before attaching it to a public issue.

## License

MIT, see [LICENSE](LICENSE). Third-party components: see [NOTICE](NOTICE).
