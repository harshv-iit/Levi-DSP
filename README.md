<div align="center">
  <img src="assets/levi_dsp_icon.png" width="112" height="112" alt="Levi DSP icon" />
  <h1>Levi DSP</h1>
  <p><strong>Precision audio DSP for Android with a native C++ engine and <code>libsoxr</code> 48 kHz resampling.</strong></p>
  <p>
    <a href="https://github.com/harshv-iit/Levi-DSP/releases/latest"><strong>⬇ Download Latest</strong></a> ·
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
