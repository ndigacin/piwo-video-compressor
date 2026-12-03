# Piwo patch of light_compressor_v2 1.11.0 (pinned copy)

Base: pub.dev `light_compressor_v2` **1.11.0**, unchanged except the lines marked `PV2 PATCH`. License MIT, kept (LICENSE).
Why: build 140, "the Piwo video standard" (`pv2_backend/standard/pv2_video_standard.json`), which is H.264 **Main 3.1**, a keyframe every **2 s** and VBR.
Unpatched, the library asks Android encoders for their best profile at the highest level (High @ 5.x on most phones),
uses CBR and puts a keyframe every 1 s. On iOS it leaves the profile to the system (High).
Decoders on some Android phones refused High L4.1/L5.0 files (MediaCodecVideoRenderer errors, 139 measurements).

## What changed (5 places)

| File | Change |
|---|---|
| `android/.../lightcompressorlibrary/utils/Pv2EncoderOverrides.kt` | NEW. Holds the app's values (profile, level, bitrate mode, keyframe seconds). `apply(format)`: the asked profile and level when an AVC encoder of the phone advertises them; else Baseline at that level; else (Android 10+) no profile, so the encoder chooses and the app's check retries. |
| `android/.../utils/CompressorUtils.kt` `setOutputFileParameters` | One line after the library's CBR line: `Pv2EncoderOverrides.apply(this)`. |
| `android/.../LightCompressorPlugin.kt` `onMethodCall` | New method `pv2SetEncoderOverrides`. |
| `ios/.../Pv2EncoderOverrides.swift` | NEW. `AVVideoProfileLevelKey` (H264 Main 3.1 or Baseline 3.1) and `AVVideoMaxKeyFrameIntervalDurationKey`. |
| `ios/.../LightCompressor.swift` `getVideoWriterSettings` | `compressionSettings` is now `var`; for H.264 the overrides are added. |
| `ios/.../SwiftLightCompressorPlugin.swift` `handle` | New method `pv2SetEncoderOverrides`. |
| `lib/src/light_compressor.dart` | New `LightCompressor().pv2SetEncoderOverrides({avcProfile, avcLevel, bitrateMode, iosProfileLevel, iFrameIntervalSeconds})`. It returns false (never throws) on the unpatched library. |

### Cut without re-encoding (added 2026-12-02, same tag)

| File | Change |
|---|---|
| `android/.../utils/Pv2RemuxTrim.kt` | NEW. MediaExtractor → MediaMuxer: copies the samples of [startMs, endMs) as they are, from the keyframe at or before startMs, keeps the rotation. |
| `ios/.../Pv2RemuxTrim.swift` | NEW. AVAssetExportSession, passthrough preset, time range. |
| `LightCompressorPlugin.kt`, `SwiftLightCompressorPlugin.swift` | New method `pv2RemuxTrim`. |
| `lib/src/light_compressor.dart` | New `LightCompressor().pv2RemuxTrim(path:, outPath:, startMs:, endMs:)` → `{path, bytes, startMs, durationMs}` or null. |

Why: a video the phone cannot convert (10-bit HDR or HEVC its decoder refuses) is uploaded as recorded and converted
on the server. Only the part the member chose is sent, and nothing has to be decoded to cut it.

The library's own fallback chain is unchanged (Compressor.prepareEncoder: as asked → VBR → no profile/level → software encoders).
When a fallback drops the profile, the output can come out High. The app checks every output (profile, level, size, bitrate, playable)
and retries with safer settings. The library is never trusted alone.

Nothing set = exactly the library's 1.11.0 behaviour.

## How the app uses it

```dart
await lc.LightCompressor().pv2SetEncoderOverrides(
  avcProfile: 2,            // Main (Baseline = 1)
  avcLevel: 0x200,          // 3.1
  bitrateMode: 1,           // VBR
  iosProfileLevel: 'main31',// or 'baseline31'
  iFrameIntervalSeconds: 2,
);
```

The frame rate uses the library's own `videoFps: 30` (downsample only).

## Updating the library later

Take the new upstream version, copy it here, re-apply the lines marked `PV2 PATCH` (search for it), and run the compile check
plus the upload test matrix. Do not change the version in pubspec.yaml, so the pin stays visible in the hosted ref.
