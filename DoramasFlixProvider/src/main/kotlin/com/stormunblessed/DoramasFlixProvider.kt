package com.stormunblessed

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class DoramasFlixProvider : MainAPI() {
    companion object {
        private const val API_URL = "https://user-api.seriesapi.co/graphql"

        // Per-site id the web client sends to getEpisodeLinks/getMovieLinks (site config "android").
        private const val APP_ID = "com.asiapp.doramasgo"
        private const val PAGE_SIZE = 32
        private const val EPISODES_PAGE_SIZE = 50
        private const val MAX_EPISODE_PAGES = 40
        private const val EPISODE_PREFIX = "ep:"
        private const val MOVIE_PREFIX = "movie:"
        private val mediaType = "application/json; charset=utf-8".toMediaType()

        private const val ITEM_FIELDS =
            "_id slug name name_es poster poster_path isTVShow"
        private const val PAGE_INFO = "pageInfo { hasNextPage }"

        private const val Q_PAGINATION_DORAMA = """
            query PaginationDorama(${'$'}page: Int, ${'$'}limit: Int, ${'$'}sort: SortDorama, ${'$'}filter: FilterDoramasInput) {
              paginationDorama(page: ${'$'}page, limit: ${'$'}limit, sort: ${'$'}sort, filter: ${'$'}filter) {
                $PAGE_INFO
                items { $ITEM_FIELDS }
              }
            }"""
        private const val Q_PAGINATION_MOVIE = """
            query PaginationMovie(${'$'}page: Int, ${'$'}limit: Int, ${'$'}sort: SortMovie) {
              paginationMovie(page: ${'$'}page, limit: ${'$'}limit, sort: ${'$'}sort, filter: {}) {
                $PAGE_INFO
                items { $ITEM_FIELDS }
              }
            }"""
        private const val Q_SEARCH_DORAMAS = """
            query SearchFullDoramas(${'$'}input: String!, ${'$'}page: Int, ${'$'}perPage: Int, ${'$'}fuzzy: Boolean) {
              searchFullDoramas(input: ${'$'}input, page: ${'$'}page, perPage: ${'$'}perPage, fuzzy: ${'$'}fuzzy) {
                items { $ITEM_FIELDS }
              }
            }"""
        private const val Q_SEARCH_MOVIES = """
            query SearchFullMovies(${'$'}input: String!, ${'$'}page: Int, ${'$'}perPage: Int, ${'$'}fuzzy: Boolean) {
              searchFullMovies(input: ${'$'}input, page: ${'$'}page, perPage: ${'$'}perPage, fuzzy: ${'$'}fuzzy) {
                items { _id slug name name_es poster poster_path }
              }
            }"""
        private const val Q_DETAIL_DORAMA = """
            query DetailDoramaSlug(${'$'}slug: String!) {
              detailDorama(filter: { slug: ${'$'}slug }) {
                _id slug name name_es overview poster poster_path backdrop backdrop_path
                first_air_date genres { name }
                seasons { season_number }
              }
            }"""
        private const val Q_DETAIL_MOVIE = """
            query DetailMovieSlug(${'$'}slug: String!) {
              detailMovie(filter: { slug: ${'$'}slug }) {
                _id slug name name_es overview poster poster_path backdrop backdrop_path
                release_date genres { name }
              }
            }"""
        private const val Q_EPISODES = """
            query EpisodesPagination(${'$'}page: Int!, ${'$'}limit: Int!, ${'$'}serie_id: ID!, ${'$'}season_number: Int!) {
              paginationEpisode(page: ${'$'}page, limit: ${'$'}limit, sort: NUMBER_ASC,
                filter: { serie_id: ${'$'}serie_id, season_number: ${'$'}season_number }) {
                $PAGE_INFO
                items { _id name episode_number season_number still_path still_image }
              }
            }"""
        private const val Q_EPISODE_LINKS = """
            query EpisodeLinksOnline(${'$'}id: ID!, ${'$'}app: String!) {
              getEpisodeLinks(id: ${'$'}id, app: ${'$'}app) { links_online { server lang link } }
            }"""
        private const val Q_MOVIE_LINKS = """
            query MovieLinks(${'$'}id: ID!, ${'$'}app: String!) {
              getMovieLinks(id: ${'$'}id, app: ${'$'}app) { links_online { server lang link } }
            }"""
    }

    override var mainUrl = "https://doramasflix.co"
    override var name = "Doramasflix"
    override var lang = "mx"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama,
        TvType.Movie,
    )

    // ------------------------------------------------------------------ models

    data class GqlRoot(
        @JsonProperty("data") val data: GqlData? = null,
    )

    data class GqlData(
        @JsonProperty("paginationDorama") val paginationDorama: ItemPage? = null,
        @JsonProperty("paginationMovie") val paginationMovie: ItemPage? = null,
        @JsonProperty("searchFullDoramas") val searchFullDoramas: ItemPage? = null,
        @JsonProperty("searchFullMovies") val searchFullMovies: ItemPage? = null,
        @JsonProperty("paginationEpisode") val paginationEpisode: ItemPage? = null,
        @JsonProperty("detailDorama") val detailDorama: Item? = null,
        @JsonProperty("detailMovie") val detailMovie: Item? = null,
        @JsonProperty("getEpisodeLinks") val getEpisodeLinks: Item? = null,
        @JsonProperty("getMovieLinks") val getMovieLinks: Item? = null,
    )

    data class ItemPage(
        @JsonProperty("items") val items: List<Item>? = null,
        @JsonProperty("pageInfo") val pageInfo: PageInfo? = null,
    )

    data class PageInfo(
        @JsonProperty("hasNextPage") val hasNextPage: Boolean? = null,
    )

    data class Item(
        @JsonProperty("_id") val id: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("name_es") val nameEs: String? = null,
        @JsonProperty("overview") val overview: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("poster_path") val posterPath: String? = null,
        @JsonProperty("backdrop") val backdrop: String? = null,
        @JsonProperty("backdrop_path") val backdropPath: String? = null,
        @JsonProperty("still_path") val stillPath: String? = null,
        @JsonProperty("still_image") val stillImage: String? = null,
        @JsonProperty("first_air_date") val firstAirDate: String? = null,
        @JsonProperty("release_date") val releaseDate: String? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("genres") val genres: List<Named>? = null,
        @JsonProperty("seasons") val seasons: List<Item>? = null,
        @JsonProperty("links_online") val linksOnline: List<LinkOnline>? = null,
    )

    data class Named(
        @JsonProperty("name") val name: String? = null,
    )

    data class LinkOnline(
        @JsonProperty("server") val server: String? = null,
        @JsonProperty("lang") val lang: String? = null,
        @JsonProperty("link") val link: String? = null,
    )

    /** What search results and `load()` carry in their url, so no extra lookup is needed. */
    data class ItemRef(
        @JsonProperty("id") val id: String? = null,
        @JsonProperty("slug") val slug: String? = null,
        @JsonProperty("type") val type: String? = null,
    )

    // ------------------------------------------------------------------ helpers

    private suspend fun gql(query: String, variables: Map<String, Any?>): GqlData? {
        val body = mapOf("query" to query, "variables" to variables)
            .toJson()
            .toRequestBody(mediaType)
        return app.post(
            API_URL,
            headers = mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/"),
            requestBody = body,
        ).parsedSafe<GqlRoot>()?.data
    }

    private fun getImageUrl(link: String?): String? {
        if (link.isNullOrBlank()) return null
        return when {
            link.startsWith("http") -> link
            link.startsWith("/") -> "https://image.tmdb.org/t/p/w500$link"
            else -> "https://image.tmdb.org/t/p/w500/$link"
        }
    }

    private fun Item.title(): String = name ?: nameEs ?: "Sin título"

    private fun Item.image(): String? =
        getImageUrl(poster) ?: getImageUrl(posterPath)

    private fun Item.toSearchResponse(isMovie: Boolean): SearchResponse? {
        val itemId = id ?: return null
        val itemSlug = slug ?: return null
        val data = ItemRef(itemId, itemSlug, if (isMovie) "Movie" else "Dorama").toJson()
        return if (isMovie) {
            newMovieSearchResponse(title(), data, TvType.Movie) { this.posterUrl = image() }
        } else {
            newTvSeriesSearchResponse(title(), data, TvType.AsianDrama) { this.posterUrl = image() }
        }
    }

    // ------------------------------------------------------------------ main page

    override val mainPage = mainPageOf(
        "dorama" to "Doramas",
        "movie" to "Películas",
        "variety" to "Variedades",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val isMovie = request.data == "movie"
        val result = if (isMovie) {
            gql(
                Q_PAGINATION_MOVIE,
                mapOf("page" to page, "limit" to PAGE_SIZE, "sort" to "CREATEDAT_DESC"),
            )?.paginationMovie
        } else {
            gql(
                Q_PAGINATION_DORAMA,
                mapOf(
                    "page" to page,
                    "limit" to PAGE_SIZE,
                    "sort" to "CREATEDAT_DESC",
                    "filter" to mapOf("isTVShow" to (request.data == "variety")),
                ),
            )?.paginationDorama
        }
        val items = result?.items.orEmpty().mapNotNull { it.toSearchResponse(isMovie) }
        if (items.isEmpty()) throw ErrorLoadingException("Sin resultados")
        return newHomePageResponse(
            HomePageList(request.name, items),
            hasNext = result?.pageInfo?.hasNextPage == true,
        )
    }

    // ------------------------------------------------------------------ search

    override suspend fun search(query: String): List<SearchResponse> {
        val vars = mapOf("input" to query, "page" to 1, "perPage" to 20, "fuzzy" to true)
        val data = gql(Q_SEARCH_DORAMAS, vars)
        val movies = gql(Q_SEARCH_MOVIES, vars)
        val doramas = data?.searchFullDoramas?.items.orEmpty().mapNotNull { it.toSearchResponse(false) }
        val films = movies?.searchFullMovies?.items.orEmpty().mapNotNull { it.toSearchResponse(true) }
        return doramas + films
    }

    // ------------------------------------------------------------------ load

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseJson<ItemRef>(url)
        val slug = ref.slug ?: return null
        return if (ref.type == "Movie") loadMovie(url, slug) else loadDorama(url, slug)
    }

    private suspend fun loadDorama(url: String, slug: String): LoadResponse? {
        val detail = gql(Q_DETAIL_DORAMA, mapOf("slug" to slug))?.detailDorama ?: return null
        val serieId = detail.id ?: return null

        val episodes = ArrayList<Episode>()
        detail.seasons.orEmpty().mapNotNull { it.seasonNumber }.sorted().forEach { seasonNumber ->
            var page = 1
            while (page <= MAX_EPISODE_PAGES) {
                val res = gql(
                    Q_EPISODES,
                    mapOf(
                        "page" to page,
                        "limit" to EPISODES_PAGE_SIZE,
                        "serie_id" to serieId,
                        "season_number" to seasonNumber,
                    ),
                )?.paginationEpisode
                res?.items.orEmpty().forEach { ep ->
                    val epId = ep.id ?: return@forEach
                    episodes.add(
                        newEpisode("$EPISODE_PREFIX$epId") {
                            this.name = ep.name
                            this.season = ep.seasonNumber ?: seasonNumber
                            this.episode = ep.episodeNumber
                            this.posterUrl = getImageUrl(ep.stillImage) ?: getImageUrl(ep.stillPath)
                        }
                    )
                }
                if (res?.pageInfo?.hasNextPage != true) break
                page++
            }
        }

        return newTvSeriesLoadResponse(detail.title(), url, TvType.AsianDrama, episodes) {
            this.posterUrl = detail.image()
            this.backgroundPosterUrl = getImageUrl(detail.backdrop) ?: getImageUrl(detail.backdropPath)
            this.plot = detail.overview
            this.tags = detail.genres.orEmpty().mapNotNull { it.name }.distinct()
            this.year = detail.firstAirDate?.take(4)?.toIntOrNull()
        }
    }

    private suspend fun loadMovie(url: String, slug: String): LoadResponse? {
        val detail = gql(Q_DETAIL_MOVIE, mapOf("slug" to slug))?.detailMovie ?: return null
        val movieId = detail.id ?: return null
        // Link urls are signed and expire, so only the id is stored and links are fetched on play.
        return newMovieLoadResponse(detail.title(), url, TvType.Movie, "$MOVIE_PREFIX$movieId") {
            this.posterUrl = detail.image()
            this.backgroundPosterUrl = getImageUrl(detail.backdrop) ?: getImageUrl(detail.backdropPath)
            this.plot = detail.overview
            this.tags = detail.genres.orEmpty().mapNotNull { it.name }.distinct()
            this.year = detail.releaseDate?.take(4)?.toIntOrNull()
        }
    }

    // ------------------------------------------------------------------ links

    private fun getLangById(id: String?): String? {
        return when (id) {
            "13109" -> "Coreano"
            "13110" -> "Japones"
            "13111" -> "Mandarin"
            "13112" -> "Tailandes"
            "37" -> "Castellano"
            "38" -> "Latino"
            "192" -> "Subtitulado"
            else -> id
        }
    }

    /**
     * The API hands out `embedshortener.co/e/<jwt>` urls whose payload carries the real embed url
     * base64-encoded in `link`. Decoding it saves a request and avoids the shortener's expiry.
     */
    private fun resolveLink(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        if (!raw.contains("embedshortener")) return raw
        return try {
            val payload = raw.substringAfter("/e/").split(".").getOrNull(1) ?: return raw
            val json = base64Decode(payload.fixBase64())
            val encoded = Regex(""""link"\s*:\s*"([^"]+)"""").find(json)?.groupValues?.get(1)
                ?: return raw
            base64Decode(encoded.fixBase64())
        } catch (e: Exception) {
            raw
        }
    }

    private fun String.fixBase64(): String =
        replace('-', '+').replace('_', '/').let { it + "=".repeat((4 - it.length % 4) % 4) }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // newEpisode/newMovieLoadResponse may prefix a relative data string with mainUrl.
        val key = data.substringAfterLast('/')
        val links = when {
            key.startsWith(MOVIE_PREFIX) ->
                gql(Q_MOVIE_LINKS, mapOf("id" to key.removePrefix(MOVIE_PREFIX), "app" to APP_ID))
                    ?.getMovieLinks?.linksOnline

            key.startsWith(EPISODE_PREFIX) ->
                gql(Q_EPISODE_LINKS, mapOf("id" to key.removePrefix(EPISODE_PREFIX), "app" to APP_ID))
                    ?.getEpisodeLinks?.linksOnline

            else -> null
        }.orEmpty()
        if (links.isEmpty()) return false

        links.amap { link ->
            val url = resolveLink(link.link)?.let { fixHostsLinks(it) } ?: return@amap
            loadSourceNameExtractor(getLangById(link.lang), url, mainUrl, subtitleCallback, callback)
        }
        return true
    }
}

fun fixHostsLinks(url: String): String {
    return url
        .replaceFirst("https://hglink.to", "https://streamwish.to")
        .replaceFirst("https://swdyu.com", "https://streamwish.to")
        .replaceFirst("https://cybervynx.com", "https://streamwish.to")
        .replaceFirst("https://dumbalag.com", "https://streamwish.to")
        .replaceFirst("https://mivalyo.com", "https://vidhidepro.com")
        .replaceFirst("https://dinisglows.com", "https://vidhidepro.com")
        .replaceFirst("https://dhtpre.com", "https://vidhidepro.com")
        .replaceFirst("https://filemoon.link", "https://filemoon.sx")
        .replaceFirst("https://sblona.com", "https://watchsb.com")
        .replaceFirst("https://lulu.st", "https://lulustream.com")
        .replaceFirst("https://uqload.to", "https://uqload.co")
        .replaceFirst("https://uqload.io", "https://uqload.com")
        .replaceFirst("https://uqload.cx", "https://uqload.com")
        .replaceFirst("https://do7go.com", "https://dood.la")
}
