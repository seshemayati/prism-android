# Third-party components / اجزای شخص ثالث

Prism for Android is a personal port of
[FortoGraphy/prism-download-manager](https://github.com/FortoGraphy/prism-download-manager)
(MIT; see [LICENSE](LICENSE)). Phase 4 bundles video tools inside the APK.

## Why bundled (Android W^X)

Modern Android forbids executing files downloaded into app data
(write-xor-execute): an executable must ship inside the APK as a native
library (`lib/arm64-v8a/*.so`, `extractNativeLibs=true`) and run from
`nativeLibraryDir`. Upstream desktop Prism downloads yt-dlp/ffmpeg on
first use with SHA-256 verification; on Android that route cannot exec,
so the same tools are packaged in the APK instead, with SHA-256 pinned
and verified on every build (`build.sh`).

## Bundled artifacts

Source: Maven Central, `io.github.junkfood02.youtubedl-android` **0.18.1**
(the maintained fork of yausername/youtubedl-android), arm64-v8a payloads
only. The AARs are fetched at build time into a cache outside the repo
(`~/workspace/prism-android/tool-cache` locally, `build/tool-cache` in
CI) and verified before packaging:

| Artifact | SHA-256 |
|---|---|
| `library-0.18.1.aar` | `579b5fb480892b1abc2b218c2089699d52759cc8d7ba256bf876453f0365faef` |
| `ffmpeg-0.18.1.aar` | `0a87ffa6cf912b0fe76c1a99b9107f543ee2f247935fae2c71f0822eb7bc5f49` |
| `lib/arm64-v8a/libpython.so` | `58ba29cfc5a6d88281c07b2b480fb1d8cce1b78f280b002347f792cfd9cf5901` |
| `lib/arm64-v8a/libpython.zip.so` | `7edecb6c9bd3a94456168d44911d8aea9f917bedef90c320a29500d92ac3eb62` |
| `lib/arm64-v8a/libqjs.so` | `a0fe160a8cd76eec34132f945664856e96687d701e3b1ff28dff44ea1fad13bc` |
| `lib/arm64-v8a/libffmpeg.so` | `1b8d5c371ea79e6e7a1930b31f2ad6a2731e48d75ceddc9c36dffda6e0092401` |
| `lib/arm64-v8a/libffmpeg.zip.so` | `4664a895283f9f31786be39b0c484c1f96631f02c7c7f9c70a4a4a2da324a092` |
| `lib/arm64-v8a/libffprobe.so` | `a4d4a6d1562aa87934e99ee1a43f8090ec1040659cedb667d6edf3aa08408c5e` |
| `assets/ytdlp` (yt-dlp 2025.11.12 zipapp) | `89a0d9058ea9018e380b7771898ff46e393a1986dcd13fef331693c87ce1fca4` |

The `.zip.so` files are plain zip payloads (shared libraries + Python
stdlib) named `.so` so the installer extracts them; the app unpacks
them once into its private storage and recreates their symlinks.
Executables (`libpython.so`, `libffmpeg.so`, `libffprobe.so`,
`libqjs.so`) are AArch64 ELF, verified at build time.

## Licenses

- **youtubedl-android** (packaging/wrapper): GPL-3.0 (per its Maven POM).
- **FFmpeg** 7.1 build (libavcodec 61.19.101) with libx264/libx265-class
  components: GPL (FFmpeg itself is LGPL-2.1+; this build enables GPL
  components such as x264). Source: ffmpeg.org; build recipe:
  youtubedl-android `BUILD_FFMPEG.md` (Termux packages).
- **yt-dlp** 2025.11.12: Unlicense (public domain dedication).
- **Python** 3.12: PSF License.
- **QuickJS** (`libqjs.so`, yt-dlp JS runtime): MIT.
- Bundled shared libraries (OpenSSL, libvpx, libaom, dav1d, opus,
  mp3lame, ass, etc.) keep their own licenses (mostly BSD/MIT/LGPL);
  they come from the Termux package set via youtubedl-android.

## Phase 5: no new bundled code

Hugging Face support talks to the public Hugging Face HTTP API
(huggingface.co or the configured mirror); no Hugging Face code is
bundled. Prism Send is an original Java implementation of the open
LocalSend protocol (v2), mirroring upstream Prism's `crates/prism-send`
behaviour (MIT, like the rest of the port); no LocalSend app code is
bundled. Phase 5 adds no external dependencies — the app remains
zero-dependency native Java.

This is a personal-use build. If the APK is ever distributed publicly,
the GPL components require offering corresponding source and licensing
the combined work accordingly — do not publish it as-is without that.

## Verification limits

The build VM is x86_64 and cannot execute the arm64 binaries. Verified
here: artifact hashes, ELF architecture, APK packaging/alignment,
command construction (unit tests). **On-device exec of ffmpeg/yt-dlp
is unverified until the APK is installed on a phone.**

## Icons: Lucide

All UI icons are [Lucide](https://lucide.dev) icons, taken from the
`lucide-static` npm package **v1.97.0**
(`https://unpkg.com/lucide-static@1.97.0/icons/<name>.svg`, fetched
2026-12-30) and converted from SVG to Android vector drawables in
`app/src/main/res/drawable/ic_*.xml`: the 24x24 viewBox, stroke width 2
and round line caps/joins are preserved, `stroke="currentColor"` became
a white stroke that the UI tints from the theme at runtime, and
directional icons carry `android:autoMirrored="true"` for RTL. No icon
font or glyph characters are used. Icons included (94):

alarm-clock, app-window, archive, arrow-down, arrow-down-to-line, arrow-down-wide-narrow, arrow-right-left, arrow-up, arrow-up-from-line, battery-charging, bell, book-open, calendar, calendar-clock, check, check-check, chevron-left, circle, circle-check, clapperboard, clipboard-paste, clock, contrast, copy, cpu, database, disc-3, download, ellipsis-vertical, eraser, external-link, file, file-code, file-down, file-plus, file-text, file-up, flag, folder, folder-open, folder-plus, gauge, gem, globe, heart, history, hourglass, house, image, info, key-round, languages, layers, layout-grid, link, list, list-checks, list-filter, list-plus, lock, magnet, message-square, minimize-2, minus, moon, music, package-open, pause, pencil, play, plus, refresh-cw, rotate-ccw, save, scissors, search, send, settings, share-2, shield, shield-check, sliders-horizontal, sparkles, square, star, sun, trash-2, trending-up, triangle-alert, wifi, wifi-off, wrench, x, zap.

Lucide is ISC-licensed; some icons derive from the Feather project
(MIT). Full license text, as shipped in the package:

```
ISC License

Copyright (c) 2026 Lucide Icons and Contributors

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.

---

The following Lucide icons are derived from the Feather project:

airplay, alert-circle, alert-octagon, alert-triangle, aperture, arrow-down-circle, arrow-down-left, arrow-down-right, arrow-down, arrow-left-circle, arrow-left, arrow-right-circle, arrow-right, arrow-up-circle, arrow-up-left, arrow-up-right, arrow-up, at-sign, calendar, cast, check, chevron-down, chevron-left, chevron-right, chevron-up, chevrons-down, chevrons-left, chevrons-right, chevrons-up, circle, clipboard, clock, code, columns, command, compass, corner-down-left, corner-down-right, corner-left-down, corner-left-up, corner-right-down, corner-right-up, corner-up-left, corner-up-right, crosshair, database, divide-circle, divide-square, dollar-sign, download, external-link, feather, frown, hash, headphones, help-circle, info, italic, key, layout, life-buoy, link-2, link, loader, lock, log-in, log-out, maximize, meh, minimize, minimize-2, minus-circle, minus-square, minus, monitor, moon, more-horizontal, more-vertical, move, music, navigation-2, navigation, octagon, pause-circle, percent, plus-circle, plus-square, plus, power, radio, rss, search, server, share, shopping-bag, sidebar, smartphone, smile, square, table-2, tablet, target, terminal, trash-2, trash, triangle, tv, type, upload, x-circle, x-octagon, x-square, x, zoom-in, zoom-out

The MIT License (MIT) (for the icons listed above)

Copyright (c) 2013-present Cole Bemis

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

---

## Xiaomi HyperIsland focus-notification payload format

The `miui.focus.param` JSON shape, `miui.focus.pics` / `miui.focus.actions`
bundle conventions and the canShowFocus check follow Xiaomi's
focus-notification protocol as documented by the open-source
HyperIsland ToolKit (https://github.com/D4vidDf/HyperIsland-ToolKit).
No ToolKit code is included; the payload builder
(`core/HyperIslandPayload.java`) is original code written from the
documented format.
