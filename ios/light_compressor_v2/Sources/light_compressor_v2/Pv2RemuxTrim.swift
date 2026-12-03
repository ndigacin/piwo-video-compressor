import AVFoundation

// PV2 PATCH (Piwo, 2026-12-02, build 140 — "being prepared"): cuts [startMs, endMs) out of a video WITHOUT re-encoding it
// (AVAssetExportPresetPassthrough). See PV2_PATCH.md and the Android twin Pv2RemuxTrim.kt.
enum Pv2RemuxTrim {
    static func trim(path: String, outPath: String, startMs: Int64, endMs: Int64, completion: @escaping ([String: Any]?, String?) -> Void) {
        let asset = AVURLAsset(url: URL(fileURLWithPath: path))
        guard let export = AVAssetExportSession(asset: asset, presetName: AVAssetExportPresetPassthrough) else {
            completion(nil, "passthrough export not available")
            return
        }
        let out = URL(fileURLWithPath: outPath)
        try? FileManager.default.removeItem(at: out)
        export.outputURL = out
        export.outputFileType = .mp4
        export.shouldOptimizeForNetworkUse = true
        let start = CMTime(value: max(0, startMs), timescale: 1000)
        let end = endMs > 0 ? CMTime(value: endMs, timescale: 1000) : asset.duration
        export.timeRange = CMTimeRange(start: start, end: end)
        export.exportAsynchronously {
            if export.status == .completed {
                let bytes = (try? FileManager.default.attributesOfItem(atPath: outPath)[.size] as? NSNumber)?.int64Value ?? 0
                let dur = Int64(CMTimeGetSeconds(CMTimeSubtract(end, start)) * 1000)
                completion(["path": outPath, "bytes": bytes, "startMs": max(0, startMs), "durationMs": dur], nil)
            } else {
                try? FileManager.default.removeItem(at: out)
                completion(nil, export.error?.localizedDescription ?? "export failed")
            }
        }
    }
}
