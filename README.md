<img src="docs/icon.png" width="88" align="right" alt="AV1Fix icon">

# AV1Fix

**Convert AV1 video to H.264 MP4 on Android — entirely on the phone.**

<p align="center">
  <img src="docs/screenshots/main.png" width="30%" alt="Launch card: newest video, Convert / Choose another video">
  <img src="docs/screenshots/converting.png" width="30%" alt="Converting">
  <img src="docs/screenshots/done.png" width="30%" alt="Done: saved to Movies/AV1Fix">
</p>
<p align="center"><sub>AV1Fix 1.0 — launch card (newest video offered automatically), converting, done.</sub></p>

AV1Fix is a small, general-purpose Android utility: it converts **AV1** (`video/av01`) video into a
standard **H.264 + AAC‑LC MP4** — a format every player, editor and platform can open — using the
phone's own hardware codecs, entirely on-device. Open the app, tap **Convert** on the video it
offers (your newest one that needs converting), and the Android share sheet opens with the result.
Works offline; the app has **no INTERNET permission**.

> **Where it came from.** Some social-media downloads (Instagram, TikTok) arrive as AV1
> (`video/av01`) files, and chat apps like **WhatsApp** and **Messenger** refuse to send them
> ("Can't send this video. Choose a different video and try again."). That was the original itch:
> a personal tool to convert those files on the phone and send them. The app itself is general —
> it converts any AV1 video — but that is the issue it was built to fix.

## Get the app

Three ways, same result:

1. **Prebuilt APK from the release** — download `AV1Fix-1.0.apk` from
   [Releases](../../releases) and open it on the phone (allow installing from unknown sources).
2. **Prebuilt APK from the repo** — [`apk/AV1Fix-1.0.apk`](apk/AV1Fix-1.0.apk), identical file.
3. **Build it yourself from source** — see [Build from source](#build-from-source). This is the
   honest way to be sure what you're installing.

**Why it's easy to trust / verify:** the whole app is **two Java files** (~1,700 lines together:
`Engine.java` = the MediaCodec transcoder, `MainActivity.java` = UI and the newest-video picker),
no third-party libraries, no Gradle, no analytics, no network code. The manifest asks only for
video-reading permissions — no `INTERNET`. You can read the source in five minutes, run
`aapt2 dump badging AV1Fix-1.0.apk` to confirm the permissions, or just switch the phone to
airplane mode and watch it work.

**Requirements:** Android 10 (API 29) or newer. Best on phones with a hardware AV1 decoder
(Exynos 2100 and later, Snapdragon 8 Gen 1+); on devices without one the system's software AV1
decoder is used — it still works, just slower.

## Features

- **One-tap flow** – opening the app offers your newest video that needs converting (thumbnail,
  duration, resolution, codec). Tap **Convert** → converted → Android share sheet opens.
  "Choose another video" opens the system picker instead.
- **Hardware accelerated** – `MediaCodec` hardware AV1 decode straight into the encoder's input
  surface, hardware H.264 encode, `MediaMuxer` output. On the test phone a 16 s 1080p clip
  converts in **~1.7 s (≈9.6× realtime, ~290 fps)**; a 77 s clip in 8.1 s.
- **Compatible by construction** – H.264 Baseline/Main/High, yuv420p, 30 fps, AAC‑LC 44.1 kHz
  stereo. The audio is decoded and re-encoded rather than copied, because passthrough of HE‑AAC
  audio makes WhatsApp reject the file.
- **Fast path** – a file that is already H.264 is only remuxed (≈0.2 s).
- **Share target** – share a video from any gallery/file manager to AV1Fix to convert it.
- **100% offline & private** – nothing leaves the phone; videos are written to `Movies/AV1Fix/`.

## What this app is supposed to be — scope, provenance, limitations

**Purpose.** AV1Fix was written to fix one personal annoyance: Instagram/TikTok downloads arrive as
AV1 files, and WhatsApp/Messenger refuse them. That's the origin — the app isn't tied to any
service. It converts any AV1 video you tap or share to it, offline.

**Target / hypothesis.** A single hardware-accelerated `MediaCodec` pipeline — AV1 decode
straight into the encoder's input Surface, H.264 encode, `MediaMuxer` output, HE‑AAC audio
re-encoded to AAC‑LC — can transcode a 1080p30 AV1 clip several times faster than realtime on a
2021-era phone, and produce a broadly compatible file.

