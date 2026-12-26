# AV1Fix

**AV1 → H.264 video converter for Android that runs entirely on the phone.**

Instagram and TikTok often hand you **AV1** (`video/av01`) video downloads. WhatsApp and Messenger
refuse to send them. AV1Fix converts them on-device into a plain **H.264 + AAC-LC MP4** those
apps (and every gallery) accept, using the phone's own hardware video codecs.

## Features

- **One-tap flow** – opening the app offers your newest video that needs converting (with
  thumbnail, duration, resolution, codec). Tap **Convert** → converted → Android share sheet opens.
  "Choose another video" opens the system picker instead.
- **Hardware accelerated** – `MediaCodec` hardware AV1 decode straight into the encoder's input
  surface, hardware H.264 encode, `MediaMuxer` output. On a Galaxy S21 (Exynos 2100) a 16 s 1080p
  clip converts in **~1.7 s (≈9.6× realtime, ~290 fps)**; a 77 s clip in 8.1 s.
- **Compatible by construction** – H.264 Baseline/Main/High, yuv420p, 30 fps, AAC‑LC 44.1 kHz stereo
  (re-encoded from the source so HE‑AAC audio doesn't trip WhatsApp's sender-side transcoder).
- **Fast path** – a file that is already H.264 is only remuxed (≈0.2 s).
- **Share target** – share a video from any gallery/file manager to AV1Fix to convert it.
- **100% offline & private** – the app has **no INTERNET permission**. Nothing leaves the phone.
  Videos are written to `Movies/AV1Fix/`.

## Install

1. Grab the prebuilt APK from [`apk/AV1Fix-1.0.apk`](apk/AV1Fix-1.0.apk).
2. Open it on the phone and allow installing from unknown sources.
3. Open AV1Fix once, allow access to videos, done.

Requirements: **Android 10 (API 29) or newer**. Best on phones with a hardware AV1 decoder
(Samsung Exynos 2100 and later, Snapdragon 8 Gen 1+); on devices without one the system's
software AV1 decoder is used — it still works, just slower.

## Build from source

No Gradle, no Android Studio — just the SDK command line tools:

```bash
export ANDROID_HOME=/path/to/Android/Sdk      # needs platforms/android-34|35 + build-tools
bash build.sh 1 1.0                            # -> dist/AV1Fix-1.0.apk
```

`build.sh` runs `aapt2` → `javac` → `d8` → `zipalign` → `apksigner` (the first build generates a
local `keystore.jks`; keep it so future builds install over the old one).

## How it works

```
MediaExtractor (video) → MediaCodec decoder (video/av01)
                              │  frames rendered to the encoder's input Surface (no copies)
                              ▼
                        MediaCodec encoder (video/avc) ──► MediaMuxer ──► Movies/AV1Fix/<name>_h264.mp4
MediaExtractor (audio) → decode → AAC-LC encode (concurrent job, hidden behind the video) ──┘
```

- Encoder: video/avc, VBR, ~1.6× the source bitrate (cap 8 Mbps @1080p / 4 Mbps @720p), 2 s
  I‑frame interval, no B‑frames.
- `MediaFormat.KEY_OPERATING_RATE` (480) + `KEY_PRIORITY 0` on both codecs and preferring the
  vendor OMX AVC encoder when present (`OMX.Exynos.AVC.Encoder` on Samsung) are the measured
  speed levers — see the code comments in `Engine.java`.
- Audio: decoded and re-encoded to AAC‑LC. The original Instagram audio is usually HE‑AAC, which
  is copied bit-for-bit into the MP4 by naive remuxers — and then messaging apps reject the file.
- Rotation metadata is preserved; output goes through `MediaStore` so it shows up in the gallery.

Source layout:

```
app/AndroidManifest.xml
app/java/app/av1fix/Engine.java         MediaCodec transcoder
app/java/app/av1fix/MainActivity.java   UI, newest-video picker, share sheet
app/res/                                icon, strings
apk/AV1Fix-1.0.apk                      prebuilt, signed
build.sh                                manual SDK build (aapt2/javac/d8/apksigner)
```

## Compatibility notes

- Works on any Android 10+ phone; the input can be any AV1, HEVC, VP9 or other `MediaCodec`-decodable
  video in an MP4/MKV container.
- Output is `video/avc` (level ≤ 4.x for 1080p30) + `audio/mp4a-latm` (AAC‑LC) in MP4.
- Bits per second and resolution follow the source; files stay in the same size ballpark.

## License

MIT — see [LICENSE](LICENSE).
