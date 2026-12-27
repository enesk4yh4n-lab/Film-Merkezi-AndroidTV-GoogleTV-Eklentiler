package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.Literals
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginHost
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.Locale
import java.util.concurrent.CancellationException

/** C001 reads the publisher's entry link; no numeric site address is compiled in. */
internal class C001Entry : Plugin {
    private var target: HttpUrl? = null
    private var discoveredAt = 0L

    override fun call(operation: String, payload: String, host: PluginHost): String {
        val input = JSONObject(payload)
        val entry = input.getJSONObject("site").getString("base").toHttpUrl()
        require(entry.scheme == "https" && entry.host == "ardaspor.live")
        fun read(url: HttpUrl, referer: HttpUrl, media: Boolean = false): String {
            if (host.cancelled()) throw CancellationException("C001: İptal edildi")
            val request = JSONObject().put("url", url.toString()).put("referer", referer.toString())
                .put("byteLimit", if (media) 1048576 else 2097152).put("timeoutMs", 10000)
            // Known media families use the signed shared policy and preserve the
            // current site's Referer. Other public live hosts use the generic SDK path.
            if (media && !Regex("[a-z0-9-]+\\.ardaspor[0-9]+\\.top").matches(url.host)) request.put("liveMedia", true)
            val result = try { JSONObject(host.request(request.toString())) }
                catch (failure: Exception) { throw IllegalStateException("C001: Ağ isteği başarısız (${url.host}${url.encodedPath}): ${failure.message}", failure) }
            require(result.getInt("code") in 200..299) { "C001: Sunucu HTTP ${result.optInt("code")}" }
            require(result.getString("url").toHttpUrl() == url) { "C001: Beklenmeyen yönlendirme" }
            if (host.cancelled()) throw CancellationException("C001: İptal edildi")
            return result.getString("body")
        }
        fun origin(fresh: Boolean = false): HttpUrl {
            val age = System.nanoTime() / 1000000 - discoveredAt
            if (!fresh && target != null && age in 0..299999) return target!!
            val next = entryOrigin(read(entry, entry), entry)
            target = next; discoveredAt = System.nanoTime() / 1000000
            return next
        }
        return when (operation) {
            "describe" -> JSONObject().put("sdk", 3)
            "liveCatalog" -> {
                val base = origin()
                JSONObject().put("channels", JSONArray(catalog(read(base, entry), base, entry)))
            }
            "liveResolve" -> {
                val page = input.getString("url").toHttpUrl()
                require(page.scheme == entry.scheme && page.host == entry.host && page.port == 443 &&
                    page.username.isEmpty() && page.password.isEmpty() && page.query == null && page.fragment == null &&
                    channelPath.matches(page.encodedPath)) { "C001: Yayın kimliği geçersiz" }
                val base = origin(fresh = true)
                val slug = page.pathSegments.last()
                val watch = base.resolve("/channel/watch/$slug")!!
                val document = Jsoup.parse(read(watch, base), watch.toString())
                val loaders = document.select("iframe").mapNotNull { frame ->
                    val value = frame.attr("data-frame-src").ifEmpty { frame.attr("src") }
                    watch.resolve(value)?.takeIf { url ->
                        sameOrigin(url, base) && url.encodedPath == "/loadstream.php" && url.fragment == null &&
                            url.queryParameterValues("seo") == listOf(slug) &&
                            url.queryParameterValues("id").singleOrNull()?.matches(Regex("[0-9]{1,16}")) == true
                    }
                }.distinct()
                require(loaders.size == 1) { "C001: Seçilen kanalın oynatıcısı doğrulanamadı" }
                val media = stream(read(loaders.single(), watch)).toHttpUrl()
                require(media.scheme == "https" && media.port == 443 && media.username.isEmpty() &&
                    media.password.isEmpty() && media.fragment == null && media.encodedPath.endsWith(".m3u8")) { "C001: Geçersiz yayın adresi: $media" }
                // The live-media request is scoped to the signed, stable entry origin.
                val mediaReferer = if (Regex("[a-z0-9-]+\\.ardaspor[0-9]+\\.top").matches(media.host)) base else entry
                val playlist = read(media, mediaReferer, true).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
                require(playlist.startsWith("#EXTM3U")) { "C001: HLS yayın yanıtı alınamadı" }
                require(!Regex("METHOD=SAMPLE-AES|KEYFORMAT\\s*=\\s*\"(?:com\\.|urn:)", RegexOption.IGNORE_CASE)
                    .containsMatchIn(playlist)) { "C001: Desteklenmeyen DRM" }
                JSONObject().put("url", media.toString()).put("referer", base.toString())
            }
            "search", "browse", "filtered", "parseList", "collections" -> JSONObject().put("cards", JSONArray())
            "options" -> JSONObject()
            else -> error("C001: Desteklenmeyen işlem")
        }.toString()
    }

