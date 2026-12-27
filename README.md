<div align="center">
  <img src="assets/levi_dsp_icon.png" width="112" height="112" alt="Levi DSP icon" />
  <h1>Levi DSP</h1>
  <p><strong>Precision audio DSP for Android, built on Booming Music with a native C++ engine and <code>libsoxr</code> 48 kHz resampling.</strong></p>
  <p>
    <a href="#download--install"><strong>⬇ Download Latest</strong></a> ·
    <a href="#screenshots">Screenshots</a> ·
    <a href="#dsp-signal-chain">DSP Engine</a> ·
    <a href="#building-from-source">Build from Source</a>
  </p>
  <p><strong>Android 8.0+ (arm64-v8a)</strong> · <strong>Kotlin &amp; C++</strong> · <a href="LICENSE.txt"><strong>GPL-3.0</strong></a></p>
</div>

**Levi DSP** is a performance-tuned fork of Booming Music (`v1.4.3`, GPL-3.0) featuring a **native C++ DSP engine**, **`libsoxr` 48 kHz resampling**, **FFmpeg FLAC decoding**, **Android 8.1 `.opus` fallback discovery**, **recursive folder artwork caching**, and **low-RAM scrolling optimizations**.

---

## Key Features

- **Native C++ DSP Engine** — Dedicated audio processing pipeline ported for low-overhead mobile playback with `libsoxr` high-quality 48 kHz resampling (and zero-round-trip bypass for native 48 kHz audio).
- **Reliable FLAC & Opus Playback** — Routes FLAC decoding through the bundled FFmpeg audio extension for glitch-free 16-bit and 24-bit playback on Android 8.1+, plus an automatic `.opus` fallback scanner using TagLib metadata caching.
- **IEM-Safe ReplayGain & Limiting** — ReplayGain attenuation, clean `Track`/`Album`/`Off` switching, and Stage 11 safety limiting tuned to prevent sudden loudness spikes on sensitive IEMs.
- **Instant Folder Browsing** — Cached hierarchy navigation with recursive subfolder cover art discovery and real embedded song titles.
- **Format Badges & Smooth Caching** — Inline codec/bitrate badges (`OPUS`, etc.) backed by a bounded, size-bucketed disk thumbnail cache with async writes.
- **Full Booming Music Core** — Material You theming, synced lyrics, tag editor, playlists, folder blacklist/whitelist, and gapless playback.

---

## Screenshots

| Home | Player (48 kHz Opus · DSP) |
| :---: | :---: |
| <img src="assets/screenshots/levi_home.png" alt="Home" width="280"> | <img src="assets/screenshots/levi_player.png" alt="Player (48 kHz Opus · DSP)" width="280"> |

| Parametric M/S EQ & Telemetry | Dattorro Plate Reverb |
| :---: | :---: |
| <img src="assets/screenshots/levi_dsp_eq.png" alt="Parametric M/S EQ & Telemetry" width="280"> | <img src="assets/screenshots/levi_dsp_reverb.png" alt="Dattorro Plate Reverb" width="280"> |

| Folders & Format Badges | Presets & Output Auto-Switch |
| :---: | :---: |
| <img src="assets/screenshots/levi_folders.png" alt="Folders & Format Badges" width="280"> | <img src="assets/screenshots/levi_presets_devices.png" alt="Presets & Output Auto-Switch" width="280"> |

---

## DSP Signal Chain

All DSP stages run in native C++ (`native_audio_engine.cpp`) on a fixed **48 kHz** internal pipeline. Native 48 kHz sources bypass `libsoxr` completely with a single deinterleave/interleave pass.

```mermaid
flowchart TD
    S1["1. ReplayGain / Preamp (IEM-safe pending clamp)"] --> S2["2. libsoxr 48 kHz Resampler (bypassed at 48 kHz)"]
    S2 --> S3["3. M/S Parametric EQ + Bass / Treble Tone Shelves"]
    S3 --> S4["4. ISO 226:2023 Adaptive Loudness"]
    S4 --> S5["5–6. Constant-Power M/S Stereo Width + Balance"]
    S5 --> S7["7. True-Stereo Dattorro Plate Reverb + Wet HPF"]
    S7 --> S8["8. Live Telemetry (Correlation, Side/Mid, Limiter GR)"]
    S8 --> S9["9. Post-Reverb Fade Envelope"]
    S9 --> S10["10. Smoothed Float Master Volume"]
    S10 --> S11["11. 0 dBFS Channel-Linked Safety Limiter"]
```

