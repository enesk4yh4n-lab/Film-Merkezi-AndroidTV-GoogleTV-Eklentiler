package app.filmmerkezi.tv.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.jsoup.nodes.Element

internal object CanliDiziPlayback {
    private val watchPath = Regex("^/[a-z0-9-]+\\.html$")
    private val alternate = Regex("/(?:[2-9]|[1-9]\\d+)$")
    private val embedId = Regex("[a-f0-9]{32}", RegexOption.IGNORE_CASE)
    private val marker = Regex("""\bFirePlayer\(\s*""")
    private val sitePlayerPath = Regex("/img/player/[A-Za-z0-9_-]{8,64}")
    private const val youtubeFramePath = "/wp-content/plugins/wp-fastest-cache-premium/pro/templates/youtube.html"
    private const val removedVideoPath = "/img/telif.php"

    fun options(site: SiteSpec, scope: Element, ref: ContentRef, page: String): List<SourceOption> {
        if (scope.selectFirst(".inepisode .video iframe, .inepisode .video video") == null) return emptyList()
        val base = ref.pageUrl.toHttpUrl().encodedPath
        val primary = SourceOption("${ref.id}:watch:1", ref, "Tek Parça", ref.pageUrl, "canlidizi")
        val alternatives = scope.select(".inepisode a.post-page-numbers[href], a.post-page-numbers[href]").mapNotNull { tab ->
            val url = site.catalogUrl(tab.attr("href"), page)?.toHttpUrl() ?: return@mapNotNull null
            val path = url.encodedPath.trimEnd('/')
            val part = path.removePrefix(base)
            if (!path.startsWith(base) || !alternate.matches(part) || url.query != null) return@mapNotNull null
            val index = part.substring(1)
            SourceOption("${ref.id}:watch:$index", ref, tab.text().ifBlank { "Tek Parça $index" }, url.toString(), "canlidizi")
        }
        return (listOf(primary) + alternatives).distinctBy { it.id }
    }