    internal fun entryOrigin(body: String, entry: HttpUrl): HttpUrl {
        require(body.length <= 2097152)
        val document = Jsoup.parse(body, entry.toString())
        if (document.selectFirst("#matchList") != null) return entry
        val candidates = document.select("a[href]").filter { a ->
            a.text().replace('İ', 'i').lowercase(Locale.ROOT).replace('ı', 'i').replace('ş', 's').replace('ç', 'c')
                .replace(Regex("\\s+"), " ").contains("canli mac girisi")
        }.mapNotNull { entry.resolve(it.attr("href")) }.filter { url ->
            url.scheme == "https" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
                url.encodedPath == "/" && url.query == null && url.fragment == null &&
                (Regex("ardaspor[0-9]+\\.top").matches(url.host) || Regex("selcuksporizle[0-9]+\\.online").matches(url.host))
        }.distinct()
        require(candidates.size == 1) { "C001: Güncel canlı maç giriş adresi doğrulanamadı" }
        return candidates.single()
    }

    internal fun catalog(body: String, base: HttpUrl, entry: HttpUrl): List<JSONObject> {
        require(body.length <= 2097152)
        val document = Jsoup.parse(body, base.toString())
        val logo = document.selectFirst("link[rel~=icon][href]")?.attr("href")?.let(base::resolve)
            ?.takeIf { sameOrigin(it, base) }?.toString() ?: entry.resolve("/ardaspor-favicon.ico").toString()
        val seen = mutableSetOf<String>()
        return document.select("#matchList a.match-item[data-title][data-sport]").mapNotNull { a ->
            val url = base.resolve(a.attr("href")) ?: return@mapNotNull null
            if (!sameOrigin(url, base) || url.query != null || url.fragment != null || !channelPath.matches(url.encodedPath)) return@mapNotNull null
            val title = a.attr("data-title").trim(); val group = a.attr("data-sport").trim()
            if (title.isBlank() || title.length > 160 || group.isBlank() || group.length > 80 ||
                (title + group).any(Char::isISOControl) || (group != "TV" && !a.hasClass("live"))) return@mapNotNull null
            val slug = url.pathSegments.last()
            if (!seen.add(slug)) return@mapNotNull null
            val id = if (slug.length <= 64) slug else "match-" + java.util.UUID.nameUUIDFromBytes(slug.toByteArray(Charsets.UTF_8))
            JSONObject().put("id", id).put("name", title).put("group", group)
                .put("kind", if (group == "TV") "channel" else "match").put("logo", logo)
                .put("url", entry.resolve(url.encodedPath).toString())
        }.sortedBy { if (it.getString("kind") == "channel") 0 else 1 }.take(128)
    }

    internal fun stream(body: String): String {
        val sources = Jsoup.parse(body).select("script:not([src])").mapNotNull { script ->
            val data = Literals.unpack(script.data())
            val wrapper = Regex("""(?m)^\s*eval\(decodeURIComponent\(escape\(atob\(""").find(data) ?: return@mapNotNull null
            val literal = Literals.read(data, wrapper.range.last + 1)
            val encoded = literal.value as? String ?: return@mapNotNull null
            require(encoded.length <= 131072 && data.substring(literal.end).trim().matches(Regex("\\)\\)\\)\\);?"))) { "C001: Oynatıcı veri sarmalayıcısı değişmiş" }
            Literals.after(Literals.b64(encoded), """^window\.config\s*=\s*\{\s*match\s*:\s*\{\s*source\s*:\s*""") as? String
        }.distinct()
        require(sources.size == 1) { "C001: Yayın adresi bulunamadı" }
        return sources.single()
    }

    private fun sameOrigin(url: HttpUrl, base: HttpUrl) = url.scheme == "https" && url.host == base.host &&
        url.port == 443 && url.username.isEmpty() && url.password.isEmpty()
    private val channelPath = Regex("/canli-mac/[a-z0-9-]{1,200}")
}