---

## Levi DSP vs. Upstream Booming Music

| Area | Upstream Booming Music (`v1.4.3`) | Levi DSP |
| :--- | :--- | :--- |
| **DSP engine** | Android system / basic FX | Native C++ chain (M/S PEQ, ISO 226, stereo width, Dattorro reverb, Stage 11 limiter) |
| **Resampling** | OS / AudioTrack default | `libsoxr` 48 kHz (HQ / VHQ, auto-bypass at 48 kHz) |
| **FLAC decoding** | Platform `MediaCodec` | Bundled FFmpeg audio extension (avoids API 27 stutter & 24-bit failures) |
| **`.opus` on Android 8.1** | Ignored by `MediaStore.Audio` | Automatic `OpusFallbackScanner` + TagLib metadata cache |
| **Artwork & folders** | Standard loading | Size-bucketed disk thumbnail cache, recursive folder covers, format badges |
| **Output presets** | Single global state | Saved presets with Wired / USB / BT auto-switch |

---

## Download & Install

1. Grab the latest signed APK from the **Releases** tab on this repository.
2. If upgrading from a debug-signed build, uninstall the previous copy once before installing the signed release.

> [!IMPORTANT]
> **MIUI / Xiaomi (Android 8.1):** When sideloading the signed APK directly, MIUI's custom package installer may block self-signed APKs unless **MIUI Optimization** is temporarily turned off in Developer Options for the install (you can turn it back on immediately afterward).

> [!NOTE]
> **ABI & Platform Support:** The `v1.4.3` release ships **`arm64-v8a` only** (`minSdk 26` / `targetSdk 36`, Android 8.0–16); no `armeabi-v7a` (32-bit) binary is included. Native 16 KB page-size alignment for Android 15/16+ devices has not yet been verified for this build.

---

## Building from Source

### Prerequisites
- **JDK 21** (e.g., Eclipse Temurin 21)
- **Android SDK** (`minSdk 26`, `targetSdk 36`)
- **NDK** `30.0.16248370` & **CMake** `4.4.5`
- **Native/codec deps** (automatically handled by the repo & Gradle): `libsoxr` is vendored in `third_party/soxr/`, FFmpeg decoding uses `org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1`, and metadata reading uses `TagLib`.

### Build Commands
Debug build (`arm64-v8a` only):
```sh
sh gradlew :app:assembleFdroidDebug -PdevArm64Only=true
```

Signed release build (`arm64-v8a` only; requires your own `keystore.properties` and `.jks` file in the repo root, both gitignored):
```sh
sh gradlew :app:assembleFdroidRelease -PdevArm64Only=true -x lintVitalAnalyzeFdroidRelease -x lintVitalFdroidRelease
```

The output APK is written to `app/build/outputs/apk/fdroid/release/` (or `debug/`).

---

## Related Projects

- **PowerDSP** — Native macOS audiophile music player built in pure Swift with a lock-free 64-bit DSP engine and zero external dependencies.
- **[SystemWideDSP](https://github.com/harshv-iit/SystemWideDSP)** — Driverless system-wide audio DSP for macOS and Android (32-band PEQ, M/S width, BS2B crossfeed, Dattorro plate reverb).

---

## Credits

<p align="left">
  <img src="assets/booming_music_icon.png" width="56" height="56" alt="Original Booming Music icon" align="left" hspace="12">
  Forked from <strong>Booming Music</strong> (<code>mardous/BoomingMusic</code>) by Christians Martínez Alvarado. Also built upon Retro Music Player, Gramophone, AutoEq, LRCLib, <code>libsoxr</code>, <code>FFmpeg</code>, and <code>TagLib</code>.
</p>
<br clear="left">

---

## License

```text
GNU General Public License - Version 3

Copyright (C) 2025-2026 Christians Martínez Alvarado (upstream Booming Music)
Copyright (C) 2026 Harshvardhan (Levi DSP modifications)
```

See [LICENSE.txt](LICENSE.txt) for the full GPL-3.0 license text.
