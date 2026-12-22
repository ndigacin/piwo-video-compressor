package com.gurfdev.light_compressor_v2

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong

/**
 * PV2 PATCH (Piwo 2026-12-21, video system v2): the RESUMABLE UPLOAD of a video original, done natively so it goes on
 * while the app is in the background or swiped away (the foreground service "Posting…" keeps the process alive), and
 * continues from the last piece after the process was killed (state saved after every piece; [resume] at the next
 * start). It speaks to the server's pv2-media with the upload's ONE-TIME KEY only (actions keyParts / keyComplete):
 * no sign-in, nothing else. Pieces go several at a time: start [pStart], +1 while the last step made the total
 * ≥ [gainPct] % faster (up to [pMax]), −1 after errors (down to [pMin]); 1 at a time below [slowKbps].
 * The key and the addresses are never logged. See PV2_PATCH.md.
 */
object Pv2Uploader {
    private const val DIR = "pv2_uploads"
    private const val IDLE_LIMIT_MS = 23L * 3600 * 1000
    private const val ADDRESS_FRESH_MS = 25L * 60 * 1000 // addresses are signed for 30 min

    private class Job(val id: String) {
        @Volatile var cancelled = false
        var thread: Thread? = null
        val sent = AtomicLong(0)
    }

    private val running = ConcurrentHashMap<String, Job>()
    private val lock = Any()

    // ---- the saved state (one JSON file per upload, written after every piece) -------------------------------------

    private fun dir(ctx: Context): File = File(ctx.filesDir, DIR).apply { mkdirs() }
    private fun fileOf(ctx: Context, id: String) = File(dir(ctx), "${id.replace(Regex("[^A-Za-z0-9_-]"), "_")}.json")

    private fun load(ctx: Context, id: String): JSONObject? = try {
        val f = fileOf(ctx, id)
        if (f.exists()) JSONObject(f.readText()) else null
    } catch (e: Exception) { null }

    private fun save(ctx: Context, s: JSONObject) {
        synchronized(lock) {
            try {
                val f = fileOf(ctx, s.getString("id"))
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText(s.toString())
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            } catch (ignored: Exception) {}
        }
    }

    private fun all(ctx: Context): List<JSONObject> =
        (dir(ctx).listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()).mapNotNull {
            try { JSONObject(it.readText()) } catch (e: Exception) { null }
        }

    private fun now() = System.currentTimeMillis()

    private fun event(s: JSONObject, what: String) {
        val t0 = s.optLong("startedAt", now())
        val ev = s.optJSONArray("events") ?: JSONArray().also { s.put("events", it) }
        if (ev.length() < 30) ev.put("$what@${(now() - t0) / 1000}")
    }

