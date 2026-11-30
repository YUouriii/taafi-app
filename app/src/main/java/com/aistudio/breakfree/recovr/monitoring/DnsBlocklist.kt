package com.aistudio.breakfree.recovr.monitoring

import android.content.Context
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * Hostname matcher for the on-device DNS filter.
 *
 * Two layers decide whether a name is blocked:
 *
 *  1. **Brand labels** — a short, hard-coded set of adult brands. A host is blocked when
 *     one of its labels is a brand, so `pornhub.com`, `www.pornhub.com` and
 *     `m.pornhub.co.uk` are caught while `notpornhub.example` is not.
 *  2. **The bundled domain list** (`assets/adult_blocklist.txt`) — tens of thousands of
 *     adult domains, plus the encrypted-DNS (DoH) endpoints a browser would use to
 *     bypass this filter. Matching is exact-host plus parent-suffix, so a listed
 *     `example.com` also blocks `cdn.example.com` but never `notexample.com`.
 *
 * The list can be replaced at runtime by a newer copy in the app's files directory
 * ([reload]), which is how an updated list ships without a new APK.
 *
 * Nothing here leaves the device: the list is read from the APK and matched in memory.
 */
object DnsBlocklist {

    private const val TAG = "DnsBlocklist"
    const val ASSET_NAME = "adult_blocklist.txt"
    const val UPDATE_FILE_NAME = "adult_blocklist_update.txt"

    /** Labels that identify an adult brand. A host is blocked if any label matches. */
    private val blockedLabels = setOf(
        // Large tube sites
        "pornhub", "xvideos", "xnxx", "redtube", "youporn", "spankbang",
        "eporner", "tube8", "xhamster", "tnaflix", "drtuber", "hclips",
        "upornia", "txxx", "porntrex", "porn300", "pornhat", "hqporner",
        "ixxx", "vporn", "nuvid", "sexvid", "fuq", "beeg", "motherless",
        // Cams and subscription sites
        "chaturbate", "onlyfans", "stripchat", "cam4", "livejasmin",
        "bongacams", "camsoda", "myfreecams", "flirt4free", "jerkmate",
        "manyvids", "clips4sale", "faphouse", "xhamsterlive",
        // Studios and networks
        "brazzers", "naughtyamerica", "bangbros", "realitykings",
        "mofos", "twistys", "digitalplayground",
        // Comics, games, and dating
        "rule34", "hentai", "e621", "nhentai", "adultfriendfinder",
        "ashleymadison", "seeking",
        // Generic labels that only appear on adult domains
        "porn", "xxx"
    )

    /**
     * Loaded domain rules. Immutable once published, so readers never see a half-built
     * set while the file is being re-read.
     */
    @Volatile
    private var domainRules: Set<String> = emptySet()

    @Volatile
    private var rulesSource: String = "built-in brands only"

    /** True once [load] has finished; the UI shows the real count only then. */
    @Volatile
    var isLoaded: Boolean = false
        private set

    /**
     * Reads the bundled list (and an optional newer copy from [filesDir]) on the calling
     * thread. Call this off the main thread — the list has tens of thousands of lines.
     */
    fun load(context: Context) {
        val update = File(context.filesDir, UPDATE_FILE_NAME)
        if (update.isFile) {
            try {
                val parsed = HashSet<String>(80_000)
                update.forEachLine { parseLineInto(it, parsed) }
                if (parsed.isNotEmpty()) {
                    domainRules = parsed
                    isLoaded = true
                    rulesSource = "updated"
                    Log.i(TAG, "Blocklist ready: ${domainRules.size} domains (updated)")
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the updated blocklist; using the bundled copy", e)
            }
        }

        try {
            val parsed = HashSet<String>(80_000)
            context.assets.open(ASSET_NAME).bufferedReader().useLines { sequence ->
                sequence.forEach { parseLineInto(it, parsed) }
            }
            domainRules = parsed
            isLoaded = true
            rulesSource = "bundled"
            Log.i(TAG, "Blocklist ready: ${domainRules.size} domains (bundled)")
        } catch (e: Exception) {
            Log.e(TAG, "Could not read the bundled blocklist", e)
        }
    }

    /** Parses [lines] and publishes them. Visible for tests. */
    fun loadFromLines(lines: Iterable<String>) {
        val parsed = HashSet<String>(16)
        for (raw in lines) {
            parseLineInto(raw, parsed)
        }
        domainRules = parsed
        isLoaded = true
    }

    private fun parseLineInto(raw: String, parsed: MutableSet<String>) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) return
        // Tolerate hosts-file syntax ("0.0.0.0 example.com") as well as plain names.
        val candidate = if (line.contains(' ') || line.contains('\t')) {
            line.split(' ', '\t').lastOrNull().orEmpty()
        } else {
            line
        }
        val normalized = normalize(candidate) ?: return
        // Never let a bare TLD into the set: that would block the whole internet.
        if (!normalized.contains('.')) return
        parsed.add(normalized)
    }

    /** Number of domains in the loaded list. */
    val domainCount: Int get() = domainRules.size

    /** Where the active list came from: "bundled", "updated", or "built-in brands only". */
    val sourceLabel: String get() = rulesSource

    /**
     * True when [host] (a DNS name such as `www.pornhub.com`) is blocked.
     * `null`, empty and single-label hosts (e.g. `localhost`) are never blocked.
     */
    fun isBlocked(host: String?): Boolean {
        val normalized = normalize(host) ?: return false
        if (normalized.indexOf('.') < 0) return false

        // Check each label against the brand set without allocating split() arrays.
        var start = 0
        var dots = 0
        while (start <= normalized.length) {
            val dot = normalized.indexOf('.', start)
            val end = if (dot < 0) normalized.length else dot
            if (end > start) {
                val label = normalized.substring(start, end)
                if (label in blockedLabels) return true
            }
            if (dot < 0) break
            dots++
            start = dot + 1
        }
        if (dots < 1) return false

        val rules = domainRules
        if (rules.isEmpty()) return false

        // Exact match first, then walk up the parent domains. The loop stops before a
        // bare TLD so a malformed entry can never become a global block.
        var candidateOffset = 0
        while (candidateOffset < normalized.length) {
            val candidate = if (candidateOffset == 0) normalized else normalized.substring(candidateOffset)
            if (candidate in rules) return true
            val dot = normalized.indexOf('.', candidateOffset)
            if (dot < 0) return false
            candidateOffset = dot + 1
            if (normalized.indexOf('.', candidateOffset) < 0) return false
        }
        return false
    }

    /** Number of distinct brands covered by the hard-coded layer, shown in the UI. */
    val brandCount: Int get() = blockedLabels.size

    /**
     * Lower-cases, strips the trailing root dot, and rejects anything that is not a plain
     * DNS name. Returning null keeps malformed or hostile names out of the matcher.
     */
    private fun normalize(host: String?): String? {
        val value = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
        if (value.isEmpty() || value.length > 253) return null
        if (!value.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return null
        return value
    }
}