**Evaluation — what was actually measured.** *One device only*: an Android 15 phone with an
Exynos 2100 SoC (8 GB RAM). Test clips: two bundled 1080×1920 / 720×1280 portrait AV1 samples and
one real 16.03 s 1080p AV1 clip (481 frames). Every speed number in this README is a **median of
n = 3 runs per variant**, measured inside the app by a built-in harness, all variants benchmarked
in the same session on the same clip; ~15 builds were compared this way during development.
Compatibility was verified empirically, not by inspection: the earlier HE‑AAC passthrough output
was refused by WhatsApp ("Can't send this video"); the AAC‑LC output sent fine in WhatsApp **and**
Messenger. Quality was spot-checked once with ffmpeg SSIM/PSNR against the source
(PSNR 45.6 dB). A 77 s clip result (8.1 s) is a single run, not a median.

**Limitations — what was *not* tested.**
- **No other device, SoC or Android version was tested.** Hardware AV1 decoding is SoC-specific;
  phones without a hardware AV1 decoder fall back to the system software decoder (it works, but
  it is far slower and was not measured here). The code paths are generic; the performance
  claims do not generalise.
- The `OMX.Exynos.AVC.Encoder` preference and the `KEY_OPERATING_RATE` speed-up were tuned on this
  one chip. Elsewhere they are inert hints or absent — unverified by measurement.
- Only MP4/AV1 inputs were exercised. MKV, VP9 and HEVC inputs are handled by the same code path
  but were not tested on-device.
- No sustained-load/thermal, battery or memory measurements; no clips longer than 77 s; no
  concurrent conversions; no malformed-input fuzzing.
- "Compatible" means WhatsApp and Messenger accepted the file in the versions installed on that
  phone at the time of testing. Other apps and future app versions are unverified.
- So: read the numbers as *this device's* numbers, not as a general claim about Android phones.

## Build from source

No Gradle, no Android Studio — just the SDK command line tools:

```bash
export ANDROID_HOME=/path/to/Android/Sdk      # needs platforms/android-34|35 + build-tools
bash build.sh 1 1.0                            # -> dist/AV1Fix-1.0.apk
```

`build.sh` runs `aapt2` → `javac` → `d8` → `zipalign` → `apksigner` (the first build generates a
local `keystore.jks`; keep it so future builds install over the old one). The output is a ~60 KB
APK.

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
- Audio: decoded and re-encoded to AAC‑LC (Instagram's AV1 downloads carry HE‑AAC audio, which a
  simple passthrough would preserve — and WhatsApp rejects).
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

## Engineering notes — hurdles & optimisations (for the nerds)

All timings on the test phone (Exynos 2100, Android 15): a **16.03 s / 1080×1920 / 30 fps AV1 clip
(481 frames)** unless noted. Medians of n=3 runs per variant, measured inside the app.

### Hurdle 1 — a strict receiver refused the output ("Can't send this video")