    // ---- PV2 PATCH (2026-12-22, Nic: record the test cases): the phone's state in each upload's report --------------
    // At the start (notes psStart / dsStart / netStart / idleStart / optOut / bucket) and every change during the upload
    // (events ps:1 / ps:0 = battery saving on / off, ds:1 / ds:0 = Data Saver (Android's Low Data Mode), idle:1 / idle:0
    // = the device's idle (Doze), net:wifi / net:cell / net:none). Read with the system's own calls; nothing personal.
    private fun phoneState(ctx: Context): Map<String, String> {
        val m = HashMap<String, String>()
        try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            m["ps"] = if (pm.isPowerSaveMode) "1" else "0"
            if (Build.VERSION.SDK_INT >= 23) m["idle"] = if (pm.isDeviceIdleMode) "1" else "0"
        } catch (ignored: Exception) {}
        try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= 24) m["ds"] = if (cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED) "1" else "0"
            m["net"] = if (Build.VERSION.SDK_INT >= 23) {
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                when {
                    caps == null -> "none"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cell"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "eth"
                    else -> "other"
                }
            } else "unknown"
        } catch (ignored: Exception) {}
        return m
    }

    private val lastState = ConcurrentHashMap<String, Map<String, String>>()

    /** For the app (HD or light copy): the same state, now. */
    fun phoneStateOf(ctx: Context): Map<String, String> = phoneState(ctx)

    /** The state at the start of an upload (or of its restart) into its notes. */
    private fun noteStartState(ctx: Context, s: JSONObject) {
        val st = phoneState(ctx)
        lastState[s.optString("id")] = st
        val n = s.optJSONObject("notes") ?: JSONObject().also { s.put("notes", it) }
        if (!n.has("psStart")) {
            st["ps"]?.let { n.put("psStart", it) }; st["ds"]?.let { n.put("dsStart", it) }
            st["net"]?.let { n.put("netStart", it) }; st["idle"]?.let { n.put("idleStart", it) }
            try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (Build.VERSION.SDK_INT >= 23) n.put("optOut", if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) "1" else "0")
            } catch (ignored: Exception) {}
            try {
                if (Build.VERSION.SDK_INT >= 28) {
                    val us = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
                    n.put("bucket", us.appStandbyBucket)
                }
            } catch (ignored: Exception) {}
        }
    }

    /** Called in the worker's loop: every change of battery saving, Data Saver, idle or network becomes an event. */
    private fun noteStateChanges(ctx: Context, s: JSONObject): Boolean {
        val id = s.optString("id")
        val st = phoneState(ctx)
        val before = lastState[id] ?: emptyMap()
        var changed = false
        for (k in listOf("ps", "ds", "idle", "net")) {
            val v = st[k] ?: continue
            if (before[k] != null && before[k] != v) { event(s, "$k:$v"); changed = true }
        }
        lastState[id] = st
        return changed
    }

    private fun doneSet(s: JSONObject): MutableSet<Int> {
        val a = s.optJSONArray("done") ?: JSONArray()
        return (0 until a.length()).map { a.getInt(it) }.toMutableSet()
    }

    private fun partLen(s: JSONObject, n: Int): Long {
        val parts = s.getInt("parts"); val pb = s.getLong("partBytes"); val bytes = s.getLong("bytes")
        return if (n < parts) pb else bytes - (parts - 1) * pb
    }

    // ---- the app's calls ---------------------------------------------------------------------------------------------

    /** A new upload (from the server's uploadUrls answer). Starts at once. */
    fun start(ctx: Context, a: Map<String, Any?>): Boolean {
        val id = a["id"] as? String ?: return false
        val file = a["file"] as? String ?: return false
        if (!File(file).exists()) return false
        val s = JSONObject()
        for (k in listOf("id", "base", "apikey", "path", "uploadId", "key", "file", "title", "text", "kind")) s.put(k, a[k]?.toString() ?: "")
        for (k in listOf("bytes", "partBytes", "parts", "pStart", "pMax", "pMin", "slowKbps", "gainPct", "pickAt"))
            s.put(k, (a[k] as? Number)?.toLong() ?: 0L)
        if (s.getLong("parts") <= 0 || s.getLong("partBytes") <= 0 || s.getLong("bytes") <= 0) return false
        s.put("status", "running"); s.put("done", JSONArray()); s.put("startedAt", now()); s.put("touchedAt", now())
        s.put("events", JSONArray()); s.put("resumes", 0); s.put("notes", JSONObject())
        noteStartState(ctx, s)
        save(ctx, s)
        launch(ctx.applicationContext, s)
        return true
    }

    /** Every upload this phone knows (running, done, expired…): progress for the app's bar. */
    fun status(ctx: Context): List<Map<String, Any?>> = all(ctx).map { s ->
        val id = s.optString("id")
        val done = doneSet(s)
        var sentDone = 0L
        for (n in done) sentDone += partLen(s, n)
        val inFlight = running[id]?.sent?.get() ?: 0L
        mapOf(
            "id" to id, "status" to s.optString("status"), "path" to s.optString("path"), "bytes" to s.optLong("bytes"),
            "sentBytes" to (sentDone + inFlight).coerceAtMost(s.optLong("bytes")), "partsDone" to done.size, "parts" to s.optInt("parts"),
            "kbps" to s.optLong("kbps"), "firstByteAt" to s.optLong("firstByteAt"), "completedAt" to s.optLong("completedAt"),
            "parallel" to s.optInt("parallel"), "error" to s.optString("error"), "running" to running.containsKey(id),
            "posted" to (s.optJSONObject("notes")?.optBoolean("posted", false) ?: false), "startedAt" to s.optLong("startedAt"),
        )
    }

    /** Facts from the app added to the upload's report (Post → free, network, app in the background…). */
    fun note(ctx: Context, id: String, notes: Map<String, Any?>) {
        val s = load(ctx, id) ?: return
        val n = s.optJSONObject("notes") ?: JSONObject().also { s.put("notes", it) }
        for ((k, v) in notes) {
            if (k == "event" && v is String) { event(s, v.take(12)); continue }
            if (n.length() < 20 && (v is Number || v is String || v is Boolean)) n.put(k.take(40), if (v is String) v.take(100) else v)
        }
        save(ctx, s)
    }

    /** The person cancelled before posting: stops it (the app aborts it on the server with its sign-in). */
    fun cancel(ctx: Context, id: String) {
        running[id]?.cancelled = true
        val s = load(ctx, id) ?: return
        s.put("status", "cancelled"); save(ctx, s)
    }

    /** Removes a finished upload's saved state (and never the video file: the app owns it). */
    fun forget(ctx: Context, id: String) {
        if (running.containsKey(id)) return
        fileOf(ctx, id).delete()
    }

    /** Start-up: every upload that was running when the process died continues from its last piece. */
    fun resume(ctx: Context): Int {
        var n = 0
        for (s in all(ctx)) {
            if (s.optString("status") != "running" || running.containsKey(s.optString("id"))) continue
            val gap = (now() - s.optLong("touchedAt", now())) / 1000
            val firstMissing = (1..s.optInt("parts")).firstOrNull { it !in doneSet(s) } ?: 0
            event(s, "restart:p$firstMissing:gap$gap")
            s.put("resumes", s.optInt("resumes") + 1)
            // PV2 PATCH (2026-12-22): the phone's state at the restart (battery saving, Data Saver, network)
            val st = phoneState(ctx)
            lastState[s.optString("id")] = st
            event(s, "rs:ps${st["ps"] ?: "?"}ds${st["ds"] ?: "?"}${(st["net"] ?: "?").take(4)}")
            save(ctx, s)
            launch(ctx.applicationContext, s)
            n++
        }
        // finished ones older than 3 days are dropped
        for (s in all(ctx)) {
            if (s.optString("status") != "running" && now() - s.optLong("touchedAt", 0) > 3L * 24 * 3600 * 1000) forget(ctx, s.optString("id"))
        }
        return n
    }

    /** The task was swiped away from Recents (the service keeps the process): noted in the reports. */
    fun noteSwipe(ctx: Context) {
        for (id in running.keys) {
            val s = load(ctx, id) ?: continue
            event(s, "swipe"); save(ctx, s)
        }
    }

    fun anyRunning(): Boolean = running.isNotEmpty()

    // ---- the worker ----------------------------------------------------------------------------------------------------

    private fun launch(ctx: Context, s0: JSONObject) {
        val id = s0.getString("id")
        if (running.containsKey(id)) return
        val job = Job(id)
        running[id] = job
        try {
            CompressionForegroundService.pv2UploadHold(ctx, true, s0.optString("title"), s0.optString("text"))
        } catch (ignored: Exception) {}
        val t = Thread({
            var wake: PowerManager.WakeLock? = null
            var wifi: WifiManager.WifiLock? = null
            try {
                try {
                    wake = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "piwo:pv2upload").apply { setReferenceCounted(false); acquire(6L * 3600 * 1000) }
                } catch (ignored: Exception) {}
                try {
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_HIGH_PERF else WifiManager.WIFI_MODE_FULL
                    wifi = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                        .createWifiLock(mode, "piwo:pv2upload").apply { setReferenceCounted(false); acquire() }
                } catch (ignored: Exception) {}
                work(ctx, job)
            } catch (e: Throwable) {
                val s = load(ctx, id)
                if (s != null && s.optString("status") == "running") { s.put("error", (e.message ?: e.javaClass.simpleName).take(120)); save(ctx, s) }
            } finally {
                try { wake?.release() } catch (ignored: Exception) {}
                try { wifi?.release() } catch (ignored: Exception) {}
                running.remove(id)
                try { CompressionForegroundService.pv2UploadHold(ctx, false, "", "") } catch (ignored: Exception) {}
            }
        }, "pv2-upload-$id")
        job.thread = t
        t.start()
    }

    private class Addr(val url: String, val headers: Map<String, String>, val at: Long)

    private fun work(ctx: Context, job: Job) {
        val pool = Executors.newFixedThreadPool(8)
        try {
            var s = load(ctx, job.id) ?: return
            val addrs = HashMap<Int, Addr>()
            var conc = s.optInt("pStart", 2).coerceIn(1, 8)
            val pMax = s.optInt("pMax", 4).coerceIn(1, 8)
            val pMin = s.optInt("pMin", 1).coerceIn(1, pMax)
            val slowKbps = s.optLong("slowKbps", 1000)
            val gainPct = s.optInt("gainPct", 15)
            var lastKbps = 0.0
            var lastStepUp = false
            var frozenUp = false
            var failStreak = 0
            var maxPar = conc
            while (!job.cancelled) {
                s = load(ctx, job.id) ?: return
                if (s.optString("status") != "running") return
                if (now() - s.optLong("touchedAt", now()) > IDLE_LIMIT_MS) { finish(ctx, s, "expired", "idle 23 h"); return }
                // PV2 PATCH (2026-12-22): battery saving / Data Saver / idle / network changes into the report
                if (noteStateChanges(ctx, s)) save(ctx, s)
                val done = doneSet(s)
                val parts = s.getInt("parts")
                val missing = (1..parts).filter { it !in done }
                if (missing.isEmpty()) {
                    when (complete(ctx, s, maxPar)) {
                        "done" -> { finish(ctx, s, "done", ""); return }
                        "expired" -> { finish(ctx, s, "expired", "server: upload expired"); return }
                        "forbidden" -> { finish(ctx, s, "failed", "server refused the key"); return }
                        "again" -> continue // pieces the server did not have: sent again
                        else -> { failStreak++; backoff(job, failStreak); continue }
                    }
                }
                waitForNetwork(ctx, job)
                if (job.cancelled) return
                // addresses for the next pieces (≤ 20 per request; renewed before they expire)
                val want = missing.take(20).filter { n -> addrs[n]?.let { now() - it.at < ADDRESS_FRESH_MS } != true }
                if (want.isNotEmpty() && missing.take(conc).any { it in want }) {
                    when (val r = fetchAddresses(s, want, addrs)) {
                        "ok" -> {}
                        "complete" -> { finish(ctx, s, "done", ""); return }
                        "expired" -> { finish(ctx, s, "expired", "server: upload expired"); return }
                        "forbidden" -> { finish(ctx, s, "failed", "server refused the key"); return }
                        else -> { failStreak++; event(s, "addr:${r.take(8)}"); save(ctx, s); backoff(job, failStreak); continue }
                    }
                }
                if (lastKbps in 0.1..slowKbps.toDouble()) conc = 1
                val batch = missing.filter { addrs.containsKey(it) }.take(conc)
                if (batch.isEmpty()) { failStreak++; backoff(job, failStreak); continue }
                maxPar = maxOf(maxPar, batch.size)
                s.put("parallel", batch.size)
                val t0 = now()
                val futures: List<Pair<Int, Future<Int>>> = batch.map { n -> n to pool.submit<Int> { putPart(ctx, job, s, n, addrs[n]!!) } }
                var okBytes = 0L
                var errors = 0
                for ((n, f) in futures) {
                    val code = try { f.get() } catch (e: Exception) { -1 }
                    when {
                        code in 200..299 -> {
                            okBytes += partLen(s, n)
                            synchronized(lock) {
                                val cur = load(ctx, job.id) ?: s
                                val arr = cur.optJSONArray("done") ?: JSONArray().also { cur.put("done", it) }
                                if ((0 until arr.length()).none { arr.getInt(it) == n }) arr.put(n)
                                if (cur.optLong("firstByteAt") == 0L) cur.put("firstByteAt", t0)
                                cur.put("touchedAt", now())
                                s = cur
                            }
                            save(ctx, s)
                        }
                        code == 403 -> addrs.remove(n) // the address expired: a new one next round
                        else -> { errors++; addrs.remove(n) }
                    }
                }
                job.sent.set(0)
                val ms = (now() - t0).coerceAtLeast(1)
                val kbps = okBytes * 8.0 / ms // bytes/ms*8 = kbit/s
                if (okBytes > 0) {
                    s.put("kbps", kbps.toLong())
                    // the approved rule: +1 while the last step up gave ≥ gainPct % more; −1 after errors
                    if (errors > 0) {
                        conc = (conc - 1).coerceAtLeast(pMin); frozenUp = true; lastStepUp = false
                    } else if (lastStepUp && lastKbps > 0 && kbps < lastKbps * (1 + gainPct / 100.0)) {
                        conc = (conc - 1).coerceAtLeast(pMin); frozenUp = true; lastStepUp = false
                    } else if (!frozenUp && conc < pMax && kbps > slowKbps) {
                        conc += 1; lastStepUp = true
                    } else {
                        lastStepUp = false
                    }
                    lastKbps = kbps
                    failStreak = 0
                    val pct = ((doneSet(s).size * 100.0) / parts).toInt()
                    try { CompressionForegroundService.updateProgress(ctx, pct, null) } catch (ignored: Exception) {}
                    save(ctx, s)
                } else if (errors > 0) {
                    failStreak++
                    conc = (conc - 1).coerceAtLeast(pMin)
                    event(s, "err"); save(ctx, s)
                    backoff(job, failStreak)
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun finish(ctx: Context, s: JSONObject, status: String, error: String) {
        s.put("status", status); s.put("error", error); s.put("touchedAt", now())
        if (status == "done" && s.optLong("completedAt") == 0L) s.put("completedAt", now())
        save(ctx, s)
        if (status == "done") try { CompressionForegroundService.updateProgress(ctx, 100, null) } catch (ignored: Exception) {}
    }

    private fun backoff(job: Job, streak: Int) {
        val secs = minOf(60L, 1L shl minOf(streak, 6)) // 2, 4, 8 … 60 s
        var left = secs * 1000
        while (left > 0 && !job.cancelled) { Thread.sleep(500); left -= 500 }
    }

    private fun online(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        if (Build.VERSION.SDK_INT >= 23) {
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    } catch (e: Exception) { true }

    private fun waitForNetwork(ctx: Context, job: Job) {
        var waited = 0
        while (!job.cancelled && !online(ctx) && waited < 600) { Thread.sleep(1000); waited++ }
    }

    // ---- the server (pv2-media, the one-time key) --------------------------------------------------------------------

    private fun post(s: JSONObject, body: JSONObject): Pair<Int, JSONObject> {
        val c = URL(s.getString("base").trimEnd('/') + "/functions/v1/pv2-media").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 20000; c.readTimeout = 40000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            // the project key is optional (pv2-media's key actions need none); sent when the app had it
            val apikey = s.optString("apikey")
            if (apikey.isNotEmpty()) c.setRequestProperty("apikey", apikey)
            val b = body.toString().toByteArray(Charsets.UTF_8)
            c.setFixedLengthStreamingMode(b.size)
            c.outputStream.use { it.write(b) }
            val code = c.responseCode
            val text = try { (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: "" } catch (e: Exception) { "" }
            val j = try { JSONObject(text) } catch (e: Exception) { JSONObject() }
            return code to j
        } finally {
            c.disconnect()
        }
    }

    private fun fetchAddresses(s: JSONObject, parts: List<Int>, into: MutableMap<Int, Addr>): String = try {
        val (code, j) = post(s, JSONObject().put("action", "keyParts").put("path", s.getString("path")).put("uploadId", s.getString("uploadId"))
            .put("key", s.getString("key")).put("parts", JSONArray(parts)))
        when (code) {
            200 -> {
                val arr = j.optJSONArray("parts") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val p = arr.getJSONObject(i)
                    val h = HashMap<String, String>()
                    val hj = p.optJSONObject("headers")
                    if (hj != null) for (k in hj.keys()) h[k] = hj.getString(k)
                    into[p.getInt("part")] = Addr(p.getString("url"), h, now())
                }
                "ok"
            }
            409 -> if (j.optString("error") == "upload_complete") "complete" else "http409"
            410 -> "expired"
            403 -> "forbidden"
            else -> "http$code"
        }
    } catch (e: Exception) { "net" }

    /** All pieces are there: the server joins them (keyComplete), with this upload's report. */
    private fun complete(ctx: Context, s: JSONObject, maxPar: Int): String = try {
        val stats = JSONObject()
        val pickAt = s.optLong("pickAt"); val first = s.optLong("firstByteAt")
        if (pickAt > 0 && first > 0) stats.put("pickToStartMs", first - pickAt)
        if (first > 0) stats.put("uploadMs", now() - first)
        stats.put("bytes", s.optLong("bytes")); stats.put("parts", s.optInt("parts"))
        stats.put("parallelMax", maxPar); stats.put("kbps", s.optLong("kbps")); stats.put("resumes", s.optInt("resumes"))
        stats.put("platform", "android"); stats.put("native", true)
        val ev = s.optJSONArray("events")
        if (ev != null && ev.length() > 0) {
            // PV2 PATCH (2026-12-22): up to 3 × 120 characters (the server's limit per value): events, events2, events3
            val all = (0 until ev.length()).joinToString(",") { ev.getString(it) }
            all.chunked(120).take(3).forEachIndexed { i, part -> stats.put(if (i == 0) "events" else "events${i + 1}", part) }
        }
        val notes = s.optJSONObject("notes")
        if (notes != null) for (k in notes.keys()) if (!stats.has(k)) stats.put(k, notes.get(k))
        val (code, j) = post(s, JSONObject().put("action", "keyComplete").put("path", s.getString("path")).put("uploadId", s.getString("uploadId"))
            .put("key", s.getString("key")).put("stats", stats))
        when (code) {
            200 -> "done"
            409 -> when (j.optString("error")) {
                "upload_complete" -> "done"
                "parts_missing" -> {
                    // the server lacks some pieces (lost receipts): they go up again
                    val miss = j.optJSONArray("missing") ?: JSONArray()
                    val m = (0 until miss.length()).map { miss.getInt(it) }.toSet()
                    synchronized(lock) {
                        val cur = load(ctx, s.getString("id")) ?: s
                        val arr = cur.optJSONArray("done") ?: JSONArray()
                        val keep = JSONArray()
                        for (i in 0 until arr.length()) if (arr.getInt(i) !in m) keep.put(arr.getInt(i))
                        cur.put("done", keep)
                        event(cur, "missing${m.size}")
                        save(ctx, cur)
                    }
                    "again"
                }
                else -> "http409"
            }
            410 -> "expired"
            403 -> "forbidden"
            else -> "http$code"
        }
    } catch (e: Exception) { "net" }

    /** One piece: exactly its bytes of the file, to its own signed address. Returns the HTTP status (-1: network). */
    private fun putPart(ctx: Context, job: Job, s: JSONObject, n: Int, a: Addr): Int {
        val len = partLen(s, n)
        val offset = (n - 1).toLong() * s.getLong("partBytes")
        var c: HttpURLConnection? = null
        var counted = 0L
        try {
            c = URL(a.url).openConnection() as HttpURLConnection
            c.requestMethod = "PUT"
            c.connectTimeout = 20000; c.readTimeout = 120000
            c.doOutput = true
            for ((k, v) in a.headers) if (!k.equals("content-length", true)) c.setRequestProperty(k, v)
            c.setFixedLengthStreamingMode(len)
            RandomAccessFile(File(s.getString("file")), "r").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(64 * 1024)
                var left = len
                c.outputStream.use { out ->
                    while (left > 0) {
                        if (job.cancelled) return -2
                        val r = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (r <= 0) return -3 // the file is shorter than expected
                        out.write(buf, 0, r)
                        left -= r
                        counted += r
                        job.sent.addAndGet(r.toLong())
                    }
                }
            }
            val code = c.responseCode
            try { (if (code < 400) c.inputStream else c.errorStream)?.close() } catch (ignored: Exception) {}
            return code
        } catch (e: Exception) {
            return -1
        } finally {
            job.sent.addAndGet(-counted)
            try { c?.disconnect() } catch (ignored: Exception) {}
        }
    }
}