    suspend fun resolve(site: SiteSpec, option: SourceOption, network: WebTransport, youtube: YoutubeResolver): ResolvedSource {
        val requested = site.catalogUrl(option.content.pageUrl)?.toHttpUrl() ?: invalid()
        val page = site.catalogUrl(option.url)?.toHttpUrl() ?: invalid()
        if (option.content.siteId != site.id || option.content.kind !in setOf(ContentKind.EPISODE, ContentKind.MOVIE) ||
            !watchPath.matches(requested.encodedPath) || page.query != null || !samePost(requested.encodedPath, page.encodedPath)) invalid()
        val response = network.request(WebRequest(page.toString(), "${site.base}/"))
        val (doc, content) = CanliDiziCatalog(site).main(response.body, response.url)
        val actual = site.catalogUrl(response.url)?.toHttpUrl() ?: invalid()
        val canonical = site.catalogUrl(doc.selectFirst("link[rel=canonical]")?.attr("href").orEmpty(), response.url)?.toHttpUrl() ?: invalid()
        if (canonical.encodedPath.trimEnd('/') !in setOf(requested.encodedPath, page.encodedPath.trimEnd('/')) ||
            actual.encodedPath.trimEnd('/') != page.encodedPath.trimEnd('/')) invalid()
        val video = content.selectFirst(".inepisode .video video source[src], .inepisode .video video[src]")
        if (video != null) return media(option, video.attr("src"), response.url, emptyList(), false)
        val frame = content.selectFirst(".inepisode .video iframe") ?: unsupported("Oynatıcı bulunamadı")
        val embed = publicUrl(frame.attr("data-wpfc-original-src").ifBlank { frame.attr("data-src").ifBlank { frame.attr("src") } }, response.url)
            ?.toHttpUrl() ?: unsupported("Oynatıcı adresi okunamadı")
        if (YoutubeLinks.videoId(embed.toString()) != null) return youtube.resolve(option, embed.toString())
        if (sameOrigin(actual, embed)) {
            if (embed.encodedPath == removedVideoPath) removed()
            if (embed.encodedPath == youtubeFramePath && embed.query == null) {
                val target = "https://www.youtube.com/embed/${embed.fragment.orEmpty().substringBefore('?')}"
                if (YoutubeLinks.videoId(target) == null) unsupported("YouTube video adresi okunamadı")
                return youtube.resolve(option, target)
            }
            if (sitePlayerPath.matches(embed.encodedPath) && embed.query == null && embed.fragment == null) {
                return sitePlayer(option, actual, embed, network)
            }
        }
        val id = embed.encodedPath.trimEnd('/').substringAfterLast('/')
        val route = when (embed.host) {
            "canliplayer.com" -> "/fireplayer/video/$id"
            "hlszone.com" -> "/video/$id"
            else -> unsupported("${embed.host} oynatıcısı desteklenmiyor")
        }
        if (!embedId.matches(id) || embed.encodedPath.trimEnd('/') != route || embed.query != null) invalid()
        val embedResponse = network.request(WebRequest(embed.toString(), actual.toString()))
        if (embedResponse.url.toHttpUrl().host != embed.host || embedResponse.url.toHttpUrl().encodedPath.trimEnd('/') != route) invalid()
        val script = Literals.unpack(embedResponse.body)
        val match = marker.find(script) ?: unsupported("FirePlayer yapılandırması bulunamadı")
        val value = Literals.read(script, match.range.last + 1)
        if (value.value != id) invalid()
        val comma = script.indexOf(',', value.end)
        if (comma < 0) invalid()
        val config = Literals.read(script, comma + 1).value as? JSONObject ?: invalid()
        val fire = embed.host == "canliplayer.com"
        val origin = "https://${embed.host}"
        val api = if (fire) "$embed?do=getVideo" else "$origin/player/index.php?data=$id&do=getVideo"
        val fields = mapOf("hash" to id, "r" to "${site.base}/") + if (fire) mapOf("s" to "") else emptyMap()
        val raw = network.request(WebRequest(api, embed.toString(), "POST", fields,
            headers = mapOf("Origin" to origin, "X-Requested-With" to "XMLHttpRequest"))).body
        val data = runCatching { JSONObject(raw) }.getOrElse {
            throw DataFailure(FailureKind.PARSE, "Video yanıtı JSON biçiminde değil", "resolve")
        }
        val subs = tracks(config, embed.toString())
        fun firePlayerMedia(url: String, hls: Boolean, declaredType: StreamType? = null): ResolvedSource {
            val source = media(option, url, embed.toString(), subs, hls, declaredType)
            if (!fire || source.type != StreamType.HLS || source.url.toHttpUrl().host != "video.twimg.com") return source
            // The embed explicitly suppresses the page URL on requests to the video CDN.
            val document = HtmlData.document(embedResponse.body, embedResponse.url)
            val noReferrer = document.selectFirst("meta[name=referrer][content=no-referrer]") != null
            return if (noReferrer) source.copy(referer = "") else source
        }
        if (data.optBoolean("hls")) {
            val url = data.optString("securedLink").ifBlank { data.optString("videoSource") }
            return firePlayerMedia(url, true)
        }
        val files = data.optJSONArray("videoSources")
        if (files != null) {
            for (index in 0 until files.length()) {
                val candidate = files.optJSONObject(index) ?: continue
                val url = publicUrl(candidate.optString("file"), embed.toString()) ?: continue
                val type = when (candidate.optString("type").lowercase()) {
                    "mp4", "video/mp4" -> StreamType.MP4
                    "hls", "application/vnd.apple.mpegurl", "application/x-mpegurl" -> StreamType.HLS
                    else -> mimeType(url)
                } ?: continue
                return firePlayerMedia(url, type == StreamType.HLS, type)
            }
        }
        val nextPlayer = publicUrl(data.optString("videoSrc"), embed.toString())?.toHttpUrl()
        if (nextPlayer != null && sameOrigin(actual, nextPlayer) && nextPlayer.encodedPath == removedVideoPath) removed()
        if (data.optString("videoSrc").isNotBlank()) unsupported("İç içe oynatıcı biçimi desteklenmiyor")
        unsupported("Bu seçenek oynatılabilir medya bildirmedi")
    }

