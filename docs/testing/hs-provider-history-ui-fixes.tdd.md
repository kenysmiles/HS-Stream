# HS provider, history, catalog, and UI fixes: TDD evidence

Date: 2026-07-21

## RED

Focused tests failed before production changes for the expected reasons:

- `YanHH3DHtmlParserTest` referenced the missing `parsePlayerSources` boundary.
- `HsBuiltInProviderIdentityTest` referenced the missing built-in identity boundary.
- `HsRequestedFixesRegressionTest` referenced the missing plugin catalog policy; the
  existing 80dp adaptive-icon foreground and missing KKPHIM language catalogs were
  also outside the requested contract.

## GREEN

Focused tests passed after implementation:

- YANHH3D `data-obf` HLS and JavaScript MP4 wrapper extraction.
- Stable, unique built-in provider IDs and strict custom-history scoping.
- No internal-name blacklist for the adaden YanHH3D/KKPhim extensions.
- 64dp adaptive icon foreground safe zone.
- KKPHIM thuyết-minh and lồng-tiếng catalog entries.

## Broader verification

- Full `:app:testStableStandardDebugUnitTest`: `BUILD SUCCESSFUL`; 28 tests,
  0 failures, 0 errors.
- `:app:compileStableStandardDebugAndroidTestKotlin`: `BUILD SUCCESSFUL`.
- Standard and Q10 Lite release assembly: `BUILD SUCCESSFUL` after R8, resource
  optimization, packaging, and signing validation.
- `ReleasePluginAbiTest`: `BUILD SUCCESSFUL` for both newly built universal APKs;
  this includes `Lkotlin/collections/SetsKt;` and the other plugin runtime ABI
  descriptors protected from R8 removal.
- Live adaden repository: 9/9 artifacts downloaded; 9/9 declared sizes and
  SHA-256 hashes matched.
- Live YANHH3D smoke check: the current episode wrapper decoded to a media URL
  returning HTTP 200 and `application/x-mpegURL`.
- Live KKPHIM smoke check: both `sort_lang=thuyet-minh` and
  `sort_lang=long-tieng` returned 24 items on page 1.
- APK signature verification: v1 and v2 signatures valid for both variants.
- Launcher icon regression: the packaged resource table contains a 48dp legacy
  canvas with a centered 28dp logo and a 52dp adaptive foreground, covering both
  pre-Android-8 and adaptive-icon launchers.
