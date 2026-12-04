<p align="center">
  <img src="docs/hero.svg" alt="KVMDroid — native Android client for the NanoKVM Go" width="100%">
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white" alt="Android 10+">
  <img src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin + Compose">
  <img src="https://img.shields.io/badge/video-H.265%20%7C%20H.264-38BDF8" alt="H.265 / H.264">
</p>

**KVMDroid** lets you see and drive a computer's screen, keyboard and mouse from your phone through a
[Sipeed NanoKVM Go](https://wiki.sipeed.com/hardware/en/kvm/NanoKVM_Go/introduction.html), from BIOS setup onwards, with nothing installed on
the computer. It talks to the KVM directly — no browser, no web UI.

## Features

| | |
|---|---|
| 🎥 **Low-latency video** | Direct H.265 stream (falls back to H.264), hardware decoding with software fallback, automatic black-bar cropping |
| 👆 **Made for touch** | Tap to click, hold to drag, two-finger tap for right-click, two-finger scroll, trackpad mode, pinch-zoom up to 6× |
| ⌨️ **Full keyboard** | On-screen or hardware keyboard, sticky Ctrl/Alt/Win bar, F1–F12, one-tap Ctrl+Alt+Del, clipboard paste, remote keyboard layouts, macOS mode |
| 🎧 **Two-way audio** | Hear the remote machine and talk into its virtual mic; runs in the background as a call with hang-up / mute controls |
| 🔁 **Stays connected** | Status pill (route, codec, resolution, fps), "No HDMI signal" / "Capture off" screens with one-tap fixes, auto-reconnect |
| 🧭 **Easy setup** | LAN discovery, multiple devices, optional Tailscale and ZeroTier addresses (fastest route wins), HTTPS, 2FA, Keystore-encrypted passwords |

## PlayStore early access

You can join on the Android device using this link:

https://play.google.com/store/apps/details?id=be.oo2.kvmdroid

Or on the web:

https://play.google.com/apps/testing/be.oo2.kvmdroid

## Build

Requires the Android SDK and JDK 25 (Gradle toolchain). The app targets Android 10+ (API 29).

```bash
./gradlew assembleDebug
```

```bash
./gradlew installDebug
```

Unit tests (protocol, geometry, black-bar detection):

```bash
./gradlew testDebugUnitTest
```

## Try it without hardware

[`tools/fake_kvm.py`](tools/fake_kvm.py) is a minimal fake NanoKVM Go: login, HID socket (reports are logged),
and H.264/H.265 direct streams of an ffmpeg test pattern. It needs `ffmpeg` with libx264/libx265.

```bash
uv run --with aiohttp tools/fake_kvm.py
```

In the emulator add a KVM at `10.0.2.2:8080`, password `admin`. `GET /fake/nosignal` toggles the
"No HDMI signal" state. WebRTC (two-way audio) is not faked.

## How it works

```
 Phone ──HTTP(S)── /api/auth/login, /api/vm/*            NanoKVM Go ──HDMI/USB── Remote PC
       ──WS─────── /api/ws                (HID reports)
       ──WS─────── /api/stream/{h264,h265}/direct  (Annex B → MediaCodec)
       ──WebRTC─── /api/stream/h264/webrtc         (video + two-way audio)
```

Video normally comes over a direct WebSocket stream decoded with `MediaCodec`. Turning on audio switches
the session to the firmware's WebRTC mode, the only transport that carries the microphone.

## Known limitations

- Two-way audio uses H.264 over WebRTC; H.265 over WebRTC crashes the current libwebrtc build.
- No STUN/TURN: away from the LAN, reach the KVM through Tailscale or ZeroTier.
- The KVM's self-signed certificate is accepted for that host only, and cleartext HTTP is allowed,
  since KVMs are reached by bare IP and `.local` names.

---

<sub>KVMDroid is an independent project, not affiliated with or endorsed by Sipeed. NanoKVM is a trademark of its respective owner.</sub>