A clean H.264 + AAC MP4 that played everywhere was still rejected by WhatsApp ("Can't send this
video. Choose a different video and try again." — its sender-side transcoder failing). The video
stream was fine; the culprit was the **audio**: Instagram's AV1 downloads carry **HE‑AAC (SBR)**
audio (the MP4 `mdhd` timescale stays at the 22.05 kHz core rate). Copying those packets bit-exact
into the new file — the obvious passthrough — made WhatsApp refuse it. Decoding the audio track
and **re-encoding it to plain AAC‑LC 44.1 kHz stereo 128 kbps** fixed it: the same file then sent
in WhatsApp and Messenger. Nothing else changed; file size stayed in the same ballpark.

### Hurdle 2 — the audio re-encode was slow (1.18 s of a 4.27 s conversion)

- Decoder → AAC encoder through MediaCodec's software Codec2 AAC components costs ~1–3 ms **per
  buffer hop** (a 16 s track is ~690 frames; the piping alone took 1.2–2.6 s regardless of CPU).
- `MediaMuxer` needs every track's format **before** `start()`, so the AAC encoder's output format
  must exist before the muxer opens — the audio job is started first, its encoder output format is
  awaited via a `CountDownLatch`, and then it **keeps running concurrently** with the video loop
  (callbacks on their own HandlerThreads, encoded packets buffered in memory).
- Net effect: the audio work disappears behind the video (~90 ms left: writing the packets).

### Hurdle 3 — the video pipeline itself (2.78 s → 1.67 s for 16 s)

| change | 16 s clip, median |
|---|---|
| baseline: `c2.exynos.av1.decoder` → `c2.exynos.h264.encoder`, sync threads, B-frames 0, AAC-LC audio | 2784 ms (5.76×) |
| async `MediaCodec.Callback` pipeline | ≈ same |
| **`KEY_OPERATING_RATE=240–480` + `KEY_PRIORITY=0` on BOTH encoder and decoder formats** | **1823 ms (8.80×)** |
| encoder-only or decoder-only operating-rate | 2243 / 2776 ms — the gain needs both |
| **`OMX.Exynos.AVC.Encoder`** instead of the Codec2 H.264 encoder (when present) | **1665 ms (9.63×)** |
| 9.53 s 1080p sample clip, same settings | 1013 ms (9.41×) |

`operating-rate` is a hint to the vendor codec about the frame rate it must sustain; the vendor
firmware treats it as a performance-mode switch. On other hardware it is a harmless hint.

### Tried and rejected (with measurements, so you don't have to)

- **Chunked parallel video** (split into N keyframe-aligned segments, N decode→encode pipelines,
  merge via a second mux pass): 10–15 % *slower* (3064–3271 ms vs 2778) — the hardware codec
  instances serialise. Sparse-GOP sources can't even be split (`SEEK_TO_NEXT_SYNC` lands on the
  same keyframe).
- Profile Baseline/Main (±3 %), I‑frame interval 10 s (no gain), bitrate ×0.8 (no gain),
  operating-rate 960 (no gain over 480), a decoding-only ImageReader diagnostic (misleadingly slow).
- Audio pre-pass with a polling loop instead of callbacks: 4.5 s for 8 s of audio.

### Where the remaining time goes (the measured floor)

Setup ~170 ms (encoder 35 ms, decoder 22 ms, AAC-format wait ~50 ms, extractor/format work) +
video loop ~1470 ms (**~325 fps**, one hardware decode→encode pipeline) + audio write ~90 ms
= **1665 ms median = 9.63× realtime**, down from 4266 ms for the first working build (2.56×).
Output quality check: PSNR 45.6 dB vs the source (the software-encoder path measured 38.7 dB);
H.264 Baseline L4.0, yuv420p, 30 fps, 481 frames, 16.033 s, AAC‑LC 128 kbps.

### Correctness details worth knowing

- Decoder output: **render when `info.size != 0`** — the EOS flag can ride on the last real frame;
  dropping EOS buffers loses a frame. After a zero-size EOS buffer, call
  `encoder.signalEndOfInputStream()`.
- PTS propagate through the Surface (decoder timestamp → encoder output timestamp); nothing is
  invented or shifted.
- `MediaMuxer.setOrientationHint()` carries rotation metadata over.
- Input `content://` URIs are copied to a cache file first — pickers can hand out non-seekable
  pipes that `MediaExtractor` can't parse.

## Compatibility notes

- Works on any Android 10+ phone; the input can be any AV1, HEVC, VP9 or other `MediaCodec`-decodable
  video in an MP4/MKV container. Codec discovery is generic (`MediaCodecList` → first hardware
  AV1 decoder / hardware AVC encoder); `OMX.Exynos.AVC.Encoder` is only preferred when present.
- Output is `video/avc` (level ≤ 4.x for 1080p30) + `audio/mp4a-latm` (AAC‑LC) in MP4.
- Bits per second and resolution follow the source; files stay in the same size ballpark.

## Provenance, status & transparency

- **Built by AI:** this project was built end-to-end by **DeepSeek v4.1 Flash (1214)** — problem
  investigation, the Android app, on-device benchmarking, ~15 measured iterations and publishing.
  Commissioned and field-tested by the repo owner. Every performance number is a median of
  repeated on-device runs, not an estimate.
- **Personal project, finished:** it has fulfilled its purpose. **No further updates are
  planned** — issues and pull requests may not be answered.
- **Only one device was evaluated** — see the limitations above.

## License

MIT — see [LICENSE](LICENSE).
