package com.floatingweb.app

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import java.io.ByteArrayInputStream
import java.util.Locale
import java.util.concurrent.Executors

object AdBlocker {
    private const val HOSTS_ASSET = "adblock_hosts.txt"
    private val loaderExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var loaded = false

    @Volatile
    private var blockedHosts: HashSet<String> = HashSet()

    private val BLOCKED_URL_PATTERNS = arrayOf(
        "/pagead/",
        "/adserver/",
        "/adservice/",
        "/ads/js/",
        "/ads/iframe",
        "/adsystem/",
        "/doubleclick/",
        "/googlesyndication/",
        "/popunder",
        "/popads",
        "/interstitial-ad",
        "/sponsored/ads",
        "/prebid."
    )

    private val COSMETIC_FILTER_CSS = (
        "ins.adsbygoogle," +
            "[id^=\"google_ads_iframe\"]," +
            "[id^=\"div-gpt-ad\"]," +
            "[data-ad-slot]," +
            "[data-adsbygoogle-status]," +
            ".adsbygoogle," +
            ".ad-banner," +
            ".ad-container," +
            ".ad-slot," +
            ".ad-wrapper," +
            ".advertisement," +
            ".taboola," +
            ".OUTBRAIN," +
            "[id^=\"taboola-\"]," +
            "[id^=\"outbrain_\"]" +
            "{display:none!important;visibility:hidden!important;height:0!important;min-height:0!important;}"
        ).replace("'", "\\'")

    fun init(context: Context) {
        if (loaded) return
        val appContext = context.applicationContext
        loaderExecutor.execute {
            if (loaded) return@execute
            val set = HashSet<String>(512)
            try {
                appContext.assets.open(HOSTS_ASSET).bufferedReader().useLines { lines ->
                    for (rawLine in lines) {
                        val line = rawLine.substringBefore('#').trim().lowercase(Locale.ROOT)
                        if (line.isEmpty()) continue
                        val host = if (line.contains(' ')) {
                            line.substringAfterLast(' ').trim()
                        } else {
                            line
                        }
                        if (host.isNotEmpty() && host.contains('.')) {
                            set.add(host)
                        }
                    }
                }
            } catch (_: Exception) {
            }
            blockedHosts = set
            loaded = true
        }
    }

    fun shouldBlock(request: WebResourceRequest?): Boolean {
        if (request == null || request.isForMainFrame) return false
        val uri = request.url ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false

        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (isHostBlocked(host)) return true

        val pathAndQuery = (uri.path.orEmpty() + (uri.query?.let { "?$it" } ?: ""))
            .lowercase(Locale.ROOT)
        for (pattern in BLOCKED_URL_PATTERNS) {
            if (pathAndQuery.contains(pattern)) return true
        }
        return false
    }

    private fun isHostBlocked(host: String): Boolean {
        val hosts = blockedHosts
        if (hosts.isEmpty()) return false
        var current = host
        while (true) {
            if (hosts.contains(current)) return true
            val dot = current.indexOf('.')
            if (dot == -1 || dot == current.lastIndex) return false
            current = current.substring(dot + 1)
            if (!current.contains('.')) return false
        }
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    fun applyCosmeticFilter(webView: WebView, enabled: Boolean) {
        if (!enabled) {
            webView.evaluateJavascript(
                "var s=document.getElementById('__stellar_adblock_css');if(s)s.remove();",
                null
            )
            return
        }
        val js = """
            (function(){
                if(document.getElementById('__stellar_adblock_css'))return;
                var st=document.createElement('style');
                st.id='__stellar_adblock_css';
                st.textContent='$COSMETIC_FILTER_CSS';
                (document.head||document.documentElement).appendChild(st);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }
}
