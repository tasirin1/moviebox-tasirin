package com.rennv.moviebox

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import android.util.Base64
import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.toNewSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * MovieBooX (moviebox.ph) provider.
 *
 * Talks to the mobile BFF (wefeed-mobile-bff) which every request signs:
 *  - x-client-token : "<ms>,<md5(reversed ms)>"
 *  - x-tr-signature : "<ms>|2|<base64 hmac-md5(canonical)>"
 *  - x-client-info  : device fingerprint json
 * An anonymous bearer token comes back in the `x-user` response header and is
 * required by search / play-info / resource.
 */
class MovieBooXProvider : MainAPI() {

    companion object {
        private val WEB_HOSTS = listOf(
            "https://movie-box.co",
            "https://movieboxhd.net",
            "https://123moviesfree.club",
            "https://movieboxonline.net",
            "https://sflix.film",
            "https://h5-api.aoneroom.com",
            "https://netnaija.film",
            "https://themoviebox.org",
            "https://123movienow.cc",
            "https://themoviebox.xyz",
        )
        private val HOSTS = listOf(
            "https://apig.inmoviebox.com",
            "https://apii.inmoviebox.com",
            "https://api.inmoviebox.com",
            "https://api7.aoneroom.com",
            "https://api6.aoneroom.com",
            "https://api5.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api4.aoneroom.com",
            "https://api3.aoneroom.com",
        )

        // The signing key is base64 of another base64 string. One decode gives
        // 40 printable chars, the real HMAC key is the second decode (30 bytes).
        private const val KEY_DEFAULT_B64 = "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="
        private const val KEY_ALT_B64 = "WHFuMm5uTzQxL0w5Mm8xaXVYaFNMSFRiWHZZNFo1Wlo2Mm04bVNMQQ=="

        private const val MODEL = "Pixel 8"
        private const val UA =
            "com.community.oneroom/50020134 (Linux; U; Android 14; id_ID; $MODEL; " +
                "Build/UD1A.230803.041; Cronet/145.0.7582.0)"

        private val DEVICE_ID: String = (1..32)
            .map { "0123456789abcdef".random() }
            .joinToString("")

        private val CLIENT_INFO = JSONObject()
            .put("package_name", "com.community.oneroom")
            .put("version_name", "4.0.04.1112.03")
            .put("version_code", 50020134)
            .put("os", "android")
            .put("os_version", "14")
            .put("device_id", DEVICE_ID)
            .put("install_store", "official")
            .put("gaid", "1b2212c1-dadf-43c3-a0c8-bd6ce48ae22d")
            .put("brand", "Google")
            .put("model", MODEL)
            .put("system_language", "id")
            .put("net", "NETWORK_WIFI")
            .put("region", "ID")
            .put("timezone", "Asia/Jakarta")
            .put("sp_code", "")
            .toString()

        @Volatile
        private var bearer: String? = null

        @Volatile
        var appContext: android.content.Context? = null

        val SECTIONS = listOf(
            "ranking:4809349160627587984" to "Trending",
            "ranking:5307082080063488480" to "Hollywood",
            "hororindo:Horror" to "Horor Indonesia",
            "ranking:8617025562613270856" to "Anime",
            "genre:Animation" to "Kartun",
            "genre:Action" to "Aksi",
            "genre:Comedy" to "Komedi",
            "genre:Romance" to "Romantis",
            "genre:Drama" to "Drama",
            "genre:Thriller" to "Thriller",
            "genre:Science Fiction" to "Sci-Fi",
            "genre:Fantasy" to "Fantasi",
            "genre:Crime" to "Kriminal",
            "genre:Mystery" to "Misteri",
            "genre:Adventure" to "Petualangan",
            "genre:Family" to "Keluarga",
            "genre:War" to "Perang",
            "genre:Western" to "Western",
            "genre:Documentary" to "Dokumenter",
            "genre:Horror" to "Horor",
        )

        val DEFAULT_HIDDEN = SECTIONS.drop(5).map { it.first }.toSet()
    }

    override var name = "MovieBox ID"
    override var mainUrl = HOSTS[0]
    override var lang = "id"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage: List<com.lagradost.cloudstream3.MainPageData>
        get() {
            val prefs = appContext?.getSharedPreferences("moviebox_tasirin", android.content.Context.MODE_PRIVATE)
            val order = prefs?.getString("section_order", null)?.split(",")?.filter { it.isNotBlank() } ?: emptyList()
            val hidden = if (prefs == null || prefs.getInt("section_schema", 0) < 2)
                ((prefs?.getStringSet("section_hidden", null) ?: emptySet()) + DEFAULT_HIDDEN)
            else prefs.getStringSet("section_hidden", null) ?: DEFAULT_HIDDEN
            val sorted = SECTIONS.sortedBy { (key, _) ->
                order.indexOf(key).let { if (it < 0) Int.MAX_VALUE else it }
            }.filter { it.first !in hidden }.ifEmpty { SECTIONS.take(1) }
            return mainPageOf(*sorted.toTypedArray())
        }

