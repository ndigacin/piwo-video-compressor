package com.gurfdev.light_compressor_v2.lightcompressorlibrary.utils

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

// PV2 PATCH (Piwo, 2026-12-02, build 140 — the Piwo video standard). See PV2_PATCH.md at the package root.
// The library itself always asks the encoder for its BEST profile at its HIGHEST level (High @ 5.x on most phones) at a
// constant bitrate, with a keyframe every second. Piwo sets its own values here, once, before compressing
// (LightCompressor().pv2SetEncoderOverrides from Dart). Nothing set = the library's own behaviour, unchanged.
object Pv2EncoderOverrides {
    /** MediaCodecInfo.CodecProfileLevel.AVCProfile* (Main = 2, Baseline = 1). */
    @Volatile var avcProfile: Int? = null
    /** MediaCodecInfo.CodecProfileLevel.AVCLevel* (3.1 = 0x200). */
    @Volatile var avcLevel: Int? = null
    /** MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_* (VBR = 1, CBR = 2). */
    @Volatile var bitrateMode: Int? = null
    /** Seconds between keyframes. */
    @Volatile var iFrameIntervalSeconds: Int? = null

    fun clear() {
        avcProfile = null; avcLevel = null; bitrateMode = null; iFrameIntervalSeconds = null
    }

    /** Whether an AVC encoder of this phone advertises [profile] at [level] or higher. */
    fun avcEncoderSupports(profile: Int, level: Int): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && MediaFormat.MIMETYPE_VIDEO_AVC in it.supportedTypes }
                .mapNotNull { runCatching { it.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull() }
                .any { caps -> caps.profileLevels.any { it.profile == profile && it.level >= level } }
        } catch (e: Exception) {
            false
        }
    }

    /** Applied LAST in CompressorUtils.setOutputFileParameters (it overrides the library's own choice). */
    fun apply(format: MediaFormat) {
        if (format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_VIDEO_AVC && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val p = avcProfile
            val l = avcLevel
            if (p != null && l != null) {
                when {
                    avcEncoderSupports(p, l) -> {
                        format.setInteger(MediaFormat.KEY_PROFILE, p)
                        format.setInteger(MediaFormat.KEY_LEVEL, l)
                    }
                    // the asked profile is not offered: Baseline at the same level (every AVC encoder has it)
                    avcEncoderSupports(MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline, l) -> {
                        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                        format.setInteger(MediaFormat.KEY_LEVEL, l)
                    }
                    // nothing advertised: let the encoder choose (the app checks the result and retries)
                    // (removeKey exists from Android 10; before that the library's own choice stays)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> {
                        format.removeKey(MediaFormat.KEY_PROFILE)
                        format.removeKey(MediaFormat.KEY_LEVEL)
                    }
                    else -> {}
                }
            }
        }
        iFrameIntervalSeconds?.let { format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, it) }
        bitrateMode?.let { format.setInteger(MediaFormat.KEY_BITRATE_MODE, it) }
    }
}
