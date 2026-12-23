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

### Speed, measurements, posting in the background (tag v1.11.0-pv2.2, 2026-12-20)

Nic: "a 3-minute video takes 3 minutes to post" (Galaxy A07: 177 s for a 180 s HEVC recording, 118 s for a 186 s H.264
one; the upload took 3 s). Causes found in the library: the hardware codecs were configured for PLAYBACK (no priority /
operating rate: MediaTek codecs then run at the video's own pace), every frame waited for a "frame ready" signal that
went through the app's MAIN thread, and every frame sent a progress message through the main thread.

| File | Change |
|---|---|
| `android/.../utils/Pv2Speed.kt` | NEW. `fastCopy(format)`: KEY_PRIORITY = 1 (not real time) + KEY_OPERATING_RATE = 1000 (Android 10+). `describe(codec)`: name + hardware. The last conversion's measurements (`lastInfo()`). `enabled` (the app can switch speed off). |
| `android/.../compressor/Compressor.kt` | `prepareEncoder`: Attempt 0 = the same format + the speed keys; refused → the library's own chain unchanged. `prepareDecoder`: the same (speed keys first, refused → as before). Progress at most every 250 ms / 1 % (was every frame). Measurements: audio mode + time, codecs, loop time, frames, fps, passes. |
| `android/.../video/OutputSurface.kt` | The SurfaceTexture's frame signal on its own HandlerThread (was the main thread: the conversion thread has no Looper). `onFrameAvailable` never throws (on that thread it would end the app). |
| `android/.../CompressionForegroundService.kt` | `pv2Hold` / `pv2Release`: the app holds the service for a whole post (conversion, upload, creation); while held, the compression's own `stop()` keeps it. |
| `android/.../LightCompressorPlugin.kt` | Methods `pv2HoldStart`, `pv2HoldStop`, `pv2LastEncodeInfo`; `pv2SetEncoderOverrides` takes `fast` (default true). |
| `ios/.../SwiftLightCompressorPlugin.swift` | `pv2HoldStart` / `pv2HoldStop`: `UIApplication.beginBackgroundTask` for a post in progress (iOS gives ~30 s). |

The app calls these on the `light_compressor` channel directly (no Dart API change): the plain library answers
MissingPluginException and the app goes on as before.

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

### Resumable background upload of a video original (added 2026-12-21, tag v1.11.0-pv2.3)

Video system v2 (path A): the app uploads the ORIGINAL as recorded; the server converts it. The upload must go on in the
background, after a swipe-away, and continue from the last piece after the process was killed.

| File | Change |
|---|---|
| `android/.../Pv2Uploader.kt` | NEW. One JSON state file per upload (`filesDir/pv2_uploads/`), saved after every piece. A worker thread sends 5 MB pieces straight from the file (RandomAccessFile, fixed-length PUT) to addresses from pv2-media `keyParts`, several at a time (start 2, +1 while ≥ 15 % faster, up to 4; 1 below 1 Mbit/s; −1 after errors — values from the server), renews addresses before they expire, waits for a network, backs off (2…60 s), then `keyComplete` with the upload's report (pick → first byte, upload time, pieces, parallel, resumes, events). Partial wake lock + Wi-Fi lock while it runs. `resume()` restarts unfinished uploads at the next start (event `restart:p<first missing piece>:gap<s>`). Speaks only with the upload's one-time key; never logs it. |
| `android/.../CompressionForegroundService.kt` | `pv2UploadHold(on)`: a running upload keeps the "Posting…" service (and its progress bar); `onTaskRemoved` notes a swipe-away in the report (the service and the upload go on). |
| `android/.../LightCompressorPlugin.kt` | New methods `pv2UploadStart`, `pv2UploadStatus`, `pv2UploadNote`, `pv2UploadCancel`, `pv2UploadResume`, `pv2UploadForget` (off the main thread). |
| `android/src/main/AndroidManifest.xml` | + `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `INTERNET`. |
| `ios/.../Pv2Uploader.swift` | NEW. iOS background `URLSession` (`piwo.pv2.upload`, ≤ 4 per host): the pieces are cut to files at the start (`Application Support/pv2_uploads/<id>/part-N`), addresses from `keyParts` with `long: true` (6 h: the system may start a queued piece later), small requests also as background upload tasks, so everything continues while the app is suspended or closed by iOS. A user swipe-away cancels the session's transfers (iOS rule): `resume()` re-sends only the missing pieces. |
| `ios/.../SwiftLightCompressorPlugin.swift` | The same six methods; `addApplicationDelegate` + `application(_:handleEventsForBackgroundURLSession:completionHandler:)`. |

### Interleaved cut + optional project key (2026-12-21, tag v1.11.0-pv2.4)

A07 tests: an Android cut of a source whose SOUND track comes first wrote an empty sound track (no codec, 0 channels);
and the uploader would not start without the project key (which the app could not read).

| File | Change |
|---|---|
| `android/.../utils/Pv2RemuxTrim.kt` | Rewritten: both tracks selected on ONE extractor, seek to the key frame before the start, samples written in TIME ORDER (`sampleTrackIndex`), a track unselected once past the end; throws "no sound copied" when the source has sound but none was written. |
| `android/.../Pv2Uploader.kt` | The `apikey` header only when the app passes one (the server function does not need it). |
| `ios/.../Pv2Uploader.swift` | The same. |

The app also checks every cut's sound against the source before uploading (`pv2CutKeepsSound`); a refused cut is converted on
the phone to the 720p master instead.

### Sound with a negative first time (2026-12-21, tag v1.11.0-pv2.5)

A07 quick check (build 155): the interleaved cut of pv2.4 still threw "no sound copied" on Nic's 204 MB recording. The
first AAC frames of a phone recording carry a NEGATIVE time (the encoder's priming, from the file's edit list); the cut
treated a negative time as "the end" of that track (the old cut did the same: an empty sound track). Such samples are now
skipped and the copy goes on.

| File | Change |
|---|---|
| `android/.../utils/Pv2RemuxTrim.kt` | a sample before the start (negative time) is skipped, never "the end". |

### The phone's state in each upload's report (2026-12-22, tag v1.11.0-pv2.6)

Nic (A07 tests): every case must be readable from the server — background / foreground, battery saving, Low Data Mode
and network changes.

| File | Change |
|---|---|
| `android/.../Pv2Uploader.kt` | notes at the start: psStart (battery saving), dsStart (Data Saver = Android's Low Data Mode), netStart, idleStart (Doze), optOut (exempt from battery optimisation), bucket (app standby bucket); events during the upload: ps:1/0, ds:1/0, idle:1/0, net:wifi/cell/none; at a restart rs:ps…ds…net; events up to 3 × 120 characters (events, events2, events3). `phoneStateOf` for the app. |
| `android/.../LightCompressorPlugin.kt` | new method `pv2PhoneState`. |
| `ios/.../Pv2Uploader.swift` | the same keys: ps (Low Power Mode), ds (Low Data Mode, NWPath.isConstrained), net (NWPathMonitor); start notes, change events, restart event; events up to 3 × 120. `phoneStateNow` for the app. |
| `ios/.../SwiftLightCompressorPlugin.swift` | new method `pv2PhoneState`. |

The app adds bg / fg (its own lifecycle) through `pv2UploadNote` events.

## v1.11.0-pv2.7 (2026-12-22, Nic: "no waiting visual")

| File | Change |
|---|---|
| `android/.../CompressionForegroundService.kt` | the ongoing notification is only what Android requires: a quiet title ("Posting…", set by the app), no progress bar, no percentage, no elapsed-time chronometer, no Cancel action, `setSilent(true)`; progress updates no longer repost it. Removed with the service when the work ends. |

## v1.11.0-pv2.8 (2026-12-23, Nic: notifications)

| File | Change |
|---|---|
| `android/.../LightCompressorPlugin.kt` | new method `pv2OpenNotifSettings`: Piwo's own notification settings page (Android 8+), else the app's settings page. |
| `ios/.../SwiftLightCompressorPlugin.swift` | the same: `openNotificationSettingsURLString` (iOS 16+), else `openSettingsURLString`. |
