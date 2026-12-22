import Foundation
import Network
import UIKit

/// PV2 PATCH (Piwo 2026-12-21, video system v2): the RESUMABLE UPLOAD of a video original through iOS's own background
/// upload session — the system sends the pieces while the app is in the background, suspended or closed by iOS.
/// (When the PERSON swipes the app away, iOS cancels the session's transfers: the next start re-sends only the missing
/// pieces.) It speaks to pv2-media with the upload's ONE-TIME KEY only (keyParts with long-lived addresses, keyComplete):
/// no sign-in, nothing else. Each piece is a small file (part-N) next to the state, cut from the original at the start;
/// deleted once it is up. At most 4 pieces at a time (the session's per-host limit). Never logs the key or an address.
final class Pv2Uploader: NSObject, URLSessionDataDelegate {
    static let shared = Pv2Uploader()
    static let sessionId = "piwo.pv2.upload"

    /// iOS hands this over when it relaunches the app for the session's events; called when they are delivered.
    var backgroundCompletion: (() -> Void)?

    private let q = DispatchQueue(label: "piwo.pv2.upload.state")
    private var bodies: [Int: Data] = [:]          // task id → answer body (address and completion requests)
    private var inFlight: [String: Int64] = [:]   // "id|part" → bytes sent so far
    private var queued: [String: Set<Int>] = [:]   // upload id → pieces with a transfer in the session
    private var asking: Set<String> = []           // upload ids with an address request in flight
    private var finishing: Set<String> = []        // upload ids with a completion request in flight

    /// Made once, when the uploader is first used (iOS reconnects it to the transfers of an earlier run).
    private(set) var session: URLSession!

    private override init() {
        super.init()
        let c = URLSessionConfiguration.background(withIdentifier: Pv2Uploader.sessionId)
        c.isDiscretionary = false
        c.sessionSendsLaunchEvents = true
        c.httpMaximumConnectionsPerHost = 4
        c.timeoutIntervalForRequest = 120
        c.timeoutIntervalForResource = 23 * 3600
        session = URLSession(configuration: c, delegate: self, delegateQueue: nil)
        // PV2 PATCH (2026-12-22, Nic: record the test cases): network type and Low Data Mode, Low Power Mode
        monitor.pathUpdateHandler = { [weak self] p in self?.pathChanged(p) }
        monitor.start(queue: DispatchQueue(label: "piwo.pv2.net"))
        NotificationCenter.default.addObserver(forName: .NSProcessInfoPowerStateDidChange, object: nil, queue: nil) { [weak self] _ in
            self?.q.async { self?.stateChanged() }
        }
    }

    // MARK: - PV2 PATCH (2026-12-22): the phone's state in each upload's report
    // Notes at the start: psStart (Low Power Mode), dsStart (Low Data Mode), netStart (wifi / cell / eth / none);
    // events during the upload: ps:1 / ps:0, ds:1 / ds:0, net:wifi / net:cell / net:none (the same keys as Android).
    private let monitor = NWPathMonitor()
    private var netNow = "unknown"
    private var lowDataNow = false
    private var lastState: [String: [String: String]] = [:]

    private func pathChanged(_ p: NWPath) {
        let net: String
        if p.status != .satisfied { net = "none" }
        else if p.usesInterfaceType(.wifi) { net = "wifi" }
        else if p.usesInterfaceType(.cellular) { net = "cell" }
        else if p.usesInterfaceType(.wiredEthernet) { net = "eth" }
        else { net = "other" }
        var constrained = false
        if #available(iOS 13.0, *) { constrained = p.isConstrained }
        q.async {
            self.netNow = net
            self.lowDataNow = constrained
            self.stateChanged()
        }
    }

    /// For the app (HD or light copy), from any thread.
    func phoneStateNow() -> [String: String] { return q.sync { phoneState() } }

    func phoneState() -> [String: String] {
        return ["ps": ProcessInfo.processInfo.isLowPowerModeEnabled ? "1" : "0", "ds": lowDataNow ? "1" : "0", "net": netNow]
    }

    /// On q: every change becomes an event in each running upload's report.
    private func stateChanged() {
        let st = phoneState()
        for id in allIds() {
            guard var s = load(id), (s["status"] as? String) == "running" else { continue }
            let before = lastState[id] ?? [:]
            var changed = false
            for k in ["ps", "ds", "net"] {
                if let v = st[k], let b = before[k], b != v { event(&s, "\(k):\(v)"); changed = true }
            }
            lastState[id] = st
            if changed { save(s) }
        }
    }

