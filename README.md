# Simple HTML to MP4

A lightweight, minimal native Android application (Kotlin) that converts HTML, CSS, and JavaScript animations into H.264 MP4 video files ready for CapCut.

**Workflow:** `PASTE CODE → RUN → PREVIEW → EXPORT MP4`

## Features
- Dark, minimal single-screen interface (`HTML Code Editor`, `RUN`, `RESTART`, `Preview`, `EXPORT MP4`)
- Clipboard actions: Paste, Select All, Clear
- Automatic aspect ratio detection (`16:9`, `9:16`, `1:1`; defaults to `16:9`)
- Automatic animation duration detection:
  - Explicit `window.animationDuration` / `window.DURATION`
  - CSS `animation-duration` + `animation-delay`
  - Web Animations API (`document.getAnimations()`)
  - GSAP global timeline (`gsap.globalTimeline.duration()`)
  - SVG SMIL animations (`<animate>`, `<animateTransform>`, `<set>`)
  - Manual duration input shown **only** when auto-detection fails
- Deterministic frame-by-frame export via `window.renderAt(timeSeconds)` and injected virtual clock (`requestAnimationFrame`, `performance.now()`, `Date.now()`)
- Incremental H.264 MP4 encoding pipeline using **Android WebView + MediaCodec + MediaMuxer**
- Direct save to Android Gallery via **MediaStore** (`Movies/SimpleHtmlToMp4/HTML_Animation_001.mp4`)
- Foreground service + `WakeLock` + storage check + cancellation + temp file cleanup

## Build & Install
1. Open `/home/antigravity/SimpleHtmlToMp4` in Android Studio, or build from CLI:
   ```bash
   gradle assembleDebug
   ```
2. Install the generated APK onto an Android device (API 26+):
   ```bash
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

## Sample Animations
See [`samples/`](./samples/) for test files:
- `01_css_10s.html` — 10-second CSS keyframe animation
- `02_js_20s.html` — 20-second deterministic JS animation (`window.renderAt`)
- `03_svg_30s.html` — 30-second SVG SMIL animation
- `04_canvas.html` — Deterministic HTML5 Canvas animation