    // ---------------------------------------------------------------- signing

    private fun md5Hex(input: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(input).joinToString("") { "%02x".format(it) }

    private fun base64Bytes(value: String): ByteArray =
        Base64.decode(value, Base64.DEFAULT)

    private fun xClientToken(ts: Long): String =
        "$ts," + md5Hex(ts.toString().reversed().toByteArray())

    private fun canonicalUrl(url: String): String {
        val uri = Uri.parse(url)
        val path = uri.path ?: ""
        val names = uri.queryParameterNames
        if (names.isEmpty()) return path
        val query = names.sorted().joinToString("&") { key ->
            uri.getQueryParameters(key).joinToString("&") { value -> "$key=$value" }
        }
        return "$path?$query"
    }

    private fun canonicalString(
        method: String,
        accept: String,
        contentType: String,
        url: String,
        body: String?,
        ts: Long,
    ): String {
        val bytes = body?.toByteArray()
        val bodyHash = if (bytes != null) md5Hex(bytes.copyOfRange(0, minOf(bytes.size, 102400))) else ""
        val bodyLength = bytes?.size?.toString() ?: ""
        return listOf(
            method.uppercase(), accept, contentType, bodyLength,
            ts.toString(), bodyHash, canonicalUrl(url),
        ).joinToString("\n")
    }

    private fun xTrSignature(
        method: String,
        accept: String,
        contentType: String,
        url: String,
        body: String?,
        ts: Long,
        useAltKey: Boolean = false,
    ): String {
        val canonical = canonicalString(method, accept, contentType, url, body, ts)
        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(base64Bytes(String(base64Bytes(if (useAltKey) KEY_ALT_B64 else KEY_DEFAULT_B64))), "HmacMD5"))
        val sig = Base64.encodeToString(mac.doFinal(canonical.toByteArray()), Base64.NO_WRAP)
        return "$ts|2|$sig"
    }

    // ---------------------------------------------------------------- request