    private fun sameOrigin(page: HttpUrl, embed: HttpUrl): Boolean =
        page.scheme == embed.scheme && page.host == embed.host && page.port == embed.port

    private suspend fun sitePlayer(option: SourceOption, page: HttpUrl, embed: HttpUrl, network: WebTransport): ResolvedSource {
        val response = network.request(WebRequest(embed.toString(), page.toString()))
        val actual = response.url.toHttpUrl()
        if (!sameOrigin(embed, actual) || actual.encodedPath != embed.encodedPath || actual.query != null) invalid()
        val doc = HtmlData.document(response.body, response.url)
        if (doc.getElementById("player") == null) unsupported("CanlıDizi JW Player bulunamadı")
        val setup = doc.select("script:not([src])").firstNotNullOfOrNull { script ->
            Literals.after(script.data(), """\bjwplayer\(\s*['"]player['"]\s*\)\s*\.setup\(\s*""") as? JSONObject
        } ?: unsupported("CanlıDizi JW Player kaynak bilgisi bulunamadı")
        val type = when (setup.optString("type").lowercase()) {
            "hls" -> StreamType.HLS
            "mp4" -> StreamType.MP4
            else -> null
        }
        val sendsReferer = doc.selectFirst("meta[name=referrer][content=no-referrer]") == null
        return media(option, setup.optString("file"), response.url, tracks(setup, response.url), false, type, sendsReferer)
    }

    private fun samePost(requested: String, actual: String): Boolean = requested == actual.trimEnd('/') ||
        (actual.startsWith(requested) && alternate.matches(actual.removePrefix(requested).trimEnd('/')))

    private fun tracks(config: JSONObject, embed: String): List<Subtitle> {
        val tracks = config.optJSONArray("tracks") ?: return emptyList()
        return (0 until tracks.length()).mapNotNull { i ->
            val track = tracks.optJSONObject(i) ?: return@mapNotNull null
            if (track.optString("kind") !in setOf("captions", "subtitles")) return@mapNotNull null
            val url = publicUrl(track.optString("file").replace("\\/", "/"), embed) ?: return@mapNotNull null
            val format = if (url.toHttpUrl().encodedPath.endsWith(".srt", true)) "srt" else "vtt"
            Subtitle(url, track.optString("label", "Altyazı"), track.optString("language"), format)
        }.distinctBy { it.url }
    }

    private fun mimeType(url: String) = when (url.toHttpUrl().encodedPath.substringAfterLast('.').lowercase()) {
        "m3u8" -> StreamType.HLS
        "mp4" -> StreamType.MP4
        else -> null
    }

    private fun media(option: SourceOption, raw: String, referer: String, tracks: List<Subtitle>, hls: Boolean,
        declaredType: StreamType? = null, sendsReferer: Boolean = true): ResolvedSource {
        val url = publicUrl(raw.replace("\\/", "/"), referer)?.takeIf { it.startsWith("https://") }
            ?: unsupported("Oynatılabilir HTTPS adresi yok")
        val type = declaredType ?: if (hls) StreamType.HLS else mimeType(url) ?: unsupported("Medya biçimi tanınmadı")
        val requirements = if (type == StreamType.HLS && mimeType(url) == null) setOf("extensionless-hls") else emptySet()
        return ResolvedSource(option.id, option.label, url, type, referer = referer.takeIf { sendsReferer }.orEmpty(),
            userAgent = SiteAddresses.userAgent(referer.toHttpUrl()),
            subtitles = tracks, playbackRequirements = requirements)
    }

    private fun invalid(): Nothing = throw DataFailure(FailureKind.PARSE, "CanlıDizi oynatma seçeneği içerikle eşleşmiyor", "resolve")
    private fun removed(): Nothing = throw DataFailure(FailureKind.UNSUPPORTED, "Video site tarafından kaldırılmış", "resolve")
    private fun unsupported(message: String): Nothing = throw DataFailure(FailureKind.UNSUPPORTED, message, "resolve")
}
