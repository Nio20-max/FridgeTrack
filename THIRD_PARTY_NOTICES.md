# Third-Party Notices & Credits

FridgeTrack is released under the [MIT License](LICENSE) (Copyright (c) 2026 Nio).
This file lists the notable open-source libraries and fonts used by the project, along with
their licenses and upstream project links. Version constraints below reflect what is declared
in `backend/requirements.txt`, `android/app/build.gradle.kts`, `android/build.gradle.kts`,
`web/index.html`, the vendored file headers, and `web/fonts.css`; no versions are invented here.

## Backend (Python)

Declared in `backend/requirements.txt`.

| Library | Declared version | License | Project |
| --- | --- | --- | --- |
| FastAPI | `0.141.1` | MIT | https://github.com/fastapi/fastapi |
| Uvicorn (`uvicorn[standard]`) | `0.51.0` | BSD-3-Clause | https://github.com/encode/uvicorn |
| Pydantic | `2.13.4` | MIT | https://github.com/pydantic/pydantic |
| Starlette *(transitive via FastAPI)* | — | BSD-3-Clause | https://github.com/encode/starlette |
| httpx | `0.28.1` | BSD-3-Clause | https://github.com/encode/httpx |
| pytest *(dev/test only)* | `9.1.1` | MIT | https://github.com/pytest-dev/pytest |

Optional external CLI used by the Instagram Reel recipe importer (documented in `README.md`
and invoked via `shutil.which("yt-dlp")` in `backend/services.py`; not a Python requirement):

| Tool | Version | License | Project |
| --- | --- | --- | --- |
| yt-dlp | not pinned | Unlicense | https://github.com/yt-dlp/yt-dlp |

## Android (Kotlin / Gradle)

Declared in `android/build.gradle.kts` (build plugins) and `android/app/build.gradle.kts`.
All AndroidX / Jetpack Compose artifacts are Apache-2.0 (as declared in their published POMs).

| Library / Plugin | Declared version | License | Project |
| --- | --- | --- | --- |
| Android Gradle Plugin (`com.android.application`) | `8.11.1` | Apache-2.0 | https://developer.android.com/tools |
| Kotlin (`org.jetbrains.kotlin.android`, `org.jetbrains.kotlin.plugin.compose`) | `2.2.20` | Apache-2.0 | https://github.com/JetBrains/kotlin |
| Jetpack Compose BOM (`androidx.compose:compose-bom`) | `2025.12.00` | Apache-2.0 | https://developer.android.com/jetpack/compose |
| Jetpack Compose UI (`ui`, `ui-graphics`, `ui-tooling-preview`, `ui-tooling`, `ui-test-manifest`) | BOM-managed | Apache-2.0 | https://developer.android.com/jetpack/compose |
| Material 3 (`androidx.compose.material3:material3`) | BOM-managed | Apache-2.0 | https://developer.android.com/jetpack/compose/material |
| Material Icons Extended (`androidx.compose.material:material-icons-extended`) | BOM-managed | Apache-2.0 | https://developer.android.com/jetpack/compose |
| Navigation Compose (`androidx.navigation:navigation-compose`) | `2.8.5` | Apache-2.0 | https://developer.android.com/jetpack/compose/navigation |
| Lifecycle (`lifecycle-runtime-ktx`, `lifecycle-runtime-compose`) | `2.8.7` | Apache-2.0 | https://developer.android.com/jetpack/androidx/releases/lifecycle |
| Activity Compose (`androidx.activity:activity-compose`) | `1.10.0` | Apache-2.0 | https://developer.android.com/jetpack/androidx/releases/activity |
| Core KTX (`androidx.core:core-ktx`) | `1.15.0` | Apache-2.0 | https://developer.android.com/jetpack/androidx/releases/core |
| CameraX (`camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-view`) | `1.4.1` | Apache-2.0 *(see note)* | https://developer.android.com/media/camera/camerax |
| OkHttp (`com.squareup.okhttp3:okhttp`) | `4.12.0` | Apache-2.0 | https://github.com/square/okhttp |
| ZXing Core (`com.google.zxing:core`) | `3.5.3` | Apache-2.0 | https://github.com/zxing/zxing |
| tess-two (`com.rmtheis:tess-two`) | `9.1.0` | Apache-2.0 | https://github.com/rmtheis/tess-two |

Bundled OCR training data under `android/app/src/main/assets/tessdata/`:

| Asset | Source | License | Project |
| --- | --- | --- | --- |
| `deu.traineddata`, `eng.traineddata` | `tessdata_fast` (German + English LSTM models) | Apache-2.0 | https://github.com/tesseract-ocr/tessdata_fast |

SHA-256 checksums of the bundled model files (for F-Droid / IzzyOnDroid provenance):

| Asset | SHA-256 |
| --- | --- |
| `android/app/src/main/assets/tessdata/deu.traineddata` | `19d219bbb6672c869d20a9636c6816a81eb9a71796cb93ebe0cb1530e2cdb22d` |
| `android/app/src/main/assets/tessdata/eng.traineddata` | `7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2` |

Notes:
- CameraX POMs additionally declare a **BSD License** for bundled `libyuv` components
  (https://chromium.googlesource.com/libyuv/libyuv/).
- Tesseract OCR engine bundled in `tess-two` and its `tessdata_fast` models are Apache-2.0;
  all barcode and OCR processing runs fully offline with no Google Play Services dependency.

## Web PWA

Self-hosted: `web/index.html` loads no CDN scripts and no Google Fonts stylesheet. All
JavaScript and font files are vendored locally under `web/vendor/` and `web/fonts/`
(referenced by `web/index.html` and `web/fonts.css`).

| Library / Font | Version | Local path | License / credit | Project |
| --- | --- | --- | --- | --- |
| html5-qrcode | `2.3.8` | `web/vendor/html5-qrcode.min.js` | Apache-2.0, minhazav@gmail.com | https://github.com/mebjas/html5-qrcode |
| qrcode-generator | `1.4.4` | `web/vendor/qrcode.min.js` | MIT, Copyright (c) 2009 Kazuhiko Arase | https://github.com/kazuhikoarase/qrcode-generator |
| Inter | not pinned | `web/fonts/inter-latin.woff2`, `web/fonts/inter-latin-ext.woff2` | SIL Open Font License 1.1, Inter Project Authors 2020 | https://github.com/rsms/inter |
| Plus Jakarta Sans | not pinned | `web/fonts/plus-jakarta-sans-latin.woff2`, `web/fonts/plus-jakarta-sans-latin-ext.woff2` | SIL Open Font License 1.1, Plus Jakarta Sans Project Authors 2020 | https://github.com/tokotype/PlusJakartaSans |

## Shout-outs

Huge thanks to the maintainers and contributors of FastAPI, Uvicorn, Pydantic, Starlette,
httpx, pytest, yt-dlp, Kotlin, Jetpack Compose, Material 3, CameraX, ZXing, tess-two, Tesseract, Navigation,
Lifecycle, OkHttp, html5-qrcode, qrcode-generator, Inter, Plus Jakarta Sans, and the wider
open-source Android, Python, and web communities. Your work makes self-hosted projects like
FridgeTrack possible — and thanks to Open Food Facts, Open Beauty Facts, and Open Products Facts
for their open product databases used by the barcode lookup.