    private suspend fun request(
        pathWithQuery: String,
        method: String = "GET",
        body: String? = null,
        bootstrap: Boolean = false,
    ): JSONObject {
        val accept = "application/json"
        val contentType = if (body != null) "application/json; charset=utf-8" else "application/json"
        var lastError: String? = null

        // Stale HTTP/2 connections get reset by the server
        // ("stream was reset: NO_ERROR"); one retry pass with a
        // short pause clears it instead of failing the whole row.
        for (attempt in 0..1) {
        for (host in listOf(mainUrl) + HOSTS.filter { it != mainUrl }) {
            val url = host + pathWithQuery
            val ts = System.currentTimeMillis()
            val headers = mutableMapOf(
                "User-Agent" to UA,
                "Accept" to accept,
                "Content-Type" to contentType,
                "Connection" to "keep-alive",
                "x-client-token" to xClientToken(ts),
                "x-tr-signature" to xTrSignature(method, accept, contentType, url, body, ts),
                "x-client-info" to CLIENT_INFO,
                "x-client-status" to "0",
                "x-play-mode" to "2",
                "x-client-build" to "1790144723381916466.632cf3fe507b339bc757f117f85b4c4a",
            )
            if (!bootstrap) currentToken()?.let { headers["Authorization"] = "Bearer $it" }

            val response = try {
                if (method == "POST") {
                    app.post(url, headers = headers, requestBody = (body ?: "").toRequestBody(contentType.toMediaType()))
                } else {
                    app.get(url, headers = headers)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message
                continue
            }

            response.headers["x-user"]?.let { absorbToken(it) }

            if (response.code == 200) {
                val root = try {
                    JSONObject(response.body?.string() ?: "{}")
                } catch (_: Exception) {
                    lastError = "non-JSON from $host"
                    continue
                }
                val apiCode = root.optInt("code", 0)
                if (apiCode != 0 && root.optJSONObject("data") == null && !bootstrap) {
                    lastError = "api code $apiCode from $host"
                    continue
                }
                mainUrl = host
                root.optJSONObject("data")?.optString("token")
                    ?.takeIf { it.isNotBlank() }?.let { bearer = it }
                return root
            }
            lastError = "HTTP ${response.code}: ${(response.body?.string() ?: "").take(200)}"
            android.util.Log.w("MovieBox", "request $pathWithQuery -> $lastError")
            if (response.code !in listOf(403, 407, 429, 500, 502, 503, 504)) break
        }
        if (attempt == 0 && (lastError?.contains("HTTP 401") == true ||
                lastError?.contains("HTTP 403") == true)) {
            // Bearer token expired: drop it and re-bootstrap once.
            bearer = null
            delay(300)
            continue
        }
        if (attempt == 0 && (lastError?.contains("reset", true) == true ||
                lastError?.contains("closed", true) == true ||
                lastError?.contains("timeout", true) == true)) {
            delay(600)
            continue
        }
        break
        }
        throw Exception("MovieBooX request failed: $lastError")
    }

    private fun absorbToken(xUser: String) {
        try {
            JSONObject(xUser).optString("token").takeIf { it.isNotBlank() }?.let { bearer = it }
        } catch (_: Exception) {
        }
    }

    private suspend fun currentToken(): String? {
        bearer?.let { tok ->
            val exp = try {
                val payload = tok.split(".").getOrNull(1) ?: ""
                val json = String(android.util.Base64.decode(payload, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP))
                JSONObject(json).optLong("exp", 0)
            } catch (_: Exception) { 0 }
            if (exp == 0L || exp * 1000 > System.currentTimeMillis() + 60_000) return tok
            bearer = null
        }
        // Visitor login issues the token playback endpoints require;
        // tab-operating alone no longer does.
        try {
            request("/wefeed-mobile-bff/user-api/visitor-login", "POST", "{}", bootstrap = true)
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
        }
        if (bearer == null) {
            try {
                request("/wefeed-mobile-bff/tab-operating?page=1&tabId=0&version=", bootstrap = true)
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
            }
        }
        return bearer
    }

    private suspend fun dataOf(pathWithQuery: String, method: String = "GET", body: String? = null): JSONObject? {
        return try {
            request(pathWithQuery, method, body).optJSONObject("data")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    // Series streams live on the web H5 API, not on the signed mobile API.
    private suspend fun webPlay(sid: String, se: Int, ep: Int, detailPath: String): JSONObject? {
        if (detailPath.isBlank()) return null
        val q = "subjectId=$sid&se=$se&ep=$ep&detailPath=$detailPath" +
            "&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1"
        for (webHost in WEB_HOSTS) {
        val response = try {
            app.get("$webHost/wefeed-h5api-bff/subject/play?$q", headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/154.0.0.0 Mobile Safari/537.36",
                "Origin" to webHost,
                "Referer" to "$webHost/movies/$detailPath?id=$sid&type=/movie/detail&detailSe=&detailEp=&lang=id",
                "Accept" to "application/json",
                "x-client-info" to "{\"timezone\":\"Asia/Jakarta\"}",
                "x-request-lang" to "id",
                "x-vip-restrict" to "0",
                "x-no-high-risk-restrict" to "0",
                "x-source" to "",
            ))
        } catch (e: CancellationException) { throw e } catch (_: Exception) { continue }
        if (response.code != 200) continue
        val data = try { JSONObject(response.body?.string().orEmpty()).optJSONObject("data") }
        catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (data != null) return data
        }
        return null
    }

    // ------------------------------------------------------------------ parse

    private fun subjectsOf(node: JSONObject?): List<JSONObject> {
        node ?: return emptyList()
        val out = mutableListOf<JSONObject>()
        node.optJSONArray("subjectList")?.let { arr -> out += arr.objects() }
        node.optJSONArray("subjects")?.let { arr -> out += arr.objects() }
        node.optJSONArray("items")?.let { arr -> out += arr.objects() }
        node.optJSONArray("results")?.objects()?.forEach { r ->
            r.optJSONArray("subjects")?.let { arr -> out += arr.objects() }
        }
        return out
    }

    private fun JSONArray.objects(): List<JSONObject> =
        (0 until length()).mapNotNull { optJSONObject(it) }

    private val westernCountries = setOf(
        "united states", "usa", "united kingdom", "uk", "canada", "australia", "new zealand",
        "france", "germany", "spain", "italy", "ireland", "sweden", "norway", "denmark", "netherlands", "belgium", "austria", "switzerland", "poland", "portugal", "finland", "greece", "czech", "romania", "hungary", "iceland", "russia", "ukraine"
    )

    private fun JSONObject.allowedContent(strictWestern: Boolean = false): Boolean {
        val title = optString("title").ifBlank { optString("name") }.trim()
        if (title.isBlank()) return false
        val country = optString("countryName").trim().lowercase()
        val genre = optString("genre").lowercase()
        val hay = "$title $country $genre".lowercase()
        val nsfwJunk = listOf("porn","xxx","erotic","adult film","hentai")
        if (nsfwJunk.any { it in hay }) return false
        val indiaJunk = listOf("india","pakistan","bangladesh","nepal","sri lanka","bollywood","hindi","tamil","telugu","malayalam","kannada","punjabi","bhojpuri","marathi","gujarati")
        if (indiaJunk.any { Regex("\\b" + Regex.escape(it) + "\\b").containsMatchIn(hay) }) return false
        if (country.isBlank()) return !strictWestern
        if (strictWestern) return westernCountries.any { country == it || country.contains(it) }
        return true
    }

    private fun JSONObject.toSearchResponse(onlyType: TvType? = null, filterContent: Boolean = true, strictWestern: Boolean = false): SearchResponse? {
        val id = optString("subjectId").takeIf { it.isNotBlank() } ?: return null
        val rawTitle = optString("title").ifBlank { optString("name") }.trim().takeIf { it.isNotBlank() } ?: return null
        // Dub variant marker beside the original title, e.g. "Title [Indonesia]".
        // Language info may sit in dubs[] or other fields, not just
        // lanName; scan values (country/title excluded to avoid
        // marking Indonesian productions as dubs).
        fun hasIndo(node: Any?, depth: Int = 0): Boolean = if (depth > 12) false else when (node) {
            is JSONObject -> node.keys().asSequence().any { k ->
                k != "dubs" && k != "countryName" && k != "title" && k != "name" && k != "description" && k != "plot" && hasIndo(node.opt(k), depth + 1)
            }
            is JSONArray -> (0 until node.length()).any { hasIndo(node.opt(it), depth + 1) }
            is String -> Regex("\\bindo(nesia|nesian)?\\b").containsMatchIn(node.lowercase())
            else -> false
        }
        val title = if ((hasIndo(this) || "indonesia" in rawTitle.lowercase()) &&
            "[indonesia]" !in rawTitle.lowercase()) "$rawTitle [Indonesia]" else rawTitle
        if (filterContent && !allowedContent(strictWestern)) return null
        val type = if (optInt("subjectType", 1) in listOf(2, 7)) TvType.TvSeries else TvType.Movie
        if (onlyType != null && type != onlyType) return null
        val cover = optJSONObject("cover")?.optString("url")?.takeIf { it.startsWith("http") }
        return newMovieSearchResponse(title, "$id|0|0", type) {
            posterUrl = cover
            this.year = optString("releaseDate").take(4).toIntOrNull()
        }
    }

    // ------------------------------------------------------------------ API

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val (kind, value) = request.data.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val onlyType = when {
            kind == "list" && value.startsWith("1") -> TvType.Movie
            kind == "list" && value.startsWith("2") -> TvType.TvSeries
            else -> null
        }
        val strictWestern = kind == "ranking" && value == "5307082080063488480"
        val raw = when (kind) {
            "genre", "hororindo" -> {
                val body = JSONObject()
                    .put("page", page).put("perPage", 20)
                    .put("channelId", "1")
                    .put("classify", "All").put("country", if (kind == "hororindo") "Indonesia" else "All")
                    .put("year", "All").put("genre", value).put("sort", "Latest")
                    .toString()
                subjectsOf(dataOf("/wefeed-mobile-bff/subject-api/list", "POST", body))
            }
            "keyword" -> {
                // Backend caps perPage at 20 (HTTP 400 LIMIT_EXCEED);
                // fetch two pages so the franchise filter has a wide net.
                (0..1).flatMap { off ->
                    val body = JSONObject()
                        .put("page", page + off).put("perPage", 20).put("keyword", value)
                        .toString()
                    subjectsOf(dataOf("/wefeed-mobile-bff/subject-api/search/v2", "POST", body))
                }.distinctBy { it.optString("subjectId") }
            }
            "ranking" -> subjectsOf(
                dataOf("/wefeed-mobile-bff/tab/ranking-list?tabId=0&categoryType=$value&page=$page&perPage=20")
            )
            else -> {
                val channelId = value.substringAfter("|", "1").ifBlank { "1" }
                val body = JSONObject()
                    .put("page", page).put("perPage", 20)
                    .put("channelId", channelId)
                    .put("classify", "All").put("country", "All")
                    .put("year", "All").put("genre", "All").put("sort", "Latest")
                    .toString()
                subjectsOf(dataOf("/wefeed-mobile-bff/subject-api/list", "POST", body))
            }
        }
        val sorted = when {
            kind == "list" -> raw.sortedByDescending { it.optString("releaseDate") }
            kind == "keyword" -> {
                // Search backend mixes junk/adult titles in; franchise
                // titles first, the rest keep backend order.
                val words = when (value) {
                    "Marvel" -> listOf("marvel", "avengers", "spider-man", "iron man", "thor", "hulk", "captain america", "black panther", "doctor strange", "guardians of the galaxy", "ant-man", "deadpool", "wolverine", "x-men")
                    "DC" -> listOf("batman", "superman", "wonder woman", "aquaman", "the flash", "joker", "justice league", "shazam", "green lantern", "suicide squad", "dc showcase", "batgirl", "supergirl", "the batman", "aquaman and", "black adam", "blue beetle", "peacemaker", "constantine", "watchmen", "doom patrol", "titans", "arrow", "gotham", "krypton", "smallville", "legends of tomorrow", "stargirl", "swamp thing", "harley quinn", "birds of prey", "catwoman", "the penguin", "lanterns", "creature commandos")
                    "Disney" -> listOf("disney", "frozen", "moana", "encanto", "zootopia", "lion king", "aladdin", "mulan", "tangled", "beauty and the beast", "little mermaid", "cinderella", "snow white")
                    "Pixar" -> listOf("pixar", "toy story", "incredibles", "coco", "wall-e", "ratatouille", "finding nemo", "finding dory", "inside out", "monsters, inc", "monsters university", "cars", "brave", "soul", "luca", "elemental")
                    else -> listOf(value.lowercase())
                }
                // Only franchise titles: backend search mixes adult
                // junk into these rows, unsafe if a kid opens it.
                raw.filter { item ->
                    val t = item.optString("title").ifBlank { item.optString("name") }.lowercase()
                    words.any { it in t }
                }
            }
            else -> raw
        }
        val list = sorted.mapNotNull { it.toSearchResponse(null, filterContent = true, strictWestern = strictWestern) }

        if (list.isEmpty() && page == 1 && kind != "keyword") {
            val fb = subjectsOf(dataOf("/wefeed-mobile-bff/tab/ranking-list?tabId=0&categoryType=4809349160627587984&page=1&perPage=20"))
                .mapNotNull { it.toSearchResponse(null, filterContent = true, strictWestern = false) }
            return newHomePageResponse(listOf(HomePageList(request.name, fb)))
        }
        return newHomePageResponse(listOf(HomePageList(request.name, list)))
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val body = JSONObject()
            .put("page", page).put("perPage", 20).put("keyword", query)
            .toString()
        val list = subjectsOf(dataOf("/wefeed-mobile-bff/subject-api/search/v2", "POST", body))
            .mapNotNull { it.toSearchResponse(filterContent = true) }
        return list.toNewSearchResponseList()
    }

    override suspend fun load(url: String): LoadResponse {
        val raw = url.substringBefore("|")
        val id = Regex("""\d{10,}""").find(raw)?.value ?: raw
        val root = request("/wefeed-mobile-bff/subject-api/get?subjectId=$id")
        val data = root.optJSONObject("data") ?: root.optJSONObject("subject") ?: JSONObject()
        val titleRaw = data.optString("title").ifBlank { data.optString("name") }
        val sid0 = data.optString("subjectId").ifBlank { data.optString("id") }.ifBlank { id }
        val hasDetail = data.length() > 0 && (titleRaw.isNotBlank() || sid0.isNotBlank())

        val baseTitle = titleRaw.substringBefore("[").trim().ifBlank { "MovieBooX $id" }
        val title = "$baseTitle [$sid0]"
        val description = data.optString("description")
        val plot = listOf("subjectId: $sid0", description.takeIf { it.isNotBlank() }).filterNotNull().joinToString("\n\n")
        val releaseDate = data.optString("releaseDate")
        val year = releaseDate.take(4).toIntOrNull()
        val tags = data.optString("genre").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val poster = data.optJSONObject("cover")?.optString("url")
        val isSeries = data.optInt("subjectType", 1) in listOf(2, 7)
        val score = data.optString("imdbRatingValue").toDoubleOrNull()?.let { Score.from10(it.toString()) }
        val actors = data.optJSONArray("staffList")?.objects()
            ?.filter { it.optInt("staffType") == 1 }
            ?.mapNotNull { staff ->
                staff.optString("name").takeIf { it.isNotBlank() }?.let { n ->
                    ActorData(Actor(n, staff.optString("avatarUrl")), roleString = staff.optString("character"))
                }
            }?.distinctBy { it.actor.name } ?: emptyList()

        val recommendations = try {
            val kw = tags.firstOrNull() ?: baseTitle
            val body = JSONObject().put("page", 1).put("perPage", 20).put("keyword", kw).toString()
            subjectsOf(dataOf("/wefeed-mobile-bff/subject-api/search/v2", "POST", body))
                .mapNotNull { it.toSearchResponse(filterContent = true) }
                .filter { !it.url.startsWith("$id|") }.take(20)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        val logo = data.optJSONObject("logo")?.optString("url")?.takeIf { it.startsWith("http") }
            ?: data.optString("logoUrl").takeIf { it.startsWith("http") }

        if (!isSeries) {
            return newMovieLoadResponse(title, "$id|0|0", TvType.Movie, "$id|0|0") {
                this.recommendations = recommendations
                this.logoUrl = logo
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.actors = actors
                this.duration = parseDuration(data.optString("duration"))
            }
        }

        // One subject only (Indonesian dub if present) - listing every dub
        // duplicates each episode once per language variant.
        val indoDub = data.optJSONArray("dubs")?.objects()?.firstOrNull { dub ->
            Regex("(?i)\\bindo(nesia|nesian)?\\b").containsMatchIn(dub.toString())
        }?.optString("subjectId")?.takeIf { it.isNotBlank() }
        val subjectIds = listOf(indoDub ?: id)

        val episodes = mutableListOf<Episode>()
        val seen = mutableSetOf<String>()
        var seasonCount = 0
        for (sid in subjectIds) {
            val seasons = dataOf("/wefeed-mobile-bff/subject-api/season-info?subjectId=$sid")
                ?.optJSONArray("seasons")?.objects() ?: continue
            seasonCount = maxOf(seasonCount, seasons.size)
            for (season in seasons) {
                val se = season.optInt("se", 1)
                val maxEp = season.optInt("maxEp", 0).coerceIn(0, 2000)
                for (ep in 1..maxEp) {
                    val key = "$sid|$se|$ep"
                    if (!seen.add(key)) continue
                    episodes += newEpisode(key, {
                        this.season = se
                        this.episode = ep
                        this.name = "S$se E$ep"
                        this.posterUrl = poster
                        this.description = "subjectId=$sid se=$se ep=$ep\nweb: fmoviesunblocked.net/spa/videoPlayPage/movies/$id?se=$se&ep=$ep"
                    }, false)
                }
            }
        }
        if (episodes.isEmpty()) {
            val res = dataOf("/wefeed-mobile-bff/subject-api/resource/v2?subjectId=$id&se=1&ep=1")
            val list = res?.optJSONArray("list")?.objects() ?: emptyList()
            for (item in list) {
                val rawEp = item.optInt("episode", item.optInt("ep", 0))
                if (rawEp <= 0) continue
                val se = if (rawEp >= 10000) rawEp / 10000 else if (rawEp >= 100) rawEp / 100 else 1
                val ep = if (rawEp >= 10000) rawEp % 10000 else if (rawEp >= 100) rawEp % 100 else rawEp
                val key = "$id|$se|$ep"
                if (!seen.add(key)) continue
                episodes += newEpisode(key, { this.season = se; this.episode = ep; this.name = "S$se E$ep"; this.description = "subjectId=$id se=$se ep=$ep\nweb: fmoviesunblocked.net/spa/videoPlayPage/movies/$id?se=$se&ep=$ep" }, false)
            }
            if (episodes.isEmpty()) {
                episodes += newEpisode("$id|1|1", { this.season = 1; this.episode = 1; this.name = "Episode 1"; this.description = "subjectId=$id se=1 ep=1\nweb: fmoviesunblocked.net/spa/videoPlayPage/movies/$id?se=1&ep=1" }, false)
            }
        }

        return newTvSeriesLoadResponse(title, "$id|0|0", TvType.TvSeries, episodes) {
            this.recommendations = recommendations
            this.logoUrl = logo
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.score = score
            this.actors = actors
        }
    }

    private fun parseDuration(value: String): Int? {
        if (value.isBlank()) return null
        Regex("(\\d+)h").find(value)?.let { hours ->
            val minutes = Regex("(\\d+)m").find(value)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            return hours.groupValues[1].toInt() * 60 + minutes
        }
        return Regex("(\\d+)").find(value)?.groupValues?.get(1)?.toIntOrNull()
    }

    private fun isPlayableUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        val u = url.lowercase()
        // ponytail: drop known placeholder/ad clips; extend if log shows other markers
        return !u.contains("deprecation") && !u.contains("placeholder") && !u.contains("anti_piracy") && !u.contains("antipiracy") && !u.contains("/ad/") &&
            !u.contains("macdn.aoneroom.com/other/") // ponytail: site 23s bumper; extend when CDN path changes
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.split("|")
        val id = parts[0]
        val season = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val episode = parts.getOrNull(2)?.toIntOrNull() ?: 0
        var found = false
        val emitted = mutableSetOf<String>()
        fun emit(link: ExtractorLink) { if (emitted.add(link.url + "|" + link.quality + "|" + link.headers.toString() + "|" + link.name)) callback(link) }

        suspend fun collectFromPlayInfo(sid: String, se: Int, ep: Int, label: String = "") {
            val play = dataOf("/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=$sid&se=$se&ep=$ep") ?: return
            val streams = play.optJSONArray("streams")?.objects()
                ?: play.optJSONObject("data")?.optJSONArray("streams")?.objects() ?: emptyList()
            streams.forEach { stream ->
                val link = stream.optString("url").takeIf { isPlayableUrl(it) } ?: return@forEach
                val qualities = stream.optString("resolutions").split(",")
                    .mapNotNull { it.trim().toIntOrNull()?.takeIf { q -> q > 0 } }.ifEmpty { listOf(0) }
                qualities.forEach { quality -> emit(newSignedStream(link, quality, stream.optString("signCookie"), label)) }
                found = true
                val streamId = stream.optString("id")
                if (streamId.isNotBlank()) {
                    (dataOf("/wefeed-mobile-bff/subject-api/get-stream-captions?subjectId=$sid&streamId=$streamId")
                        ?.optJSONArray("extCaptions")?.objects()
                        ?: dataOf("/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=$sid&resourceId=$streamId")
                            ?.optJSONArray("extCaptions")?.objects()
                        ?: dataOf("/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=$sid&resourceId=$streamId&episode=$ep")
                            ?.optJSONArray("extCaptions")?.objects()
                        ?: emptyList()).forEach { captionCallback(it, subtitleCallback) }
                }
            }
        }

        // 1. Movies (and some series) expose ready-made files here.
        // detail=1 carries resourceDetectors; plain get may omit them.
        val detail = dataOf("/wefeed-mobile-bff/subject-api/get?subjectId=$id&detail=1")
            ?: dataOf("/wefeed-mobile-bff/subject-api/get?subjectId=$id")
        val dubLabels = mutableMapOf<String, String>()
        detail?.optJSONArray("dubs")?.objects()?.forEach { dub ->
            val dsid = dub.optString("subjectId").takeIf { it.isNotBlank() } ?: return@forEach
            val rawLabel = listOf("lanName", "language", "lang", "name").firstNotNullOfOrNull { dub.optString(it).takeIf { v -> v.isNotBlank() } } ?: ""
            dubLabels[dsid] = if (Regex("(?i)\\bindo(nesia|nesian)?\\b").containsMatchIn(rawLabel)) "0 $rawLabel" else rawLabel
        }
        val idLabel = dubLabels[id]?.takeIf { it.isNotBlank() } ?: detail?.optString("lanName")?.takeIf { it.isNotBlank() } ?: "Original Audio"
        val detailPath = detail?.optString("detailUrl").orEmpty().substringAfterLast("/")
        if (season > 0 && episode > 0 && detailPath.isNotBlank()) {
            webPlay(id, season, episode, detailPath)?.optJSONArray("streams")?.objects()?.forEach { stream ->
                val link = stream.optString("url").takeIf { isPlayableUrl(it) } ?: return@forEach
                stream.optString("resolutions").split(",")
                    .mapNotNull { it.trim().toIntOrNull()?.takeIf { q -> q > 0 } }
                    .ifEmpty { listOf(0) }
                    // series H5 CDN needs movie-box.co Referer; api6 mobile CDN rejects it
                    .forEach { q -> emit(newVideoLink(link, q, mapOf("Referer" to "https://movie-box.co/"), idLabel)) }
                found = true
            }
        }
        detail?.optJSONArray("resourceDetectors")?.objects()?.forEach { detector ->
            detector.optJSONArray("resolutionList")?.objects()?.forEach { res ->
                val resEpisode = res.optInt("episode", 0)
                val resSeason = res.optInt("se", 0)
                if (episode > 0 && resEpisode != 0 && resEpisode != episode) return@forEach
                if (episode > 0 && resSeason != 0 && resSeason != season) return@forEach
                val link = res.optString("resourceLink").takeIf { isPlayableUrl(it) }
                    ?: res.optString("url").takeIf { isPlayableUrl(it) } ?: return@forEach
                emit(newVideoLink(link, res.optInt("resolution", detector.optInt("resolution", 0)), label = idLabel))
                found = true
            }
            val direct = detector.optString("downloadUrl").takeIf { isPlayableUrl(it) }
            if (direct != null) {
                emit(newVideoLink(direct, 0, label = idLabel))
                found = true
            }
        }

        // 2. Per-episode resources.
        val resourceSids = linkedSetOf<String>()
        dubLabels.entries.firstOrNull { Regex("(?i)\\bindo(nesia|nesian)?\\b").containsMatchIn(it.value) }?.let { resourceSids += it.key }
        resourceSids += id
        resourceSids += dubLabels.keys
        for (sid in resourceSids) {
            val list = dataOf("/wefeed-mobile-bff/subject-api/resource/v2?subjectId=$sid&se=$season&ep=$episode")
                ?.optJSONArray("list")?.objects() ?: emptyList()
            val wanted = listOf(season * 10000 + episode, season * 100 + episode, episode)
            val chosen = list.filter { it.optInt("episode", 0) in wanted }.ifEmpty { if (season == 0 && episode == 0) list else emptyList() }
            chosen.forEach { item ->
                val link = item.optString("resourceLink").takeIf { isPlayableUrl(it) }
                    ?: item.optString("url").takeIf { isPlayableUrl(it) } ?: return@forEach
                emit(newVideoLink(link, item.optInt("resolution", 0), label = dubLabels[sid]?.takeIf { it.isNotBlank() } ?: idLabel))
                found = true
                item.optJSONArray("extCaptions")?.objects()?.forEach { captionCallback(it, subtitleCallback) }
            }
        }

        // 3. Signed streams (dubs/lang variants included).
        for (sid in resourceSids) {
            collectFromPlayInfo(sid, season, episode, dubLabels[sid]?.takeIf { it.isNotBlank() } ?: idLabel)
            if (episode > 0 && !found) collectFromPlayInfo(sid, 0, 0, dubLabels[sid]?.takeIf { it.isNotBlank() } ?: idLabel)
        }

        // 4. Fallbacks mirrored from MrXtron: sniff config + gslb host convert.
        if (!found) {
            val candidates = mutableListOf<String>()
            detail?.optJSONArray("resourceDetectors")?.objects()?.forEach { detector ->
                detector.optJSONArray("resolutionList")?.objects()?.forEach { res ->
                    res.optString("resourceLink").takeIf { it.startsWith("http") }?.let { candidates += it }
                }
            }
            for (link in candidates.distinct()) {
                val sniff = try {
                    dataOf("/wefeed-mobile-bff/sniff/config?linkUrl=" + java.net.URLEncoder.encode(link, "UTF-8"))
                } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                fun scan(node: Any?, depth: Int = 0) {
                    if (depth > 12) return
                    when (node) {
                        is JSONObject -> node.keys().asSequence().forEach { k ->
                            val v = node.opt(k)
                            if (v is String && isPlayableUrl(v) && (v.contains(".mp4") || v.contains(".m3u8") || v.contains(".mkv"))) {
                                found = true
                                candidates += v
                            } else scan(v, depth + 1)
                        }
                        is JSONArray -> (0 until node.length()).forEach { scan(node.opt(it), depth + 1) }
                    }
                }
                val before = candidates.size
                scan(sniff)
                candidates.drop(before).distinct().forEach { url ->
                    emit(newVideoLink(url, 0, label = idLabel))
                }
                if (found) break
            }
        }
        if (!found) android.util.Log.w("MovieBox", "loadLinks no links id=$id se=$season ep=$episode detail=${detail != null}")
        return found
    }

    private suspend fun captionCallback(caption: JSONObject, subtitleCallback: (SubtitleFile) -> Unit) {
        val url = caption.optString("url").takeIf { it.startsWith("http") } ?: return
        val lang = caption.optString("language")
            .ifBlank { caption.optString("lanName") }
            .ifBlank { caption.optString("lan") }
            .ifBlank { "Unknown" }
        subtitleCallback(newSubtitleFile(lang, url))
    }

    private suspend fun newVideoLink(url: String, quality: Int, headers: Map<String, String> = emptyMap(), label: String = "") = newExtractorLink(
        source = name,
        name = "$name${if (label.isNotBlank()) " [$label]" else ""} ${if (quality > 0) "${quality}p" else "auto"}",
        url = url,
        type = if (url.contains(".mpd")) ExtractorLinkType.DASH else if (url.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
    ) {
        // api6 CDN 429s with Referer; H5 series CDN requires movie-box.co Referer.
        this.quality = if (quality > 0) quality else Qualities.Unknown.value
        if (headers.isNotEmpty()) this.headers = headers
    }

    private suspend fun newSignedStream(url: String, quality: Int, signCookie: String, label: String = "") = newExtractorLink(
        source = name,
        name = "$name${if (label.isNotBlank()) " [$label]" else ""} stream ${if (quality > 0) "${quality}p" else ""}".trim(),
        url = url,
        type = if (url.contains(".mpd")) ExtractorLinkType.DASH
        else if (url.contains(".m3u8")) ExtractorLinkType.M3U8
        else if (url.contains(".mp4") || url.contains(".mkv")) ExtractorLinkType.VIDEO
        else INFER_TYPE,
    ) {
        this.quality = if (quality > 0) quality else Qualities.Unknown.value
        if (signCookie.isNotBlank()) this.headers = mapOf("Cookie" to signCookie)
    }
}
