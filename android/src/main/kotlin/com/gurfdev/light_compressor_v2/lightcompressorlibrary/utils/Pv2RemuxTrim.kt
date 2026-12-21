package com.gurfdev.light_compressor_v2.lightcompressorlibrary.utils

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

// PV2 PATCH (Piwo, 2026-12-02, build 140 — "being prepared"): cuts [startMs, endMs) out of a video WITHOUT decoding or
// re-encoding it (the samples are copied as they are). Used when the phone cannot convert a video (10-bit HDR, HEVC its
// decoder refuses…): only the part the member chose is uploaded, and the server converts it. The cut starts at the
// keyframe at or before startMs (a picture can only start on a keyframe), so the result may begin up to one keyframe
// interval earlier; the real start is returned. See PV2_PATCH.md.
object Pv2RemuxTrim {
    data class Result(val path: String, val bytes: Long, val startMs: Long, val durationMs: Long)

    fun trim(srcPath: String, outPath: String, startMs: Long, endMs: Long): Result {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            extractor.setDataSource(srcPath)
            var videoIn = -1
            var audioIn = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (videoIn < 0 && mime.startsWith("video/")) videoIn = i
                if (audioIn < 0 && mime.startsWith("audio/")) audioIn = i
            }
            if (videoIn < 0) throw IllegalStateException("no video track")
            File(outPath).delete()
            val mx = MediaMuxer(outPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            // the picture's turn (portrait phone recordings are stored landscape + a rotation)
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(srcPath)
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()?.let { mx.setOrientationHint(it) }
            } catch (_: Exception) {
            } finally {
                try { r.release() } catch (_: Exception) {}
            }
            val videoOut = mx.addTrack(extractor.getTrackFormat(videoIn))
            val audioOut = if (audioIn >= 0) mx.addTrack(extractor.getTrackFormat(audioIn)) else -1
            mx.start()
            started = true

            val startUs = startMs.coerceAtLeast(0) * 1000
            val endUs = if (endMs > 0) endMs * 1000 else Long.MAX_VALUE
            // the keyframe at or before the start: the video (and the sound with it) begins there
            extractor.selectTrack(videoIn)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val firstUs = extractor.sampleTime.coerceAtLeast(0)
            extractor.unselectTrack(videoIn)

            var buf = ByteBuffer.allocate(8 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var lastUs = firstUs
            // PV2 PATCH (2026-12-21, A07 tests): picture and sound are copied TOGETHER, in the order the file holds them
            // (time-interleaved), as MediaMuxer expects. Copying the whole picture first and then the sound wrote an
            // EMPTY sound track (no codec, 0 channels) for a source whose sound track comes first; the server then
            // removed the post. The app also checks the cut's sound before any upload (pv2CutKeepsSound).
            extractor.selectTrack(videoIn)
            if (audioIn >= 0) extractor.selectTrack(audioIn)
            extractor.seekTo(firstUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var videoDone = false
            var audioDone = audioIn < 0
            var audioWritten = 0
            while (!(videoDone && audioDone)) {
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                val t = extractor.sampleTime
                val isVideo = track == videoIn
                // PV2 PATCH (2026-12-21, A07 quick check): a sample BEFORE the start is skipped, never "the end" — the
                // first AAC frames of a phone recording carry a NEGATIVE time (the encoder's priming, from the file's
                // edit list); treating that as the end stopped the sound at once ("no sound copied")
                if (t < 0 && t != -1L) {
                    extractor.advance()
                    continue
                }
                if (t < 0 || t >= endUs) {
                    if (isVideo) videoDone = true else audioDone = true
                    if (isVideo && audioIn >= 0) extractor.unselectTrack(videoIn) else if (!isVideo) extractor.unselectTrack(audioIn)
                    if (videoDone && audioDone) break
                    continue
                }
                val need = extractor.sampleSize
                if (need > buf.capacity()) buf = ByteBuffer.allocate(need.toInt() + 1024 * 1024)   // a huge 4K keyframe
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                if (t >= firstUs) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = t - firstUs
                    info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    mx.writeSampleData(if (isVideo) videoOut else audioOut, buf, info)
                    if (!isVideo) audioWritten++
                    if (t > lastUs) lastUs = t
                }
                extractor.advance()
            }
            if (audioIn >= 0 && audioWritten == 0) throw IllegalStateException("no sound copied")
            mx.stop()
            started = false
            mx.release()
            muxer = null
            val f = File(outPath)
            if (!f.exists() || f.length() <= 0) throw IllegalStateException("empty output")
            return Result(outPath, f.length(), firstUs / 1000, (lastUs - firstUs) / 1000)
        } catch (e: Exception) {
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            File(outPath).delete()
            throw e
        } finally {
            extractor.release()
        }
    }
}
