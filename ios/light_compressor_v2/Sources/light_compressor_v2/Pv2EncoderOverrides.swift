import AVFoundation

// PV2 PATCH (Piwo, 2026-12-02, build 140 — the Piwo video standard). See PV2_PATCH.md at the package root.
// The library only sets an average bitrate; the profile, level and keyframe spacing are left to iOS
// (High profile, a keyframe every few seconds). Piwo sets its own values here, once, before compressing.
// Nothing set = the library's own behaviour, unchanged. Applies to H.264 only.
enum Pv2EncoderOverrides {
    private static let lock = NSLock()
    /// "main31" | "baseline31" | nil
    private static var _profileLevel: String?
    /// seconds between keyframes, or nil
    private static var _keyframeSeconds: Double?

    static func set(profileLevel: String?, keyframeSeconds: Double?) {
        lock.lock(); defer { lock.unlock() }
        _profileLevel = profileLevel
        _keyframeSeconds = keyframeSeconds
    }

    /// Adds the overrides to the H.264 compression properties.
    static func apply(to props: inout [String: AnyObject]) {
        lock.lock(); defer { lock.unlock() }
        switch _profileLevel {
        case "main31": props[AVVideoProfileLevelKey] = AVVideoProfileLevelH264Main31 as AnyObject
        case "baseline31": props[AVVideoProfileLevelKey] = AVVideoProfileLevelH264Baseline31 as AnyObject
        default: break
        }
        if let k = _keyframeSeconds, k > 0 {
            props[AVVideoMaxKeyFrameIntervalDurationKey] = k as AnyObject
        }
    }
}
