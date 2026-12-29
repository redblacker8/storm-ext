package com.stormunblessed

import android.util.Base64
import android.util.Log
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withTimeoutOrNull

/** Timeouts and concurrency caps for the embed69 / Voe extractors. */
private object Embed69Concurrency {
    const val EMBED69_TIMEOUT_MS = 25_000L
    const val EXTRACTOR_TIMEOUT_MS = 15_000L
    const val ALTCHA_TIMEOUT_MS = 10_000L
    const val POW_TIMEOUT_MS = 10_000L
    const val MAX_CONCURRENT_EMBED69_SERVERS = 3
    const val MAX_CONCURRENT_EXTRACTORS = 4
    const val MAX_CONCURRENT_CPU = 2

    private val extractorSemaphore = Semaphore(MAX_CONCURRENT_EXTRACTORS)
    private val cpuSemaphore = Semaphore(MAX_CONCURRENT_CPU)

    suspend fun <T> withExtractorPermit(block: suspend () -> T): T =
        extractorSemaphore.withPermit { block() }

    suspend fun <T> withCpuPermit(block: suspend () -> T): T =
        cpuSemaphore.withPermit { block() }

    suspend fun <T> forEachLimited(
        items: Collection<T>,
        maxConcurrency: Int,
        block: suspend (T) -> Unit,
    ) {
        if (items.isEmpty()) return
        val workers = minOf(items.size, maxConcurrency.coerceAtLeast(1))
        if (workers == 1) {
            items.forEach { block(it) }
            return
        }
        val queue = Channel<T>(Channel.UNLIMITED)
        items.forEach { queue.trySend(it) }
        queue.close()
        coroutineScope {
            repeat(workers) {
                launch {
                    for (item in queue) block(item)
                }
            }
        }
    }
}

