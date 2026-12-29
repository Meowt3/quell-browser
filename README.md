<div align="center">

# Quell Browser

**Fast, lightweight Android browser powered by custom ThinLTO GeckoView Lite 162 + Rust.**

[![English](https://img.shields.io/badge/lang-English-1f6feb?style=for-the-badge)](README.md)
[![Русский](https://img.shields.io/badge/lang-%D0%A0%D1%83%D1%81%D1%81%D0%BA%D0%B8%D0%B9-444?style=for-the-badge)](README.ru.md)
[![Release](https://img.shields.io/github/v/release/Meowt3/quell-browser?style=for-the-badge&color=2ea043)](https://github.com/Meowt3/quell-browser/releases)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84?style=for-the-badge)](https://github.com/Meowt3/quell-browser/releases)

</div>

---

## Screenshots

<p align="center">
  <img src="docs/screenshots/01_onboarding_welcome.png" width="18%" alt="Onboarding & Languages" />
  <img src="docs/screenshots/02_onboarding_theme.png" width="18%" alt="Theme & Accent" />
  <img src="docs/screenshots/03_onboarding_toolbar.png" width="18%" alt="Toolbar Position" />
  <img src="docs/screenshots/04_home.png" width="18%" alt="Home Screen" />
  <img src="docs/screenshots/05_settings.png" width="18%" alt="Settings" />
</p>

---

## Highlights

- **Custom GeckoView Lite 162 Engine (`ThinLTO + -Os + Safe ICF`)** — compiled from source without telemetry, CrashReporter, PDF.js, or Pocket bloat (`libxul.so` reduced to **133.58 MiB**, APK **160.9 MiB**).
- **Rust Native Core (`libquell_core.so`)** — SQLite storage, omnibox security, memory governor, adblock engine, CRX3 converter, and inline translator in a single 16 KB-aligned library.
- **Chrome & Firefox Extensions + UserScripts** — install directly from Chrome Web Store (on-device CRX3 → XPI conversion + MV3 shim), Firefox AMO, or `.user.js` scripts.
- **Quell Shield v2** — uBlock Origin / Brave-style ad, tracker, popunder & redirect blocker with **39,000+ auto-updating rules**, `$popup` / `$document` / `:has()` cosmetic filtering, and click-hijack protection.
- **Rust Inline Page Translator** — in-place DOM translation preserving links & formatting with 1-tap restore and **0 B idle RAM**.
- **Built-in Quell Dark Reader** — lightweight Dynamic CSS + Filter+ dark mode with native-dark auto-detection, Standard / AMOLED / Warm palettes, per-site toggles, and **0 B idle RAM** (no heavy extension needed).
- **Native Plume UI** — Dark / AMOLED / Light themes, custom accents & home wallpaper, Top/Bottom toolbar, 6-step First-Run Setup Wizard, and **13 UI languages** (auto-follows Android system locale).

---

## Benchmarks (Measured on Android ARM64)

| Metric | Quell v1.0.0 (`arm64-v8a`) |
| :--- | :--- |
| **APK Size** | **160.9 MiB** (`classes.dex` 4.1 MiB via R8, stripped `omni.ja` 7.5 MiB) |
| **Cold Start** | **~230–300 ms** |
| **Settled RAM (PSS)** | **~177 MiB** (Main 102 MiB + GPU 46 MiB + Tab 29 MiB) |
| **Quell Shield Rules** | **39,200+** rules (5 auto-updating lists, `10k` checks in `66 ms`) |

---

## Download

Grab the APK matching your device architecture from [**GitHub Releases**](https://github.com/Meowt3/quell-browser/releases):

| APK | Architecture | Recommended For |
| :--- | :--- | :--- |
| `Quell-v1.0.0-arm64-v8a.apk` | 64-bit ARM (`arm64-v8a`) | Most modern Android phones *(uses custom ThinLTO GeckoView Lite)* |
| `Quell-v1.0.0-armeabi-v7a.apk` | 32-bit ARM (`armeabi-v7a`) | Older 32-bit Android devices |
| `Quell-v1.0.0-x86_64.apk` | 64-bit x86 (`x86_64`) | Emulators, Chromebooks, x86_64 tablets |
| `Quell-v1.0.0-universal.apk` | Multi-ABI (`arm64-v8a` + `armeabi-v7a` + `x86_64`) | Works on any Android 8.0+ device |

---

## Build From Source

```bash
# 1. Run Rust tests
cd rust && cargo test --workspace

# 2. (Optional) Swap in custom ThinLTO GeckoView Lite AAR
./android/use_custom_geckoview.sh /path/to/geckoview-quell-arm64-v8a-162.0.2.aar

# 3. Build signed 16 KB-aligned APK
./android/build.sh
```

---

## Credits & Upstream Projects

Quell builds on top of the following open-source projects and community filter lists:

| Component | Upstream Repository / Source | Usage |
| :--- | :--- | :--- |
| **GeckoView 162** | [mozilla-firefox/firefox](https://github.com/mozilla-firefox/firefox) | Web rendering engine & WebExtensions runtime |
| **Quell GeckoView Lite Builder** | [Meowt3/quell-geckoview](https://github.com/Meowt3/quell-geckoview) | Custom ThinLTO + `-Os` + Safe ICF GeckoView build pipeline |
| **AdGuard Filter Lists** | [AdguardTeam/FiltersRegistry](https://github.com/AdguardTeam/FiltersRegistry) | AdGuard Russian & AdGuard Mobile Ads filter lists |
| **uBlock Origin uAssets** | [uBlockOrigin/uAssets](https://github.com/uBlockOrigin/uAssets) | uBlock Filters & uBlock Badware Risks lists |
| **Peter Lowe's Adlist** | [pgl.yoyo.org/adservers](https://pgl.yoyo.org/adservers/) | Ad & tracking server blocklist |
| **Dark Reader** | [darkreader/darkreader](https://github.com/darkreader/darkreader) | Inspiration for built-in Dynamic luminance tone-mapping, native-dark detection & Filter+ media preservation |
| **AndroidX & Media3** | [androidx/androidx](https://github.com/androidx/androidx) | Core Android compatibility & media playback |
| **Google R8** | [r8.googlesource.com/r8](https://r8.googlesource.com/r8) | Bytecode shrinking, optimization & DEX compilation |
| **Rust Crates** | [rusqlite](https://github.com/rusqlite/rusqlite), [serde](https://github.com/serde-rs/serde), [url](https://github.com/servo/rust-url), [zip](https://github.com/zip-rs/zip2), [RustCrypto](https://github.com/RustCrypto) | Native storage, JSON, URL parsing, CRX3/XPI ZIP & signature verification |
