package com.stormunblessed

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.TimeZone


class SoloLatinoProvider : MainAPI() {
    override var mainUrl = "https://sololatino.net"
    override var name = "SoloLatino"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.Cartoon,
    )

    private val browserHeaders = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
        "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
        "Referer" to "$mainUrl/",
        "Sec-Ch-Ua-Mobile" to "?1",
        "Sec-Ch-Ua-Platform" to "\"Android\"",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "same-origin",
    )

    override val mainPage = mainPageOf(
        "peliculas" to "Peliculas",
        "series" to "Series",
        "animes" to "Animes",
        "peliculas?genero=animacion&sort=popular" to "Cartoons",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val document = app.get("$mainUrl/${request.data}${separator}page=$page", headers = browserHeaders).document
        val home = document.select("div.card")
            .mapNotNull { it.toSearchResult() }
        val hasNext = document.selectFirst("a[href*='page=']:contains(›)") != null
        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = false
            ),
            hasNext = hasNext
        )
    }

    /** Clean whitespace and malformed characters from href attributes the site emits. */
    private fun String?.cleanHref(): String? =
        this?.trim()?.replace(" ", "%20")

    private fun Element.toSearchResult(): SearchResponse {
        val title = this.selectFirst("div.card__info p.card__title")?.text() ?: "xd"
        val link = this.selectFirst("a")?.attr("href")?.cleanHref() ?: "xd"
        val img = this.selectFirst("a div.card__poster-wrap img.card__poster")?.attr("src")
        val type = if (link.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
        return newMovieSearchResponse(title, link, type) {
            this.posterUrl = img
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        val document = app.get("$mainUrl/buscar?q=$encoded", headers = browserHeaders).document
        val results =
            document.select("div.card").mapNotNull { it.toSearchResult() }
        return results
    }

    class MainTemporada(elements: Map<String, List<MainTemporadaElement>>) :
        HashMap<String, List<MainTemporadaElement>>(elements)

    data class MainTemporadaElement(
        val title: String? = null,
        val image: String? = null,
        val season: Int? = null,
        val episode: Int? = null
    )

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = browserHeaders).document
        val tvType = if (url.contains("/pelicula/")) TvType.Movie else TvType.TvSeries
        val title = doc.selectFirst(".w-44")!!.attr("alt")
        val poster = doc.selectFirst(".w-44")!!.attr("src")
        val backimage = doc.selectFirst(".detail-hero__bg")?.attr("style")?.substringAfter("url('")?.substringBefore("');")
        val description = doc.selectFirst("p.text-sm.leading-relaxed.max-w-2xl")!!.text()
        val year = doc.selectFirst("div.flex.flex-wrap.items-center.text-sm span")?.text()?.toIntOrNull()
        val tags = doc.select("div.flex-1.min-w-0 a[href*=/genero/]").map { it.text() }
        val recommendations = doc.select("div[id*=scroll-related] div.card").mapNotNull { it.toSearchResult() }
        val episodes = doc.select("div[data-season-panel]").flatMap {
            val season = it.attr("data-season-panel").toIntOrNull()
            it.select("a.ep-item").mapIndexed { idx, it ->
                val url = it.attr("href").cleanHref()
                val title = it.selectFirst("p.text-sm.font-semibold.text-white.leading-tight")?.text()
                val img = it.selectFirst("img.ep-thumb")?.attr("src")
                newEpisode(url){
                        this.name = title
                        this.season = season
                        this.episode = idx+1
                        this.posterUrl = img
                    }
            }
        }

        return when (tvType) {
            TvType.TvSeries -> {
                newTvSeriesLoadResponse(
                    title,
                    url, tvType, episodes,
                ) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backimage ?: poster
                    this.plot = description
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }
            }

            TvType.Movie -> {
                newMovieLoadResponse(title, url, tvType, url) {
                    this.posterUrl = poster
                    this.backgroundPosterUrl = backimage ?: poster
                    this.plot = description
                    this.tags = tags
                    this.year = year
                    this.recommendations = recommendations
                }
            }

            else -> null
        }
    }


    private fun parseServerSkewMs(dateHeader: String?): Long {
        if (dateHeader.isNullOrBlank()) return 0L
        return runCatching {
            val sdf = java.text.SimpleDateFormat(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                Locale.US
            ).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val serverMs = sdf.parse(dateHeader)?.time ?: return@runCatching 0L
            serverMs - System.currentTimeMillis()
        }.getOrDefault(0L)
    }

    // The site signs /api/player-url requests from its own JS; without this header the API answers 404.
    private fun computeSlRender(token: String, clockOffsetMs: Long): String {
        val minuteBucket = (System.currentTimeMillis() + clockOffsetMs) / 60_000L
        val payload = "$token:$minuteBucket:sololatino_render_shield_2026"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xff
            if (b < 16) hex.append('0')
            hex.append(b.toString(16))
        }
        return hex.toString()
    }


    private suspend fun postPlayer(
        endpoint: String,
        token: String,
        baseHeaders: Map<String, String>,
        clockOffsetMs: Long,
        cookies: Map<String, String>,
    ): PlayerResponse? {
        val headers = baseHeaders + ("X-SL-Render" to computeSlRender(token, clockOffsetMs))
        return app.post(
            "$mainUrl/api/$endpoint",
            headers = headers,
            cookies = cookies,
            json = mapOf("t" to token)
        ).parsedSafe<PlayerResponse>()?.takeIf { it.url.isNotBlank() }
    }

    private fun normalizePlayerUrl(raw: String): String? = when {
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("/") -> "$mainUrl$raw"
        raw.startsWith("http") -> raw
        else -> null
    }

    private fun detectDirectStreamType(url: String, resolvedType: String): ExtractorLinkType? {
        val type = resolvedType.substringBefore(';').trim().lowercase()
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        return when {
            type in setOf("m3u8", "hls", "application/vnd.apple.mpegurl", "application/x-mpegurl") ||
                path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            type in setOf("mp4", "webm", "mkv", "video/mp4", "video/webm", "video/x-matroska") ||
                path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mkv") ->
                ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private suspend fun emitDirectLink(
        groupLang: String,
        serverName: String,
        url: String,
        type: ExtractorLinkType,
        referer: String,
        callback: (ExtractorLink) -> Unit,
    ) {
        callback.invoke(
            newExtractorLink(
                normalizeSourceServer(serverName),
                standardSourceName(groupLang, serverName),
                url,
            ) {
                this.type = type
                this.referer = referer
                this.headers = mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "*/*",
                    "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
                    "Referer" to referer,
                )
            }
        )
    }

    private suspend fun dispatchResolvedLink(
        groupLang: String,
        serverName: String,
        url: String,
        resolvedType: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0,
    ) {
        if (depth > 2) return
        detectDirectStreamType(url, resolvedType)?.let { type ->
            emitDirectLink(groupLang, serverName, url, type, referer, callback)
            return
        }
        when {
            url.startsWith("https://embed69.org/") ->
                Embed69Extractor.load(url, referer, subtitleCallback, callback)
            url.startsWith("https://player.pelisserieshoy.com/") ->
                PelisserieshoyExtractor.load(url, subtitleCallback, callback)
            url.startsWith("https://xupalace.org/video") -> {
                val regex = """(go_to_player|go_to_playerVast)\('(.*?)'""".toRegex()
                regex.findAll(app.get(url, headers = browserHeaders).document.html())
                    .map { it.groupValues[2] }
                    .toList()
                    .amap { loadSourceNameExtractor(groupLang, it, referer, subtitleCallback, callback) }
            }
            else -> {
                val res = app.get(url, headers = browserHeaders)
                val iframe = res.document.selectFirst("iframe[src]")?.attr("src")
                    ?.let { normalizePlayerUrl(it) }
                if (iframe != null) {
                    dispatchResolvedLink(
                        groupLang, serverName, iframe, "iframe", referer,
                        subtitleCallback, callback, depth + 1
                    )
                } else {
                    loadSourceNameExtractor(groupLang, url, referer, subtitleCallback, callback)
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val docRes = app.get(data, headers = browserHeaders)
        val doc = docRes.document
        var clockOffsetMs = parseServerSkewMs(docRes.headers["Date"])

        // Laravel Sanctum CSRF: establish a session and grab the XSRF-TOKEN cookie.
        // The API rejects X-CSRF-TOKEN from the meta tag ("CSRF token mismatch") and
        // requires the Origin header plus the URL-decoded cookie as X-XSRF-TOKEN.
        val allCookies = if (docRes.cookies.containsKey("XSRF-TOKEN")) {
            docRes.cookies
        } else {
            val csrfRes = app.get("$mainUrl/sanctum/csrf-cookie", headers = browserHeaders, cookies = docRes.cookies)
            csrfRes.headers["Date"]?.let { clockOffsetMs = parseServerSkewMs(it) }
            docRes.cookies + csrfRes.cookies
        }
        val xsrfToken = allCookies["XSRF-TOKEN"]?.let { raw ->
            try {
                URLDecoder.decode(raw, "UTF-8")
            } catch (e: Exception) {
                raw
            }
        } ?: ""

        val baseHeaders = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "X-XSRF-TOKEN" to xsrfToken,
            "Origin" to mainUrl,
            "Referer" to data,
            "Accept-Language" to "es-419,es;q=0.9,en;q=0.8",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin",
        )
        // Language groups ("mx" -> Latino) each hold their own server buttons
        val langGroups: List<Pair<String, Elements>> = doc.select("div[data-lang-group]")
            .mapNotNull { group ->
                val buttons = group.select("button.server-btn")
                if (buttons.isEmpty()) null else group.attr("data-lang-group") to buttons
            }
            .takeIf { it.isNotEmpty() }
            ?: listOf(lang to doc.select("button.server-btn"))

        val lazyEmbedToken = doc.selectFirst("#player-frame[data-lazy-embed]")
            ?.attr("data-lazy-embed")
            ?.takeIf { it.isNotBlank() }

        langGroups.forEach { (groupLang, buttons) ->
            buttons.amap { btn ->
                val serverName = btn.text().trim()
                val token = btn.attr("data-player-token")
                if (token.isNotBlank()) {
                    val resolved = postPlayer("player-url", token, baseHeaders, clockOffsetMs, allCookies)
                        ?: return@amap
                    val url = normalizePlayerUrl(resolved.url) ?: return@amap
                    dispatchResolvedLink(
                        groupLang, serverName, url, resolved.type,
                        referer = data, subtitleCallback = subtitleCallback, callback = callback,
                    )
                }
            }
        }

        if (langGroups.all { it.second.isEmpty() } && lazyEmbedToken != null) {
            val resolved = postPlayer("player-embed", lazyEmbedToken, baseHeaders, clockOffsetMs, allCookies)
            val url = resolved?.let { normalizePlayerUrl(it.url) }
            if (resolved != null && url != null) {
                dispatchResolvedLink(
                    lang, name, url, resolved.type,
                    referer = data, subtitleCallback = subtitleCallback, callback = callback,
                )
            }
        }
        return true
    }
}

data class PlayerResponse(
    val url: String = "",
    val type: String = "",
)