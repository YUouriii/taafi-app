package com.aistudio.breakfree.recovr.monitoring

import java.util.Locale

/**
 * Maps a search engine's own hostname to the frontend that cannot turn SafeSearch off.
 *
 * This is the standard "DNS SafeSearch" technique: Google, Bing, DuckDuckGo and YouTube
 * each run a dedicated frontend whose IP answers every request with filtering forced on.
 * The shield does not hard-code those addresses — it asks the resolver where the
 * SafeSearch host lives (see [DnsPacket.buildQuery]) and hands the resulting address back
 * for the original name, so the pinning keeps working if the provider moves.
 *
 * Only the **search surfaces** are pinned. `accounts.google.com`, `mail.google.com` and
 * `youtubei.googleapis.com` are deliberately left alone: pinning a whole parent domain
 * would break sign-in, mail and the YouTube app's API traffic.
 */
object SafeSearchDns {

    private const val GOOGLE_SAFE = "forcesafesearch.google.com"
    private const val BING_SAFE = "strict.bing.com"
    private const val DUCKDUCKGO_SAFE = "safe.duckduckgo.com"
    private const val YOUTUBE_RESTRICTED = "restrict.youtube.com"

    /** google.com, www.google.co.uk … but never a service host such as mail.google.com. */
    private val googleSearch = Regex("^(www\\.)?google\\.[a-z]{2,3}(\\.[a-z]{2})?$")

    /** bing.com, www.bing.com, cn.bing.com. */
    private val bingSearch = Regex("^(www\\.|cn\\.)?bing\\.com$")

    /** duckduckgo.com, html.duckduckgo.com, lite.duckduckgo.com. */
    private val duckDuckGoSearch = Regex("^(www\\.|html\\.|lite\\.)?duckduckgo\\.com$")

    /** youtube.com, www.youtube.com, m.youtube.com — not the app's API host. */
    private val youTubeSearch = Regex("^(www\\.|m\\.)?youtube\\.com$")

    private val youTubeNoCookie = Regex("^(www\\.)?youtube-nocookie\\.com$")

    /** Number of search surfaces covered, shown in the UI. */
    val ruleCount: Int get() = 4

    /**
     * The SafeSearch hostname that should answer for [host], or null when [host] is not a
     * search surface this shield pins.
     */
    fun targetFor(host: String?): String? {
        val normalized = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
        if (normalized.isEmpty() || !normalized.contains('.')) return null

        return when {
            googleSearch.matches(normalized) -> GOOGLE_SAFE
            bingSearch.matches(normalized) -> BING_SAFE
            duckDuckGoSearch.matches(normalized) -> DUCKDUCKGO_SAFE
            youTubeSearch.matches(normalized) -> YOUTUBE_RESTRICTED
            youTubeNoCookie.matches(normalized) -> YOUTUBE_RESTRICTED
            else -> null
        }
    }
}