    private func noteStartState(_ s: inout [String: Any]) {
        let st = phoneState()
        if let id = s["id"] as? String { lastState[id] = st }
        var n = s["notes"] as? [String: Any] ?? [:]
        if n["psStart"] == nil {
            n["psStart"] = st["ps"]; n["dsStart"] = st["ds"]; n["netStart"] = st["net"]
        }
        s["notes"] = n
    }

    // MARK: - saved state

    private var root: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let dir = base.appendingPathComponent("pv2_uploads", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    private func dir(_ id: String) -> URL {
        let safe = id.replacingOccurrences(of: "[^A-Za-z0-9_-]", with: "_", options: .regularExpression)
        let d = root.appendingPathComponent(safe, isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }

    private func load(_ id: String) -> [String: Any]? {
        guard let data = try? Data(contentsOf: dir(id).appendingPathComponent("state.json")),
              let j = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
        return j
    }

    private func save(_ s: [String: Any]) {
        guard let id = s["id"] as? String, let data = try? JSONSerialization.data(withJSONObject: s) else { return }
        try? data.write(to: dir(id).appendingPathComponent("state.json"), options: .atomic)
    }

    private func allIds() -> [String] {
        let items = (try? FileManager.default.contentsOfDirectory(at: root, includingPropertiesForKeys: nil)) ?? []
        return items.compactMap { u in
            guard let data = try? Data(contentsOf: u.appendingPathComponent("state.json")),
                  let j = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return nil }
            return j["id"] as? String
        }
    }

    private func nowMs() -> Int64 { Int64(Date().timeIntervalSince1970 * 1000) }
    private func int(_ v: Any?) -> Int64 { (v as? NSNumber)?.int64Value ?? 0 }
    private func done(_ s: [String: Any]) -> Set<Int> { Set((s["done"] as? [NSNumber] ?? []).map { $0.intValue }) }

    private func partLen(_ s: [String: Any], _ n: Int) -> Int64 {
        let parts = int(s["parts"]), pb = int(s["partBytes"]), bytes = int(s["bytes"])
        return Int64(n) < parts ? pb : bytes - (parts - 1) * pb
    }

    private func event(_ s: inout [String: Any], _ what: String) {
        var ev = s["events"] as? [String] ?? []
        if ev.count < 30 { ev.append("\(what)@\((nowMs() - int(s["startedAt"])) / 1000)") }
        s["events"] = ev
    }

    // MARK: - the app's calls

    func start(_ a: [String: Any]) -> Bool {
        guard let id = a["id"] as? String, let file = a["file"] as? String, FileManager.default.fileExists(atPath: file) else { return false }
        var s: [String: Any] = [:]
        for k in ["id", "base", "apikey", "path", "uploadId", "key", "file", "kind"] { s[k] = "\(a[k] ?? "")" }
        for k in ["bytes", "partBytes", "parts", "pickAt"] { s[k] = NSNumber(value: int(a[k])) }
        if int(s["parts"]) <= 0 || int(s["partBytes"]) <= 0 || int(s["bytes"]) <= 0 { return false }
        s["status"] = "running"; s["done"] = [NSNumber](); s["startedAt"] = NSNumber(value: nowMs()); s["touchedAt"] = NSNumber(value: nowMs())
        s["events"] = [String](); s["resumes"] = NSNumber(value: 0); s["notes"] = [String: Any]()
        var ok = true
        q.sync {
            noteStartState(&s)
            save(s)
            // the pieces are cut now (iOS may delete the picker's temporary file while the app is away)
            ok = cutParts(s)
            if !ok { var f = s; f["status"] = "failed"; f["error"] = "could not cut the pieces"; save(f); removeParts(id) }
        }
        if !ok { return false }
        q.async { self.pump(id) }
        return true
    }

    func status() -> [[String: Any]] {
        return q.sync {
            allIds().compactMap { id -> [String: Any]? in
                guard let s = load(id) else { return nil }
                let d = done(s)
                var sent: Int64 = 0
                for n in d { sent += partLen(s, n) }
                for (k, v) in inFlight where k.hasPrefix("\(id)|") { sent += v }
                return ["id": id, "status": s["status"] ?? "", "path": s["path"] ?? "", "bytes": s["bytes"] ?? 0,
                        "sentBytes": NSNumber(value: min(sent, int(s["bytes"]))), "partsDone": d.count, "parts": s["parts"] ?? 0,
                        "kbps": s["kbps"] ?? 0, "firstByteAt": s["firstByteAt"] ?? 0, "completedAt": s["completedAt"] ?? 0,
                        "parallel": (queued[id]?.count ?? 0), "error": s["error"] ?? "", "running": (s["status"] as? String) == "running",
                        "posted": ((s["notes"] as? [String: Any])?["posted"] as? NSNumber)?.boolValue ?? false, "startedAt": s["startedAt"] ?? 0]
            }
        }
    }

    func note(_ id: String, _ notes: [String: Any]) {
        q.async {
            guard var s = self.load(id) else { return }
            var n = s["notes"] as? [String: Any] ?? [:]
            for (k, v) in notes {
                if k == "event", let e = v as? String { self.event(&s, String(e.prefix(12))); continue }
                if n.count < 20, v is NSNumber || v is String { n[String(k.prefix(40))] = (v as? String).map { String($0.prefix(100)) } ?? v }
            }
            s["notes"] = n
            self.save(s)
        }
    }

    func cancel(_ id: String) {
        q.async {
            guard var s = self.load(id) else { return }
            s["status"] = "cancelled"; self.save(s)
            self.session.getAllTasks { tasks in
                for t in tasks where (t.taskDescription ?? "").contains("|\(id)|") || (t.taskDescription ?? "").hasSuffix("|\(id)") { t.cancel() }
            }
            self.removeParts(id)
        }
    }

    func forget(_ id: String) {
        q.async {
            guard let s = self.load(id), (s["status"] as? String) != "running" else { return }
            try? FileManager.default.removeItem(at: self.dir(id))
        }
    }

    /// Start-up: the session's transfers are matched with the saved uploads; missing pieces go up again. Never blocks
    /// the caller: the work continues on the uploader's own queue.
    func resume() {
        session.getAllTasks { tasks in
            var live: [String: Set<Int>] = [:]
            for t in tasks {
                let p = (t.taskDescription ?? "").split(separator: "|").map(String.init)
                if p.count == 3, p[0] == "put", let part = Int(p[2]) { live[p[1], default: []].insert(part) }
            }
            self.q.async {
                self.queued = live
                for id in self.allIds() {
                    guard var s = self.load(id) else { continue }
                    if (s["status"] as? String) == "running" {
                        if live[id]?.isEmpty ?? true {
                            let missing = (1...max(1, Int(self.int(s["parts"])))).filter { !self.done(s).contains($0) }
                            let gap = (self.nowMs() - self.int(s["touchedAt"])) / 1000
                            self.event(&s, "restart:p\(missing.first ?? 0):gap\(gap)")
                            s["resumes"] = NSNumber(value: self.int(s["resumes"]) + 1)
                            // PV2 PATCH (2026-12-22): the phone's state at the restart
                            let st = self.phoneState()
                            self.lastState[id] = st
                            self.event(&s, "rs:ps\(st["ps"] ?? "?")ds\(st["ds"] ?? "?")\(String((st["net"] ?? "?").prefix(4)))")
                            self.save(s)
                        }
                        self.pump(id)
                    } else if self.nowMs() - self.int(s["touchedAt"]) > 3 * 24 * 3600 * 1000 {
                        try? FileManager.default.removeItem(at: self.dir(id))
                    }
                }
            }
        }
    }

    // MARK: - the work (always on q)

    private func cutParts(_ s: [String: Any]) -> Bool {
        guard let id = s["id"] as? String, let file = s["file"] as? String, let h = FileHandle(forReadingAtPath: file) else { return false }
        defer { h.closeFile() }
        let parts = Int(int(s["parts"])), pb = int(s["partBytes"])
        for n in 1...max(1, parts) where !done(s).contains(n) {
            let u = dir(id).appendingPathComponent("part-\(n)")
            let len = partLen(s, n)
            if let a = try? FileManager.default.attributesOfItem(atPath: u.path), (a[.size] as? NSNumber)?.int64Value == len { continue }
            h.seek(toFileOffset: UInt64((Int64(n) - 1) * pb))
            let data = h.readData(ofLength: Int(len))
            if Int64(data.count) != len { return false }
            do { try data.write(to: u, options: .atomic) } catch { return false }
        }
        return true
    }

    private func removeParts(_ id: String) {
        let items = (try? FileManager.default.contentsOfDirectory(at: dir(id), includingPropertiesForKeys: nil)) ?? []
        for u in items where u.lastPathComponent.hasPrefix("part-") || u.lastPathComponent.hasPrefix("req-") { try? FileManager.default.removeItem(at: u) }
    }

    private func pump(_ id: String) {
        guard var s = load(id), (s["status"] as? String) == "running" else { return }
        if nowMs() - int(s["touchedAt"]) > 23 * 3600 * 1000 { finish(&s, "expired", "idle 23 h"); return }
        let parts = Int(int(s["parts"]))
        let d = done(s)
        let missing = (1...max(1, parts)).filter { !d.contains($0) }
        if missing.isEmpty {
            if !finishing.contains(id) { sendComplete(&s) }
            return
        }
        if asking.contains(id) { return }
        let q0 = queued[id] ?? []
        let want = Array(missing.filter { !q0.contains($0) }.prefix(20))
        if want.isEmpty { return }
        // a piece file may be gone (the app was reinstalled / storage freed): cut again, or stop
        if want.contains(where: { !FileManager.default.fileExists(atPath: dir(id).appendingPathComponent("part-\($0)").path) }) {
            if !cutParts(s) { finish(&s, "failed", "the original is gone"); return }
        }
        asking.insert(id)
        let body: [String: Any] = ["action": "keyParts", "path": s["path"] ?? "", "uploadId": s["uploadId"] ?? "", "key": s["key"] ?? "",
                                   "parts": want, "long": true]
        request(s, body, description: "parts|\(id)")
    }

    private func sendComplete(_ s: inout [String: Any]) {
        guard let id = s["id"] as? String else { return }
        finishing.insert(id)
        var stats: [String: Any] = ["bytes": s["bytes"] ?? 0, "parts": s["parts"] ?? 0, "resumes": s["resumes"] ?? 0,
                                    "platform": "ios", "native": true, "parallelMax": 4, "kbps": s["kbps"] ?? 0]
        let pickAt = int(s["pickAt"]), first = int(s["firstByteAt"])
        if pickAt > 0 && first > 0 { stats["pickToStartMs"] = NSNumber(value: first - pickAt) }
        if first > 0 { stats["uploadMs"] = NSNumber(value: nowMs() - first) }
        let ev = s["events"] as? [String] ?? []
        if !ev.isEmpty {
            // PV2 PATCH (2026-12-22): up to 3 × 120 characters (the server's limit per value): events, events2, events3
            let all = Array(ev.joined(separator: ","))
            var i = 0, k = 0
            while i < all.count && k < 3 {
                let part = String(all[i..<min(all.count, i + 120)])
                stats[k == 0 ? "events" : "events\(k + 1)"] = part
                i += 120; k += 1
            }
        }
        for (k, v) in (s["notes"] as? [String: Any] ?? [:]) where stats[k] == nil { stats[k] = v }
        let body: [String: Any] = ["action": "keyComplete", "path": s["path"] ?? "", "uploadId": s["uploadId"] ?? "", "key": s["key"] ?? "", "stats": stats]
        request(s, body, description: "done|\(id)")
    }

    /// A small JSON request to pv2-media, as a background upload task (it is delivered even while the app is away).
    private func request(_ s: [String: Any], _ body: [String: Any], description: String) {
        guard let id = s["id"] as? String, let base = s["base"] as? String,
              let url = URL(string: base.trimmingCharacters(in: CharacterSet(charactersIn: "/")) + "/functions/v1/pv2-media"),
              let data = try? JSONSerialization.data(withJSONObject: body) else { return }
        let f = dir(id).appendingPathComponent("req-\(description.replacingOccurrences(of: "|", with: "_"))-\(nowMs()).json")
        do { try data.write(to: f, options: .atomic) } catch { return }
        var r = URLRequest(url: url)
        r.httpMethod = "POST"
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        // the project key is optional (pv2-media's key actions need none); sent when the app had it
        if let key = s["apikey"] as? String, !key.isEmpty { r.setValue(key, forHTTPHeaderField: "apikey") }
        let t = session.uploadTask(with: r, fromFile: f)
        t.taskDescription = "\(description)|\(f.lastPathComponent)"
        t.resume()
    }

    private func finish(_ s: inout [String: Any], _ status: String, _ error: String) {
        s["status"] = status; s["error"] = error; s["touchedAt"] = NSNumber(value: nowMs())
        if status == "done" && int(s["completedAt"]) == 0 { s["completedAt"] = NSNumber(value: nowMs()) }
        save(s)
        if let id = s["id"] as? String { finishing.remove(id); asking.remove(id); queued[id] = nil; removeParts(id) }
    }

    // MARK: - URLSession delegate

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        q.async { self.bodies[dataTask.taskIdentifier, default: Data()].append(data) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64, totalBytesSent: Int64, totalBytesExpectedToSend: Int64) {
        let p = (task.taskDescription ?? "").split(separator: "|").map(String.init)
        guard p.count == 3, p[0] == "put" else { return }
        q.async {
            self.inFlight["\(p[1])|\(p[2])"] = totalBytesSent
            if var s = self.load(p[1]), self.int(s["firstByteAt"]) == 0, totalBytesSent > 0 {
                s["firstByteAt"] = NSNumber(value: self.nowMs()); self.save(s)
            }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let code = (task.response as? HTTPURLResponse)?.statusCode ?? (error == nil ? 0 : -1)
        let p = (task.taskDescription ?? "").split(separator: "|").map(String.init)
        q.async {
            let body = self.bodies.removeValue(forKey: task.taskIdentifier) ?? Data()
            guard p.count >= 2 else { return }
            let kind = p[0], id = p[1]
            if p.count == 3, kind != "put" { try? FileManager.default.removeItem(at: self.dir(id).appendingPathComponent(p[2])) }
            guard var s = self.load(id) else { return }
            let j = (try? JSONSerialization.jsonObject(with: body) as? [String: Any]) ?? [:]
            switch kind {
            case "put":
                let n = Int(p.count == 3 ? p[2] : "") ?? 0
                self.inFlight["\(id)|\(n)"] = nil
                self.queued[id]?.remove(n)
                guard (s["status"] as? String) == "running" else { return }
                if (200..<300).contains(code) {
                    var d = s["done"] as? [NSNumber] ?? []
                    if !d.contains(where: { $0.intValue == n }) { d.append(NSNumber(value: n)) }
                    s["done"] = d
                    s["touchedAt"] = NSNumber(value: self.nowMs())
                    let first = self.int(s["firstByteAt"])
                    if first > 0 {
                        var bytes: Int64 = 0
                        for m in self.done(s) { bytes += self.partLen(s, m) }
                        let ms = max(1, self.nowMs() - first)
                        s["kbps"] = NSNumber(value: bytes * 8 / ms)
                    }
                    self.save(s)
                    try? FileManager.default.removeItem(at: self.dir(id).appendingPathComponent("part-\(n)"))
                } else {
                    // an expired address (403), a cut connection (the app swiped away), a network error: sent again
                    if error != nil && (error as NSError?)?.code == NSURLErrorCancelled { self.event(&s, "cut") } else { self.event(&s, "e\(code)") }
                    self.save(s)
                }
                self.pump(id)
            case "parts":
                self.asking.remove(id)
                guard (s["status"] as? String) == "running" else { return }
                if code == 200, let arr = j["parts"] as? [[String: Any]] {
                    for a in arr {
                        guard let n = (a["part"] as? NSNumber)?.intValue, let us = a["url"] as? String, let url = URL(string: us) else { continue }
                        let f = self.dir(id).appendingPathComponent("part-\(n)")
                        guard FileManager.default.fileExists(atPath: f.path) else { continue }
                        var r = URLRequest(url: url)
                        r.httpMethod = "PUT"
                        for (k, v) in (a["headers"] as? [String: Any] ?? [:]) where k.lowercased() != "content-length" { r.setValue("\(v)", forHTTPHeaderField: k) }
                        let t = self.session.uploadTask(with: r, fromFile: f)
                        t.taskDescription = "put|\(id)|\(n)"
                        self.queued[id, default: []].insert(n)
                        t.resume()
                    }
                } else if code == 409, (j["error"] as? String) == "upload_complete" {
                    self.finish(&s, "done", "")
                } else if code == 410 {
                    self.finish(&s, "expired", "server: upload expired")
                } else if code == 403 {
                    self.finish(&s, "failed", "server refused the key")
                } else {
                    self.event(&s, "addr\(code)"); self.save(s)
                    self.q.asyncAfter(deadline: .now() + 5) { self.pump(id) }
                }
            case "done":
                self.finishing.remove(id)
                if code == 200 || (code == 409 && (j["error"] as? String) == "upload_complete") {
                    self.finish(&s, "done", "")
                } else if code == 409, (j["error"] as? String) == "parts_missing", let miss = j["missing"] as? [NSNumber] {
                    let m = Set(miss.map { $0.intValue })
                    s["done"] = (s["done"] as? [NSNumber] ?? []).filter { !m.contains($0.intValue) }
                    self.event(&s, "missing\(m.count)"); self.save(s)
                    if !self.cutParts(s) { self.finish(&s, "failed", "the original is gone"); return }
                    self.pump(id)
                } else if code == 410 {
                    self.finish(&s, "expired", "server: upload expired")
                } else if code == 403 {
                    self.finish(&s, "failed", "server refused the key")
                } else {
                    self.q.asyncAfter(deadline: .now() + 5) { self.pump(id) }
                }
            default:
                break
            }
        }
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        DispatchQueue.main.async {
            let c = self.backgroundCompletion
            self.backgroundCompletion = nil
            c?()
        }
    }
}
