<div align="center">

<img src="assets/levi_dsp_icon.png" width="144" height="144" alt="Levi DSP icon">

# Levi DSP

### Precision audio DSP for Android. Built on Booming Music.

**License:** [GPL-3.0](LICENSE.txt)

</div>

**Levi DSP** is a performance-tuned fork of Booming Music (`v1.4.3`, GPL-3.0) with a native C++ DSP engine, `libsoxr` 48 kHz resampling, FFmpeg FLAC decoding, Android 8.1 `.opus` fallback discovery, recursive folder artwork caching, and low-RAM scrolling optimizations.

> [!IMPORTANT]
> **MIUI / Xiaomi (Android 8.1):** When sideloading the signed APK directly, MIUI's custom package installer may block self-signed APKs unless **MIUI Optimization** is temporarily turned off in Developer Options for the install (you can turn it back on immediately afterward).

## Key Features

- **Native C++ DSP Engine** — Dedicated audio processing pipeline ported for low-overhead mobile playback with `libsoxr` high-quality 48 kHz resampling (and zero-round-trip bypass for native 48 kHz audio).
- **Reliable FLAC & Opus Playback** — Routes FLAC decoding through the bundled FFmpeg audio extension for glitch-free 16-bit and 24-bit playback on Android 8.1+, plus an automatic `.opus` fallback scanner using TagLib metadata caching.
- **IEM-Safe ReplayGain & Limiting** — ReplayGain attenuation, clean `Track`/`Album`/`Off` switching, and Stage 11 safety limiting tuned to prevent sudden loudness spikes on sensitive IEMs.
- **Instant Folder Browsing** — Cached hierarchy navigation with recursive subfolder cover art discovery and real embedded song titles.
- **Format Badges & Smooth Caching** — Inline codec/bitrate badges (`OPUS`, etc.) backed by a bounded, size-bucketed disk thumbnail cache with async writes.
- **Full Booming Music Core** — Material You theming, synced lyrics, tag editor, playlists, folder blacklist/whitelist, and gapless playback.

## Screenshots

<div align="center">
<table>
<tr>
<td align="center" width="33%"><img src="assets/screenshots/levi_home.png" alt="Home" width="220"/><br/><sub><b>Home</b></sub></td>
<td align="center" width="33%"><img src="assets/screenshots/levi_player.png" alt="Expressive Player" width="220"/><br/><sub><b>Player (48 kHz Opus · DSP)</b></sub></td>
<td align="center" width="33%"><img src="assets/screenshots/levi_folders.png" alt="Folders and Opus badges" width="220"/><br/><sub><b>Folders &amp; Format Badges</b></sub></td>
</tr>
<tr>
<td align="center" width="33%"><img src="assets/screenshots/levi_dsp_eq.png" alt="Native DSP Parametric M/S EQ" width="220"/><br/><sub><b>Parametric M/S EQ &amp; Telemetry</b></sub></td>
<td align="center" width="33%"><img src="assets/screenshots/levi_dsp_reverb.png" alt="Native DSP Plate Reverb" width="220"/><br/><sub><b>Dattorro Plate Reverb</b></sub></td>
<td align="center" width="33%"><img src="assets/screenshots/levi_presets_devices.png" alt="Presets and Devices" width="220"/><br/><sub><b>Presets &amp; Output Auto-Switch</b></sub></td>
</tr>
</table>
</div>

## Download & Install

1. Grab the latest signed APK from the **Releases** tab on this repository (`arm64-v8a` for most modern phones).
2. If upgrading from a debug-signed build, uninstall the previous copy once before installing the signed release.

## Credits

<p align="left">
  <img src="assets/booming_music_icon.png" width="56" height="56" alt="Original Booming Music icon" align="left" hspace="12">
  Forked from <strong>Booming Music</strong> (<code>mardous/BoomingMusic</code>) by Christians Martínez Alvarado. Also built upon Retro Music Player, Gramophone, AutoEq, LRCLib, <code>libsoxr</code>, <code>FFmpeg</code>, and <code>TagLib</code>.
</p>
<br clear="left">

## License

```
GNU General Public License - Version 3

Copyright (C) 2025-2026 Christians Martínez Alvarado (upstream Booming Music)
Copyright (C) 2026 Harshvardhan Banerjee (Levi DSP modifications)
```

See [LICENSE.txt](LICENSE.txt) for the full GPL-3.0 license text.
