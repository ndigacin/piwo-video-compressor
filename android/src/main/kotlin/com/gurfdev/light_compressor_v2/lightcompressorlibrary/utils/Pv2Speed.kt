package com.gurfdev.light_compressor_v2.lightcompressorlibrary.utils

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build

// PV2 PATCH (Piwo, 2026-12-20, "a 3-minute video took 3 minutes to convert"). See PV2_PATCH.md.
// 1. Speed: hardware codecs (MediaTek above all) run at the PLAYBACK pace unless told otherwise. Asking for a
//    non-real-time priority and a high operating rate lets them convert as fast as they can (what Google's Media3
//    Transformer does). A codec that refuses these keys is configured again without them (the old behaviour).
// 2. Measurements of the last conversion (which codecs, hardware or not, how long each part took), read by the app
//    with the plugin method pv2LastEncodeInfo and sent with the upload report.
object Pv2Speed {
    /** Frames per second asked as the operating rate (far above any phone's real ability: "as fast as you can"). */
    private const val OPERATING_RATE = 1000

    /** Whether to ask for speed at all (the app can switch it off: pv2SetEncoderOverrides fast = false). */
    @Volatile var enabled: Boolean = true

    /** A copy of [format] with the speed keys, or null when not possible (old Android / switched off). */
    fun fastCopy(format: MediaFormat): MediaFormat? {
        if (!enabled || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            MediaFormat(format).apply {
                setInteger(MediaFormat.KEY_PRIORITY, 1) // 1 = best effort (not real time): no playback pacing
                setInteger(MediaFormat.KEY_OPERATING_RATE, OPERATING_RATE)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Codec name + whether it is hardware (Android 10+: the platform says; before: by name). */
    fun describe(codec: MediaCodec?): Map<String, Any?> {
        if (codec == null) return emptyMap()
        val name = try { codec.name } catch (e: Exception) { "?" }
        val hardware: Boolean? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) codec.codecInfo.isHardwareAccelerated
            else !(name.startsWith("OMX.google.") || name.startsWith("c2.android."))
        } catch (e: Exception) { null }
        return mapOf("name" to name, "hardware" to hardware)
    }

    // ---- the last conversion's measurements --------------------------------------------------------------------------
    @Volatile private var last: Map<String, Any?> = emptyMap()
    private val current = HashMap<String, Any?>()

    @Synchronized fun begin() { current.clear() }
    @Synchronized fun put(key: String, value: Any?) { current[key] = value }
    @Synchronized fun finish(success: Boolean) {
        current["ok"] = success
        last = HashMap(current)
    }
    /** What the app reads (an empty map before the first conversion). */
    fun lastInfo(): Map<String, Any?> = last
}