object Embed69Extractor {
    private const val TAG = "SoloLatino"
    private const val MAX_ALTCHA_ATTEMPTS = 1024
    private const val ALTCHA_TIMEOUT_MS = Embed69Concurrency.ALTCHA_TIMEOUT_MS
    private const val MAX_ALTCHA_COST = 100_000
    private const val MAX_ALTCHA_KEY_LENGTH = 128
    private val VOE_REDIRECT = Regex("""window\.location\.href\s*=\s*'([^']+)'""")
    private val ALTCHA_PARAMETERS = Regex(""""parameters"\s*:\s*(\{[^{}]*\})""")
    private val ALTCHA_SIGNATURE = Regex(""""signature"\s*:\s*"([^"]+)"""")
    private val ALTCHA_NONCE = Regex(""""nonce"\s*:\s*"([0-9a-fA-F]+)"""")
    private val ALTCHA_SALT = Regex(""""salt"\s*:\s*"([0-9a-fA-F]+)"""")
    private val ALTCHA_KEY_PREFIX = Regex(""""keyPrefix"\s*:\s*"([0-9a-fA-F]+)"""")
    private val ALTCHA_COST = Regex(""""cost"\s*:\s*(\d+)""")
    private val ALTCHA_KEY_LENGTH = Regex(""""keyLength"\s*:\s*(\d+)""")
    private val VOE_SOURCE = Regex(""""source"\s*:\s*"([^"]+)"""")
    private val VOE_DIRECT = Regex(""""direct_access_url"\s*:\s*"([^"]+)"""")
    private val ANUBIS_CHALLENGE = Regex(
        """<script[^>]*id="anubis_challenge"[^>]*>(.*?)</script>""",
        RegexOption.DOT_MATCHES_ALL
    )
    private const val MAX_ANUBIS_NONCE = 8_000_000L

    private val ANUBIS_CHALLENGE_HTTP_CODES = setOf(401, 403, 503)
    private val ANUBIS_PASS_REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private val BLOCK_CHALLENGE_ID = Regex(
        """\bid\s*=\s*["'](?:anubis_challenge|challenge-error-text|challenge-running|cf-error-details)["']""",
        RegexOption.IGNORE_CASE
    )
    private val HTML_TITLE = Regex(
        """<title[^>]*>(.*?)</title>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    
    suspend fun load(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val completed = withTimeoutOrNull(Embed69Concurrency.EMBED69_TIMEOUT_MS) {
            val result = fetchHtml(url, referer)
            if (result == null) {
                Log.w(TAG, "EMBED69 step=load FAIL | reason=fetchHtml_null url=$url found=0 decrypted=0 extracted=0")
                return@withTimeoutOrNull true
            }
            loadFromHtml(
                html = result.html,
                referer = url,
                subtitleCallback = subtitleCallback,
                callback = callback,
                httpCode = result.httpCode,
                sourceUrl = url,
            )
            true
        }
        if (completed == null) {
            Log.w(
                TAG,
                "EMBED69 step=timeout | url=$url timeoutMs=${Embed69Concurrency.EMBED69_TIMEOUT_MS}"
            )
        }
    }

    suspend fun loadFromDocument(
        doc: org.jsoup.nodes.Document,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val completed = withTimeoutOrNull(Embed69Concurrency.EMBED69_TIMEOUT_MS) {
            loadFromHtml(doc.html(), referer, subtitleCallback, callback)
            true
        }
        if (completed == null) {
            Log.w(
                TAG,
                "EMBED69 step=timeout | url=$referer timeoutMs=${Embed69Concurrency.EMBED69_TIMEOUT_MS}"
            )
        }
    }

    private suspend fun loadFromHtml(
        html: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        httpCode: Int? = null,
        sourceUrl: String = referer,
    ) {
        val httpLabel = httpCode?.toString() ?: "doc"
        // The player markup moved the payload/keys inside an IIFE and changed the key
        // derivation, so parse both schemes instead of relying on fixed offsets.
        val aesKey = deriveKeyFromScript(html)
        if (aesKey == null) {
            Log.w(
                TAG,
                "EMBED69 step=derive_key FAIL | http=$httpLabel url=$sourceUrl htmlLen=${html.length} " +
                    "anubis=${ANUBIS_CHALLENGE.containsMatchIn(html)} ${describeMissingKey(html)} " +
                    "found=0 decrypted=0 extracted=0"
            )
            return
        }
        val dataLink = DATA_LINK.find(html)?.groupValues?.get(1)
        if (dataLink == null) {
            Log.w(
                TAG,
                "EMBED69 step=find_dataLink FAIL | http=$httpLabel url=$sourceUrl htmlLen=${html.length} " +
                    "found=0 decrypted=0 extracted=0"
            )
            return
        }
        val parsed = AppUtils.tryParseJson<List<ServersByLang>>(dataLink)
        if (parsed == null) {
            Log.w(
                TAG,
                "EMBED69 step=parse_dataLink FAIL | http=$httpLabel url=$sourceUrl dataLinkLen=${dataLink.length} " +
                    "sample=${dataLink.take(200)} found=0 decrypted=0 extracted=0"
            )
            return
        }

        val totalEmbeds = AtomicInteger(0)
        val withLinkCount = AtomicInteger(0)
        val decryptedCount = AtomicInteger(0)
        val decryptFailedCount = AtomicInteger(0)
        val extractedCount = AtomicInteger(0)
        val trackedCallback: (ExtractorLink) -> Unit = { link ->
            extractedCount.incrementAndGet()
            callback(link)
        }

        val decryptedTargets = ArrayList<Pair<String?, String>>()
        for (lang in parsed) {
            val langName = lang.videoLanguage ?: "?"
            totalEmbeds.addAndGet(lang.sortedEmbeds.size)
            val serverEntries = lang.sortedEmbeds.mapNotNull { server ->
                server.link?.let { server to it }
            }
            withLinkCount.addAndGet(serverEntries.size)
            for ((server, encrypted) in serverEntries) {
                currentCoroutineContext().ensureActive()
                val decrypted = decryptAES(encrypted, aesKey)
                if (decrypted == null) {
                    decryptFailedCount.incrementAndGet()
                    Log.w(
                        TAG,
                        "EMBED69 step=decrypt FAIL | http=$httpLabel lang=$langName " +
                            "server=${server.servername ?: "?"} encLen=${encrypted.length}"
                    )
                } else {
                    decryptedCount.incrementAndGet()
                    decryptedTargets.add(lang.videoLanguage to decrypted)
                }
            }
        }

        var completed = false
        try {
            Embed69Concurrency.forEachLimited(
                items = decryptedTargets,
                maxConcurrency = Embed69Concurrency.MAX_CONCURRENT_EMBED69_SERVERS,
            ) { (videoLanguage, decryptedUrl) ->
                val langName = videoLanguage ?: "?"
                val serverEmitted = AtomicInteger(0)
                try {
                    loadServer(
                        videoLanguage,
                        decryptedUrl,
                        referer,
                        subtitleCallback,
                    ) { link ->
                        serverEmitted.incrementAndGet()
                        trackedCallback(link)
                    }
                    if (serverEmitted.get() == 0) {
                        Log.w(
                            TAG,
                            "EMBED69 step=server EMPTY | http=$httpLabel lang=$langName url=$decryptedUrl"
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(
                        TAG,
                        "EMBED69 step=server FAIL | http=$httpLabel lang=$langName url=$decryptedUrl " +
                            "err=${e.javaClass.simpleName}: ${e.message}"
                    )
                }
            }
            completed = true
        } finally {
            val step = if (completed) "done" else "incomplete"
            val summary = "EMBED69 step=$step | http=$httpLabel url=$sourceUrl langs=${parsed.size} " +
                "found=${totalEmbeds.get()} withLink=${withLinkCount.get()} " +
                "decrypted=${decryptedCount.get()} decryptFailed=${decryptFailedCount.get()} " +
                "extracted=${extractedCount.get()}"
            if (extractedCount.get() == 0 || !completed) {
                Log.w(TAG, summary)
            } else {
                Log.d(TAG, summary)
            }
        }
    }

    /**
     * embed69.org is gated by an Anubis proof-of-work wall ("Making sure you're not a bot!").
     * Solve the challenge (sha256(randomData + nonce) with `difficulty` leading zero nibbles) and
     * replay the page with the auth cookie the pass-challenge endpoint hands out.
     */
    private data class HtmlFetchResult(val html: String, val httpCode: Int)

    private data class HttpSnapshot(
        val code: Int,
        val finalUrl: String,
        val text: String,
        val cookies: Map<String, String>,
        val cfMitigated: String?,
    )

    private suspend fun safeGet(
        step: String,
        url: String,
        referer: String? = null,
        cookies: Map<String, String> = emptyMap(),
        allowRedirects: Boolean = true,
    ): HttpSnapshot? {
        return try {
            val res = app.get(
                url,
                referer = referer,
                cookies = cookies,
                allowRedirects = allowRedirects,
            )
            HttpSnapshot(
                code = res.code,
                finalUrl = res.url,
                text = res.text,
                cookies = res.cookies,
                cfMitigated = res.headers["cf-mitigated"],
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(
                TAG,
                "EMBED69 step=$step NET_FAIL | url=$url err=${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    private fun extractOrigin(rawUrl: String): String? = runCatching {
        val uri = URI(rawUrl)
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" }
            ?: return@runCatching null
        val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
        val port = uri.port
        val needsPort = port != -1 &&
            !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))
        if (needsPort) "$scheme://$host:$port" else "$scheme://$host"
    }.getOrNull()

    private fun isCfChallenge(cfMitigated: String?): Boolean =
        cfMitigated?.equals("challenge", ignoreCase = true) == true

    private fun detectBlockReason(html: String, cfMitigated: String?): String? {
        if (isCfChallenge(cfMitigated)) {
            return "cf-mitigated=$cfMitigated"
        }
        val idMatch = BLOCK_CHALLENGE_ID.find(html)
        if (idMatch != null) {
            return "challenge_node(${idMatch.value})"
        }
        val title = HTML_TITLE.find(html)?.groupValues?.get(1)
            ?.replace("&#39;", "'")
            ?.replace("&#x27;", "'", ignoreCase = true)
            ?.replace("&apos;", "'", ignoreCase = true)
            ?.trim()
            .orEmpty()
        val isBlockTitle = title.equals("Just a moment...", ignoreCase = true) ||
            title.equals("Un momento...", ignoreCase = true) ||
            title.contains("Attention Required! | Cloudflare", ignoreCase = true) ||
            title.equals("Access denied", ignoreCase = true) ||
            title.equals("Acceso denegado", ignoreCase = true) ||
            title.equals("Making sure you're not a bot!", ignoreCase = true)
        return if (isBlockTitle) "block_title('$title')" else null
    }

    private suspend fun fetchHtml(url: String, referer: String?): HtmlFetchResult? {
        val first = safeGet("fetch_initial", url, referer = referer) ?: return null
        val firstHtml = first.text
        Log.d(
            TAG,
            "EMBED69 step=fetch_initial | http=${first.code} url=$url finalUrl=${first.finalUrl} " +
                "len=${firstHtml.length} cookies=${first.cookies.keys}"
        )

        if (isCfChallenge(first.cfMitigated)) {
            Log.w(
                TAG,
                "EMBED69 step=fetch_initial CF_CHALLENGE | http=${first.code} url=$url " +
                    "cfMitigated=${first.cfMitigated}"
            )
            return null
        }

        val challengeJson = ANUBIS_CHALLENGE.find(firstHtml)?.groupValues?.get(1)
        if (challengeJson == null) {
            if (first.code !in 200..299) {
                Log.w(
                    TAG,
                    "EMBED69 step=fetch_initial HTTP_FAIL | http=${first.code} url=$url " +
                        "finalUrl=${first.finalUrl} body=${firstHtml.take(200)}"
                )
                return null
            }
            detectBlockReason(firstHtml, first.cfMitigated)?.let { reason ->
                Log.w(
                    TAG,
                    "EMBED69 step=fetch_initial BLOCKED_PAGE | http=${first.code} url=$url " +
                        "finalUrl=${first.finalUrl} reason=$reason"
                )
                return null
            }
            if (firstHtml.isBlank()) {
                Log.w(
                    TAG,
                    "EMBED69 step=fetch_initial EMPTY_BODY | http=${first.code} url=$url " +
                        "finalUrl=${first.finalUrl}"
                )
                return null
            }
            return HtmlFetchResult(firstHtml, first.code)
        }

        if (first.code !in 200..299 && first.code !in ANUBIS_CHALLENGE_HTTP_CODES) {
            Log.w(
                TAG,
                "EMBED69 step=fetch_initial CHALLENGE_HTTP_FAIL | http=${first.code} url=$url " +
                    "finalUrl=${first.finalUrl} body=${firstHtml.take(200)}"
            )
            return null
        }
        if (first.code !in 200..299) {
            Log.d(
                TAG,
                "EMBED69 step=anubis_detected | http=${first.code} url=$url (se intentará resolver reto)"
            )
        }

        val page = AppUtils.tryParseJson<AnubisPage>(challengeJson)
        if (page == null) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_parse FAIL | http=${first.code} url=$url " +
                    "len=${challengeJson.length} sample=${challengeJson.take(200)}"
            )
            return null
        }
        val challenge = page.challenge
        val id = challenge?.id?.takeIf { it.isNotBlank() }
        val randomData = challenge?.randomData?.takeIf { it.isNotBlank() }
        if (id == null || randomData == null) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_fields FAIL | http=${first.code} url=$url " +
                    "hasChallenge=${challenge != null} hasId=${id != null} hasRandomData=${randomData != null}"
            )
            return null
        }
        val difficulty = page.rules?.difficulty ?: 4
        val nonce = solveAnubisNonce(randomData, difficulty)
        if (nonce == null) {
            Log.w(TAG, "EMBED69 step=anubis_pow FAIL | http=${first.code} url=$url difficulty=$difficulty")
            return null
        }
        val targetUrl = first.finalUrl.takeIf { extractOrigin(it) != null } ?: url
        val origin = extractOrigin(targetUrl)
        if (origin == null) {
            Log.w(TAG, "EMBED69 step=anubis_origin FAIL | http=${first.code} url=$url finalUrl=${first.finalUrl}")
            return null
        }
        val query = listOf(
            "id" to id,
            "response" to sha256Hex(randomData + nonce),
            "nonce" to nonce,
            "redir" to targetUrl,
            "elapsedTime" to "1500",
        ).joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, "UTF-8")}"
        }
        val passUrl = "$origin/.within.website/x/cmd/anubis/api/pass-challenge?$query"
        val pass = safeGet(
            step = "anubis_pass",
            url = passUrl,
            referer = targetUrl,
            cookies = first.cookies,
            allowRedirects = false,
        ) ?: return null

        val changedCookieKeys = pass.cookies.filter { (k, v) -> first.cookies[k] != v }.keys
        val cookies = first.cookies + pass.cookies
        Log.d(
            TAG,
            "EMBED69 step=anubis_pass | http=${pass.code} url=$targetUrl " +
                "firstCookies=${first.cookies.keys} passCookies=${pass.cookies.keys} changedCookies=$changedCookieKeys"
        )
        if (isCfChallenge(pass.cfMitigated)) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_pass CF_CHALLENGE | http=${pass.code} url=$targetUrl " +
                    "cfMitigated=${pass.cfMitigated}"
            )
            return null
        }
        val passStatusOk = pass.code in 200..299 || pass.code in ANUBIS_PASS_REDIRECT_CODES
        if (!passStatusOk) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_pass HTTP_FAIL | http=${pass.code} url=$targetUrl " +
                    "body=${pass.text.take(200)}"
            )
            return null
        }
        if (pass.code in 200..299) {
            detectBlockReason(pass.text, pass.cfMitigated)?.let { reason ->
                Log.w(
                    TAG,
                    "EMBED69 step=anubis_pass BLOCKED_BODY | http=${pass.code} url=$targetUrl reason=$reason"
                )
                return null
            }
        }
        if (pass.cookies.isEmpty() || changedCookieKeys.isEmpty()) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_pass NO_CHANGED_COOKIES | http=${pass.code} url=$targetUrl " +
                    "firstCookies=${first.cookies.keys} passCookies=${pass.cookies.keys} body=${pass.text.take(200)}"
            )
        }
        if (cookies.isEmpty()) {
            Log.w(TAG, "EMBED69 step=anubis_cookies EMPTY | http=${pass.code} url=$targetUrl")
            return null
        }

        val second = safeGet(
            step = "anubis_retry",
            url = targetUrl,
            referer = referer,
            cookies = cookies,
        ) ?: return null
        val secondHtml = second.text

        if (isCfChallenge(second.cfMitigated)) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_retry CF_CHALLENGE | http=${second.code} passHttp=${pass.code} " +
                    "url=$targetUrl cfMitigated=${second.cfMitigated}"
            )
            return null
        }
        if (second.code !in 200..299) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_retry HTTP_FAIL | http=${second.code} passHttp=${pass.code} " +
                    "url=$targetUrl body=${secondHtml.take(200)}"
            )
            return null
        }
        if (ANUBIS_CHALLENGE.containsMatchIn(secondHtml)) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_retry STILL_CHALLENGED | http=${second.code} passHttp=${pass.code} " +
                    "url=$targetUrl len=${secondHtml.length} cookies=${cookies.keys}"
            )
            return null
        }
        detectBlockReason(secondHtml, second.cfMitigated)?.let { reason ->
            Log.w(
                TAG,
                "EMBED69 step=anubis_retry BLOCKED_PAGE | http=${second.code} passHttp=${pass.code} " +
                    "url=$targetUrl reason=$reason"
            )
            return null
        }
        if (secondHtml.isBlank()) {
            Log.w(
                TAG,
                "EMBED69 step=anubis_retry EMPTY_BODY | http=${second.code} passHttp=${pass.code} " +
                    "url=$targetUrl"
            )
            return null
        }

        Log.d(
            TAG,
            "EMBED69 step=anubis_retry OK | http=${second.code} passHttp=${pass.code} " +
                "url=$targetUrl len=${secondHtml.length}"
        )
        return HtmlFetchResult(secondHtml, second.code)
    }

    private data class PowMatch(val nonce: Long, val hash: ByteArray)

    private fun hasLeadingZeroHex(hash: ByteArray, difficulty: Int): Boolean {
        val fullBytes = difficulty ushr 1
        for (i in 0 until fullBytes) {
            if (hash[i].toInt() != 0) return false
        }
        return if ((difficulty and 1) == 1) {
            (hash[fullBytes].toInt() and 0xF0) == 0
        } else {
            true
        }
    }

    private fun writeAsciiNonce(nonce: Long, buf: ByteArray): Int {
        if (nonce == 0L) {
            buf[buf.lastIndex] = '0'.code.toByte()
            return buf.lastIndex
        }
        var n = nonce
        var pos = buf.size
        while (n > 0L) {
            buf[--pos] = ('0'.code + (n % 10L).toInt()).toByte()
            n /= 10L
        }
        return pos
    }

    private fun findPowMatch(
        challenge: String,
        difficulty: Int,
        minDifficulty: Int = 1,
        maxDifficulty: Int = 5,
        maxNonce: Long = MAX_ANUBIS_NONCE,
        timeoutMs: Long = Embed69Concurrency.POW_TIMEOUT_MS,
        batchSize: Int = 16_384,
        logTag: String = "POW",
        checkCancelled: (() -> Unit)? = null,
    ): PowMatch? {
        if (difficulty !in minDifficulty..maxDifficulty) {
            Log.e(
                TAG,
                "$logTag dificultad no soportada: $difficulty (permitido $minDifficulty..$maxDifficulty)"
            )
            return null
        }
        if (maxNonce <= 0L || batchSize <= 0) {
            Log.w(TAG, "$logTag parámetros inválidos: max=$maxNonce batch=$batchSize")
            return null
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val challengeBytes = challenge.toByteArray(Charsets.UTF_8)
        val nonceBuf = ByteArray(20)
        val hash = ByteArray(32)
        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
        val thread = Thread.currentThread()

        var nonce = 0L
        while (nonce < maxNonce) {
            checkCancelled?.invoke()
            if (thread.isInterrupted || System.nanoTime() - deadlineNs >= 0L) {
                val reason = if (thread.isInterrupted) "interrupción" else "timeout"
                Log.w(TAG, "$logTag abortado en nonce=$nonce ($reason, diff=$difficulty)")
                return null
            }
            val end = minOf(maxNonce, nonce + batchSize.toLong())
            while (nonce < end) {
                val pos = writeAsciiNonce(nonce, nonceBuf)
                digest.reset()
                digest.update(challengeBytes)
                digest.update(nonceBuf, pos, nonceBuf.size - pos)
                digest.digest(hash, 0, hash.size)
                if (hasLeadingZeroHex(hash, difficulty)) {
                    return PowMatch(nonce, hash.copyOf())
                }
                nonce++
            }
        }

        Log.w(TAG, "$logTag sin solución hasta nonce=$maxNonce (diff=$difficulty)")
        return null
    }

    private suspend fun findPowMatchAsync(
        challenge: String,
        difficulty: Int,
        minDifficulty: Int = 1,
        maxDifficulty: Int = 5,
        maxNonce: Long = MAX_ANUBIS_NONCE,
        timeoutMs: Long = Embed69Concurrency.POW_TIMEOUT_MS,
        batchSize: Int = 16_384,
        logTag: String = "POW",
    ): PowMatch? = Embed69Concurrency.withCpuPermit {
        withContext(Dispatchers.Default) {
            val ctx = this.coroutineContext
            findPowMatch(
                challenge = challenge,
                difficulty = difficulty,
                minDifficulty = minDifficulty,
                maxDifficulty = maxDifficulty,
                maxNonce = maxNonce,
                timeoutMs = timeoutMs,
                batchSize = batchSize,
                logTag = logTag,
                checkCancelled = { ctx.ensureActive() },
            )
        }
    }

    private suspend fun solveAnubisNonce(randomData: String, difficulty: Int): String? {
        val match = findPowMatchAsync(
            challenge = randomData,
            difficulty = difficulty,
            minDifficulty = 1,
            maxDifficulty = 5,
            maxNonce = MAX_ANUBIS_NONCE,
            logTag = "ANUBIS",
        ) ?: return null
        return match.nonce.toString()
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private val DATA_LINK = Regex("""dataLink\s*=\s*(\[.*?])\s*;""", RegexOption.DOT_MATCHES_ALL)
    private fun scriptString(script: String, name: String): String? =
        Regex("""(?:const|let|var)\s+$name\s*=\s*['"]([^'"]*)['"]""")
            .find(script)?.groupValues?.get(1)

    private fun scriptInt(script: String, name: String): Int? =
        Regex("""(?:const|let|var)\s+$name\s*=\s*(\d+)""")
            .find(script)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Two key schemes are in the wild:
     *  - current: `key = sha256(LINK_CHALLENGE + LINK_SALT)`
     *  - legacy: proof-of-work, find the first nonce whose `sha256(POW_CHALLENGE + nonce)`
     *    starts with `POW_DIFFICULTY` zeroes, then `key = sha256(POW_CHALLENGE + nonce + POW_SALT)`.
     */
    private suspend fun deriveKeyFromScript(script: String): ByteArray? {
        val challenge = scriptString(script, "LINK_CHALLENGE")
        val salt = scriptString(script, "LINK_SALT")
        if (challenge != null && salt != null) return sha256Bytes(challenge + salt)
        val powChallenge = scriptString(script, "POW_CHALLENGE") ?: return null
        val powSalt = scriptString(script, "POW_SALT") ?: return null
        val difficulty = scriptInt(script, "POW_DIFFICULTY") ?: return null
        return deriveAesKeyAsync(powChallenge, difficulty, powSalt)
    }

    private suspend fun deriveAesKeyAsync(
        challenge: String,
        difficulty: Int,
        salt: String,
    ): ByteArray? {
        val match = findPowMatchAsync(
            challenge = challenge,
            difficulty = difficulty,
            minDifficulty = 0,
            maxDifficulty = 5,
            maxNonce = MAX_ANUBIS_NONCE,
            logTag = "POW-LEGACY",
        ) ?: return null
        return sha256Bytes(challenge + match.nonce + salt)
    }

    private fun describeMissingKey(script: String): String {
        val hasLinkChallenge = scriptString(script, "LINK_CHALLENGE") != null
        val hasLinkSalt = scriptString(script, "LINK_SALT") != null
        val hasPowChallenge = scriptString(script, "POW_CHALLENGE") != null
        val hasPowSalt = scriptString(script, "POW_SALT") != null
        val hasPowDiff = scriptInt(script, "POW_DIFFICULTY") != null
        return "LINK_CHALLENGE=$hasLinkChallenge LINK_SALT=$hasLinkSalt " +
            "POW_CHALLENGE=$hasPowChallenge POW_SALT=$hasPowSalt POW_DIFFICULTY=$hasPowDiff"
    }

    private fun sha256Bytes(input: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))

    private suspend fun loadServer(
        lang: String?,
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val skipFallback = if (url.startsWith("https://voe.sx/")) {
            Embed69Concurrency.withExtractorPermit {
                val result = withTimeoutOrNull(Embed69Concurrency.EXTRACTOR_TIMEOUT_MS) {
                    loadVoe(lang, url, callback)
                }
                if (result == null) {
                    Log.w(
                        TAG,
                        "EMBED69 voe step=timeout | timeoutMs=${Embed69Concurrency.EXTRACTOR_TIMEOUT_MS} url=$url"
                    )
                    true
                } else {
                    result
                }
            }
        } else {
            false
        }
        if (!skipFallback) {
            loadSourceNameExtractor(lang, url, referer, subtitleCallback, callback)
        }
    }

    private fun validateVoeResponse(
        step: String,
        requestUrl: String,
        finalUrl: String,
        code: Int,
        cfMitigated: String?,
        retryAfter: String?,
        contentType: String?,
        body: String,
        extra: String = "",
    ): Boolean {
        val extraPart = if (extra.isNotBlank()) " $extra" else ""
        val finalPart = if (finalUrl.isNotBlank() && finalUrl != requestUrl) " finalUrl=$finalUrl" else ""
        val retryPart = if (!retryAfter.isNullOrBlank()) " retryAfter=$retryAfter" else ""
        val typePart = if (!contentType.isNullOrBlank()) " contentType=$contentType" else ""

        if (isCfChallenge(cfMitigated)) {
            Log.w(
                TAG,
                "EMBED69 voe step=$step CF_CHALLENGE | http=$code url=$requestUrl$finalPart" +
                    "$extraPart cfMitigated=$cfMitigated$retryPart"
            )
            return false
        }
        if (code !in 200..299) {
            Log.w(
                TAG,
                "EMBED69 voe step=$step HTTP_FAIL | http=$code url=$requestUrl$finalPart" +
                    "$extraPart$retryPart$typePart body=${body.take(200)}"
            )
            return false
        }
        if (body.isBlank()) {
            Log.w(
                TAG,
                "EMBED69 voe step=$step EMPTY_BODY | http=$code url=$requestUrl$finalPart" +
                    "$extraPart$typePart"
            )
            return false
        }
        detectBlockReason(body, cfMitigated)?.let { reason ->
            Log.w(
                TAG,
                "EMBED69 voe step=$step BLOCKED_PAGE | http=$code url=$requestUrl$finalPart" +
                    "$extraPart reason=$reason$typePart"
            )
            return false
        }
        return true
    }

    private suspend fun loadVoe(
        lang: String?,
        url: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var target = url
        var lastRequestUrl = url
        var currentStep = "initial"
        var lastHttpCode = -1
        try {
            // 1) Página inicial
            var response = app.get(url)
            lastHttpCode = response.code
            var responseText = response.text
            if (!validateVoeResponse(
                    step = currentStep,
                    requestUrl = url,
                    finalUrl = response.url,
                    code = response.code,
                    cfMitigated = response.headers["cf-mitigated"],
                    retryAfter = response.headers["retry-after"],
                    contentType = response.headers["content-type"],
                    body = responseText,
                )
            ) {
                return false
            }

            // 2) Redirección JS (si existe)
            val redirect = VOE_REDIRECT.find(responseText)?.groupValues?.get(1)
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            if (redirect != null) {
                Log.d(TAG, "EMBED69 voe step=redirect | http=${response.code} from=$url to=$redirect")
                currentStep = "redirect"
                target = redirect
                lastRequestUrl = target
                lastHttpCode = -1
                response = app.get(target)
                lastHttpCode = response.code
                responseText = response.text
                if (!validateVoeResponse(
                        step = currentStep,
                        requestUrl = target,
                        finalUrl = response.url,
                        code = response.code,
                        cfMitigated = response.headers["cf-mitigated"],
                        retryAfter = response.headers["retry-after"],
                        contentType = response.headers["content-type"],
                        body = responseText,
                        extra = "from=$url",
                    )
                ) {
                    return false
                }
            }
            target = response.url.takeIf { it.isNotBlank() } ?: target
            var cookies = response.cookies

            // 3) Reto ALTCHA (si la página renderiza el widget)
            val pageDoc = response.document
            val altchaWidget = if (responseText.contains("altcha-widget")) {
                pageDoc.selectFirst("altcha-widget")
            } else {
                null
            }
            var finalDoc = pageDoc

            if (altchaWidget != null) {
                val token = pageDoc.selectFirst("input[name=_token]")?.attr("value")
                val challengeUrl = altchaWidget.attr("challenge")
                if (token.isNullOrBlank() || challengeUrl.isNullOrBlank()) {
                    Log.w(
                        TAG,
                        "EMBED69 voe step=altcha_form FAIL | http=${response.code} url=$target " +
                            "hasToken=${!token.isNullOrBlank()} hasChallengeUrl=${!challengeUrl.isNullOrBlank()}"
                    )
                    return false
                }

                currentStep = "altcha_challenge"
                lastRequestUrl = challengeUrl
                lastHttpCode = -1
                val challengeResponse = app.get(challengeUrl, referer = target, cookies = cookies)
                lastHttpCode = challengeResponse.code
                val challengeText = challengeResponse.text
                val challengeContentType = challengeResponse.headers["content-type"]
                if (!validateVoeResponse(
                        step = currentStep,
                        requestUrl = challengeUrl,
                        finalUrl = challengeResponse.url,
                        code = challengeResponse.code,
                        cfMitigated = challengeResponse.headers["cf-mitigated"],
                        retryAfter = challengeResponse.headers["retry-after"],
                        contentType = challengeContentType,
                        body = challengeText,
                        extra = "pageUrl=$target",
                    )
                ) {
                    return false
                }
                cookies = cookies + challengeResponse.cookies

                val solution = solveAltchaAsync(challengeText)
                if (solution == null) {
                    Log.w(
                        TAG,
                        "EMBED69 voe step=altcha_solve FAIL | http=${challengeResponse.code} url=$target " +
                            "challengeUrl=$challengeUrl contentType=${challengeContentType.orEmpty()} " +
                            "body=${challengeText.take(200)}"
                    )
                    return false
                }
                val parameters = ALTCHA_PARAMETERS.find(challengeText)?.groupValues?.get(1)
                if (parameters == null) {
                    Log.w(
                        TAG,
                        "EMBED69 voe step=altcha_params FAIL | http=${challengeResponse.code} url=$target " +
                            "challengeUrl=$challengeUrl"
                    )
                    return false
                }
                val signature = ALTCHA_SIGNATURE.find(challengeText)?.groupValues?.get(1)
                if (signature == null) {
                    Log.w(
                        TAG,
                        "EMBED69 voe step=altcha_signature FAIL | http=${challengeResponse.code} url=$target " +
                            "challengeUrl=$challengeUrl"
                    )
                    return false
                }

                val payload = "{\"challenge\":{\"parameters\":$parameters,\"signature\":\"$signature\"}," +
                    "\"solution\":{\"counter\":${solution.first},\"derivedKey\":\"${solution.second}\",\"time\":1}}"
                val encodedPayload = URLEncoder.encode(
                    Base64.encodeToString(payload.toByteArray(Charsets.UTF_8), Base64.NO_WRAP),
                    "UTF-8"
                )
                val origin = extractOrigin(target)

                // 4) Envío POST del reto ALTCHA
                currentStep = "altcha_post"
                lastRequestUrl = target
                lastHttpCode = -1
                response = app.post(
                    target,
                    headers = if (origin != null) mapOf("Origin" to origin) else emptyMap(),
                    referer = target,
                    cookies = cookies,
                    data = mapOf("_token" to token, "access" to "0", "altcha" to encodedPayload)
                )
                lastHttpCode = response.code
                responseText = response.text
                if (!validateVoeResponse(
                        step = currentStep,
                        requestUrl = target,
                        finalUrl = response.url,
                        code = response.code,
                        cfMitigated = response.headers["cf-mitigated"],
                        retryAfter = response.headers["retry-after"],
                        contentType = response.headers["content-type"],
                        body = responseText,
                    )
                ) {
                    return false
                }
                target = response.url.takeIf { it.isNotBlank() } ?: target
                finalDoc = response.document
                val stillAltcha = responseText.contains("altcha-widget") &&
                    finalDoc.selectFirst("altcha-widget") != null
                Log.d(
                    TAG,
                    "EMBED69 voe step=altcha_post | http=${response.code} url=$target stillAltcha=$stillAltcha"
                )
                if (stillAltcha) {
                    Log.w(
                        TAG,
                        "EMBED69 voe step=altcha_post STILL_ALTCHA | http=${response.code} url=$target"
                    )
                    return false
                }
            }

            currentStep = "parse_config"
            lastRequestUrl = target
            val jsonScripts = finalDoc.select("script[type=application/json]")
            var configText: String? = null
            for (element in jsonScripts) {
                val first = AppUtils.tryParseJson<List<String>>(element.html())?.firstOrNull()
                if (first != null) {
                    configText = first
                    break
                }
            }
            if (configText == null) {
                Log.w(
                    TAG,
                    "EMBED69 voe step=config_script FAIL | http=${response.code} url=$target scripts=${jsonScripts.size}"
                )
                return false
            }
            val config = decodeVoeConfig(configText)
            if (config == null) {
                Log.w(
                    TAG,
                    "EMBED69 voe step=decode_config FAIL | http=${response.code} url=$target encodedLen=${configText.length}"
                )
                return false
            }
            val hls = VOE_SOURCE.find(config)?.groupValues?.get(1)?.replace("\\/", "/")
            val direct = VOE_DIRECT.find(config)?.groupValues?.get(1)?.replace("\\/", "/")
            val stream = hls ?: direct
            if (stream == null) {
                Log.w(
                    TAG,
                    "EMBED69 voe step=extract_stream FAIL | http=${response.code} url=$target configLen=${config.length}"
                )
                return false
            }
            val name = standardSourceName(lang, "Voe")
            callback(
                newExtractorLink("Voe", name, stream) {
                    this.type = if (hls != null) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    this.referer = target
                }
            )
            Log.d(
                TAG,
                "EMBED69 voe step=ok | http=${response.code} url=$target " +
                    "type=${if (hls != null) "M3U8" else "VIDEO"}"
            )
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(
                TAG,
                "EMBED69 voe step=$currentStep exception | http=$lastHttpCode url=$lastRequestUrl " +
                    "err=${e.javaClass.simpleName}: ${e.message}",
                e
            )
            return false
        }
    }

    private suspend fun solveAltchaAsync(challengeText: String): Pair<Long, String>? =
        Embed69Concurrency.withCpuPermit {
            withContext(Dispatchers.Default) {
                val ctx = this.coroutineContext
                solveAltcha(
                    challengeText = challengeText,
                    timeoutMs = ALTCHA_TIMEOUT_MS,
                    checkCancelled = { ctx.ensureActive() },
                )
            }
        }

    private fun solveAltcha(
        challengeText: String,
        timeoutMs: Long = ALTCHA_TIMEOUT_MS,
        checkCancelled: (() -> Unit)? = null,
    ): Pair<Long, String>? {
        val startNs = System.nanoTime()
        val deadlineNs = startNs + timeoutMs * 1_000_000L
        val thread = Thread.currentThread()
        return try {
            val nonceHex = ALTCHA_NONCE.find(challengeText)?.groupValues?.get(1) ?: return null
            val saltHex = ALTCHA_SALT.find(challengeText)?.groupValues?.get(1) ?: return null
            val prefix = ALTCHA_KEY_PREFIX.find(challengeText)?.groupValues?.get(1)?.lowercase()
                ?: return null
            val costRaw = ALTCHA_COST.find(challengeText)?.groupValues?.get(1) ?: return null
            val cost = costRaw.toIntOrNull()
            if (cost == null || cost !in 1..MAX_ALTCHA_COST) {
                Log.w(
                    TAG,
                    "ALTCHA cost fuera de rango: $costRaw (permitido 1..$MAX_ALTCHA_COST)"
                )
                return null
            }

            val keyLengthMatch = ALTCHA_KEY_LENGTH.find(challengeText)
            val keyLength = if (keyLengthMatch == null) {
                32
            } else {
                keyLengthMatch.groupValues[1].toIntOrNull() ?: run {
                    Log.w(
                        TAG,
                        "ALTCHA keyLength inválido: ${keyLengthMatch.groupValues[1]}"
                    )
                    return null
                }
            }
            if (keyLength !in 1..MAX_ALTCHA_KEY_LENGTH) {
                Log.w(
                    TAG,
                    "ALTCHA keyLength fuera de rango: $keyLength (permitido 1..$MAX_ALTCHA_KEY_LENGTH)"
                )
                return null
            }

            if (prefix.isEmpty() || prefix.length > keyLength * 2) {
                Log.w(
                    TAG,
                    "ALTCHA keyPrefix inválido (len=${prefix.length}, keyLength=$keyLength)"
                )
                return null
            }
            val nonce = hexToBytes(nonceHex) ?: return null
            val salt = hexToBytes(saltHex) ?: return null

            val password = ByteArray(nonce.size + 4)
            System.arraycopy(nonce, 0, password, 0, nonce.size)
            var counter = 0
            while (counter < MAX_ALTCHA_ATTEMPTS) {
                checkCancelled?.invoke()
                if (thread.isInterrupted || System.nanoTime() - deadlineNs >= 0L) {
                    val reason = if (thread.isInterrupted) "interrupción" else "timeout"
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    Log.w(TAG, "ALTCHA abortado en counter=$counter ($reason, elapsedMs=$elapsedMs, cost=$cost)")
                    return null
                }
                password[nonce.size] = (counter ushr 24).toByte()
                password[nonce.size + 1] = (counter ushr 16).toByte()
                password[nonce.size + 2] = (counter ushr 8).toByte()
                password[nonce.size + 3] = counter.toByte()
                val derived = pbkdf2Sha256(
                    password = password,
                    salt = salt,
                    iterations = cost,
                    keyLength = keyLength,
                    deadlineNs = deadlineNs,
                    thread = thread,
                    checkCancelled = checkCancelled,
                )
                if (derived == null) {
                    val reason = if (thread.isInterrupted) "interrupción" else "timeout"
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    Log.w(
                        TAG,
                        "ALTCHA abortado dentro de PBKDF2 en counter=$counter ($reason, elapsedMs=$elapsedMs, cost=$cost)"
                    )
                    return null
                }
                val derivedHex = derived.joinToString("") { "%02x".format(it) }
                if (derivedHex.startsWith(prefix)) {
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    Log.d(TAG, "ALTCHA ok counter=$counter cost=$cost elapsedMs=$elapsedMs")
                    return counter.toLong() to derivedHex
                }
                counter++
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            Log.w(TAG, "ALTCHA sin solución hasta counter=$MAX_ALTCHA_ATTEMPTS (cost=$cost, elapsedMs=$elapsedMs)")
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "ALTCHA err: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    private fun pbkdf2Sha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int,
        deadlineNs: Long? = null,
        thread: Thread = Thread.currentThread(),
        checkCancelled: (() -> Unit)? = null,
    ): ByteArray? {
        if (iterations !in 1..MAX_ALTCHA_COST || keyLength !in 1..MAX_ALTCHA_KEY_LENGTH) {
            Log.w(
                TAG,
                "PBKDF2 parámetros fuera de rango: iterations=$iterations keyLength=$keyLength " +
                    "(permitido iter=1..$MAX_ALTCHA_COST, keyLength=1..$MAX_ALTCHA_KEY_LENGTH)"
            )
            return null
        }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLength = 32
        val output = ByteArray(keyLength)
        val mixed = ByteArray(hashLength)
        val blockIndex = ByteArray(4)
        var current = ByteArray(hashLength)
        var next = ByteArray(hashLength)
        var offset = 0
        var block = 1
        while (offset < keyLength) {
            checkCancelled?.invoke()
            if (thread.isInterrupted || (deadlineNs != null && System.nanoTime() - deadlineNs >= 0L)) {
                return null
            }
            blockIndex[0] = (block ushr 24).toByte()
            blockIndex[1] = (block ushr 16).toByte()
            blockIndex[2] = (block ushr 8).toByte()
            blockIndex[3] = block.toByte()
            mac.reset()
            mac.update(salt)
            mac.update(blockIndex)
            mac.doFinal(current, 0)
            System.arraycopy(current, 0, mixed, 0, hashLength)
            for (i in 1 until iterations) {
                if ((i and 0xFFF) == 0) {
                    checkCancelled?.invoke()
                    if (thread.isInterrupted || (deadlineNs != null && System.nanoTime() - deadlineNs >= 0L)) {
                        return null
                    }
                }
                mac.update(current)
                mac.doFinal(next, 0)
                for (j in 0 until hashLength) mixed[j] = (mixed[j].toInt() xor next[j].toInt()).toByte()
                val swap = current
                current = next
                next = swap
            }
            val length = minOf(hashLength, keyLength - offset)
            System.arraycopy(mixed, 0, output, offset, length)
            offset += length
            block++
        }
        return output
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        return try {
            ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        } catch (e: Exception) {
            null
        }
    }

    private fun decodeBase64(value: String): ByteArray? {
        val cleaned = value
            .filter { !it.isWhitespace() }
            .replace('-', '+')
            .replace('_', '/')
        val unpadded = cleaned.trimEnd('=')
        if (
            unpadded.isEmpty() ||
            unpadded.contains('=') ||
            cleaned.length - unpadded.length > 2
        ) {
            return null
        }
        val padded = when (unpadded.length % 4) {
            0 -> unpadded
            2 -> "$unpadded=="
            3 -> "$unpadded="
            else -> return null
        }
        return try {
            Base64.decode(padded, Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
    }

    private fun rot13(value: String): String {
        val builder = StringBuilder(value.length)
        for (char in value) {
            builder.append(
                when (char) {
                    in 'A'..'Z' -> ('A'.code + (char.code - 'A'.code + 13) % 26).toChar()
                    in 'a'..'z' -> ('a'.code + (char.code - 'a'.code + 13) % 26).toChar()
                    else -> char
                }
            )
        }
        return builder.toString()
    }

    fun decodeVoeConfig(encoded: String): String? {
        return try {
            var value = rot13(encoded)
            for (delimiter in VOE_DELIMITERS) value = value.replace(delimiter, "_")
            value = value.replace("_", "")
            val shifted = decodeBase64(value) ?: return null
            val builder = StringBuilder(shifted.size)
            for (byte in shifted) {
                builder.append(((byte.toInt() and 0xFF) - 3 and 0xFFFF).toChar())
            }
            val reversed = builder.reverse().toString()
            val config = decodeBase64(reversed) ?: return null
            String(config, Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    private val VOE_DELIMITERS = listOf("@\$", "^^", "~@", "%?", "*~", "!!", "#&")

    fun deriveAesKey(challenge: String, difficulty: Int, salt: String): ByteArray? {
        val match = findPowMatch(
            challenge = challenge,
            difficulty = difficulty,
            minDifficulty = 0,
            maxDifficulty = 5,
            maxNonce = MAX_ANUBIS_NONCE,
            logTag = "POW-LEGACY",
        ) ?: return null
        return sha256Bytes(challenge + match.nonce + salt)
    }
    fun decryptAES(encryptedBase64: String, aesKey: ByteArray): String? {
        return try {
            // Links are JSON-escaped in the page (`\/`), so keep only base64/base64url characters.
            val cleaned = encryptedBase64.filter {
                it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' || it == '-' || it == '_'
            }
            val raw = decodeBase64(cleaned)
            if (raw == null) {
                Log.w(TAG, "EMBED69 decryptAES: Base64 inválido (len=${cleaned.length})")
                return null
            }
            if (raw.size <= 16) {
                Log.w(TAG, "EMBED69 decryptAES: payload demasiado corto (bytes=${raw.size})")
                return null
            }
            val iv = raw.copyOfRange(0, 16)
            val ciphertext = raw.copyOfRange(16, raw.size)
            val keyBytes = aesKey.copyOfRange(0, 32)
            val secretKey = SecretKeySpec(keyBytes, "AES")
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(iv))
            val decrypted = cipher.doFinal(ciphertext)
            String(decrypted, Charsets.UTF_8).replace("`", "").trim()
        } catch (e: Exception) {
            Log.w(TAG, "EMBED69 decryptAES err: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }
}

data class Server(
    @JsonProperty("servername") val servername: String? = null,
    @JsonProperty("link") val link: String? = null,
    @JsonProperty("type") val type: String? = null,
)

data class ServersByLang(
    @JsonProperty("file_id") val fileId: String? = null,
    @JsonProperty("video_language") val videoLanguage: String? = null,
    @JsonProperty("sortedEmbeds") val sortedEmbeds: List<Server> = emptyList<Server>(),
    @JsonProperty("downloadEmbeds") val downloadEmbeds: List<Server> = emptyList<Server>(),
)

/** Minimal shape of the JSON embedded by the Anubis bot wall on embed69.org. */
data class AnubisPage(
    @JsonProperty("rules") val rules: AnubisRules? = null,
    @JsonProperty("challenge") val challenge: AnubisChallenge? = null,
)

data class AnubisRules(
    @JsonProperty("algorithm") val algorithm: String? = null,
    @JsonProperty("difficulty") val difficulty: Int? = null,
)

data class AnubisChallenge(
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("randomData") val randomData: String? = null,
)

data class LinksRequest(
    val links: List<String>,
)

data class Loadlinks(
    val success: Boolean,
    val links: List<Link>,
)

data class Link(
    val index: Long,
    val link: String,
)

/**
 * Extension name this module's link labels must end with (AGENTS.md "Source-name standard").
 * Keep in sync with the provider's `override var name`.
 */
const val EXTENSION_NAME = "EntrePeliculasySeries"

/**
 * Standard visible label for a stream: "<Idioma> - <Servidor> - <Extensión>",
 * e.g. "Latino - Voe - PelisplusHD".
 */
fun standardSourceName(lang: String?, server: String?): String =
    listOf(normalizeSourceLang(lang), normalizeSourceServer(server), EXTENSION_NAME)
        .joinToString(" - ")

/** Canonical language labels, most common first: Latino, Español, English. Blank/null -> provider default (Latino). */
fun normalizeSourceLang(lang: String?): String {
    val raw = lang?.trim().orEmpty()
    if (raw.isEmpty()) return "Latino"
    val flat = raw.lowercase()
    return when {
        flat == "mx" || flat.endsWith("-mx") || flat.contains("lat") || flat.contains("419") -> "Latino"
        flat == "en" || flat.startsWith("en-") || flat.contains("eng") || flat.contains("ingl") -> "English"
        flat == "es" || flat.startsWith("es-") || flat.contains("esp") ||
                flat.contains("spanish") || flat.contains("castellano") -> "Español"

        flat.contains("sub") -> "Subtitulado"
        else -> raw.replaceFirstChar { it.uppercaseChar() }
    }
}

/** Stream source/host display name: drops emoji/decorations, capitalizes all-lowercase ids, falls back to "Directo". */
fun normalizeSourceServer(server: String?): String {
    val cleaned = server?.replace(Regex("[^\\p{L}\\p{N} .&+_-]"), "")?.trim().orEmpty()
    if (cleaned.isEmpty()) return "Directo"
    val needsCapital = cleaned.all { it.isLowerCase() || !it.isLetter() }
    return if (needsCapital) cleaned.replaceFirstChar { it.uppercaseChar() } else cleaned
}

/**
 * Forwards an embedded url to the matching extractor and relabels the result with the
 * standard "<Idioma> - <Servidor> - <Extensión>" name while keeping `link.source` untouched.
 */
suspend fun loadSourceNameExtractor(
    lang: String?,
    url: String,
    referer: String? = null,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit,
) {
    // Collect the links the extractor resolves, then relabel and forward them from
    // this suspend context. Relabeling here (instead of inside loadExtractor's
    // non-suspend callback) keeps the recommended `newExtractorLink` API while still
    // firing the callback before loadLinks() returns — no fire-and-forget coroutine.
    val resolved = mutableListOf<ExtractorLink>()
    loadExtractor(fixHostsLinks(url), referer, subtitleCallback) { link ->
        resolved.add(link)
    }
    resolved.forEach { link ->
        val name = standardSourceName(lang, link.source)
        callback.invoke(
            newExtractorLink(link.source, name, link.url) {
                this.quality = link.quality
                this.type = link.type
                this.referer = link.referer
                this.headers = link.headers
                this.extractorData = link.extractorData
            }
        )
    }
}

fun fixHostsLinks(url: String): String {
    return url
        .replaceFirst("https://morencius.com", "https://vidhidepro.com")
        .replaceFirst("https://hglink.to", "https://hgplaycdn.com")
        .replaceFirst("https://swdyu.com", "https://streamwish.to")
        .replaceFirst("https://cybervynx.com", "https://streamwish.to")
        .replaceFirst("https://dumbalag.com", "https://streamwish.to")
        .replaceFirst("https://mivalyo.com", "https://vidhidepro.com")
        .replaceFirst("https://dinisglows.com", "https://vidhidepro.com")
        .replaceFirst("https://dhtpre.com", "https://vidhidepro.com")
        .replaceFirst("https://filemoon.link", "https://filemoon.sx")
        .replaceFirst("https://sblona.com", "https://watchsb.com")
        .replaceFirst("https://lulu.st", "https://lulustream.com")
        .replaceFirst("https://uqload.io", "https://uqload.com")
        .replaceFirst("https://do7go.com", "https://dood.la")
}
