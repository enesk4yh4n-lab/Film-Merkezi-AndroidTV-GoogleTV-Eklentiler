package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.Literals
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.CancellationException

internal class ArdaSporEntry : Plugin {
    override fun call(operation: String, payload: String, host: PluginHost): String {
        val request = JSONObject(payload)
        val site = request.getJSONObject("site")
        val base = site.getString("base").toHttpUrl()
        fun fetch(url: HttpUrl, referer: HttpUrl, body: JSONObject? = null, liveMedia: Boolean = false): String {
            if (host.cancelled()) throw CancellationException()
            // This broadcaster returns a long media playlist. The SDK's normal signed
            // network policy permits a bounded read for this exact playlist.
            val longPlaylist = liveMedia && url.host == "tv-trt1.medya.trt.com.tr" &&
                url.encodedPath == "/master_720.m3u8"
            val byteLimit = if (longPlaylist) 2 * 1024 * 1024 else 512 * 1024
            val requestData = JSONObject().put("url", url.toString())
                .put("referer", referer.toString()).put("byteLimit", byteLimit).put("timeoutMs", 3500)
            if (liveMedia && !longPlaylist) requestData.put("liveMedia", true)
            if (body != null) requestData.put("method", "POST").put("body", body.toString())
                .put("headers", JSONObject().put("Content-Type", "application/json")
                    .put("Origin", referer.newBuilder().encodedPath("/").query(null).build().toString().trimEnd('/')))
            val response = JSONObject(host.request(requestData.toString()))
            require(response.getInt("code") in 200..299)
            val finalUrl = checkedUrl(response.getString("url"))
            require(if (liveMedia) finalUrl.encodedPath.endsWith(".m3u8") else finalUrl == url)
            return response.getString("body").also { require(it.length <= byteLimit) }
        }
        fun streamUrl(value: String, event: Boolean = false): HttpUrl {
            val address = checkedUrl(value).also { require(it.encodedPath.endsWith(".m3u8")) }
            val list = fetch(address, base, liveMedia = true).trimStart('\uFEFF', ' ', '\r', '\n', '\t')
            require(list.startsWith("#EXTM3U") && !drm.containsMatchIn(list))
            if (event) require("#EXT-X-ENDLIST" !in list)
            return address
        }
        fun matchStream(page: HttpUrl): HttpUrl {
            val detail = Jsoup.parse(fetch(page, base), page.toString())
            val frame = page.resolve(detail.selectFirst("#playerFrame[src]")?.attr("src").orEmpty())
            require(frame != null && frame.host == base.host && frame.scheme == "https" && frame.port == 443 &&
                frame.username.isEmpty() && frame.password.isEmpty() && frame.fragment == null &&
                frame.encodedPath == "/match.php")
            val id = frame.queryParameterValues("id").singleOrNull()
            require(id != null && id.matches(Regex("[0-9]{1,16}")))
            val data = JSONObject().put("AppId", "5000").put("AppVer", "1").put("VpcVer", "1.0.12")
                .put("Language", "en").put("Token", "").put("VideoId", id)
            return streamUrl(JSONObject(fetch(matchApi, frame, data)).getString("URL").trim(), event = true)
        }
        return when (operation) {
            "describe" -> JSONObject().put("sdk", 3)
            "liveCatalog" -> {
                val listings = catalog(fetch(base, base), base)
                val channels = listings.filter { it.getString("kind") == "channel" }
                val liveMatches = listings.filter { it.getString("kind") == "match" }.take(8)
                val available = runBlocking {
                    liveMatches.chunked(4).flatMap { batch ->
                        batch.map { row ->
                            async(Dispatchers.IO) {
                                try { matchStream(row.getString("url").toHttpUrl()); row }
                                catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { null }
                            }
                        }.awaitAll().filterNotNull()
                    }
                }
                JSONObject().put("channels", JSONArray(channels + available))
            }
            "liveResolve" -> {
                val page = checkedUrl(request.getString("url")).also {
                    require(it.host == base.host && it.query == null && channelPath.matches(it.encodedPath))
                }
                val slug = page.pathSegments.last()
                if (eventSlug.containsMatchIn(slug)) {
                    return JSONObject().put("url", matchStream(page).toString()).put("referer", base.toString()).toString()
                }
                val frame = requireNotNull(base.resolve("/channel/watch/$slug"))
                val document = Jsoup.parse(fetch(frame, page), frame.toString())
                val loaders = document.select("iframe[src]").mapNotNull { element ->
                    frame.resolve(element.attr("src"))?.takeIf {
                        it.host == base.host && it.scheme == "https" && it.port == 443 &&
                            it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
                            it.encodedPath == "/loadstream.php" && it.queryParameterValues("seo") == listOf(slug) &&
                            it.queryParameterValues("id").singleOrNull()?.matches(Regex("[0-9]{1,16}")) == true
                    }
                }.distinct()
                val loader = loaders.single()
                val media = streamUrl(stream(fetch(loader, frame)))
                JSONObject().put("url", media.toString()).put("referer", base.toString())
            }
            "search", "browse", "filtered", "parseList", "collections" -> JSONObject().put("cards", JSONArray())
            "options" -> JSONObject()
            else -> error("P026: Desteklenmeyen işlem")
        }.toString()
    }

    private fun catalog(body: String, base: HttpUrl): List<JSONObject> {
        val document = Jsoup.parse(body, base.toString())
        val icon = document.selectFirst("link[rel=icon][href]")?.attr("href")?.let(base::resolve)
            ?.takeIf { it.host == base.host && it.scheme == "https" && it.port == 443 &&
                it.username.isEmpty() && it.password.isEmpty() && it.fragment == null }
        val rows = mutableListOf<JSONObject>()
        val seen = mutableSetOf<String>()
        for (item in document.select("#matchList a.match-item[data-title][data-sport]")) {
            val page = base.resolve(item.attr("href")) ?: continue
            if (page.host != base.host || page.scheme != "https" || page.port != 443 ||
                page.username.isNotEmpty() || page.password.isNotEmpty() || page.fragment != null ||
                page.query != null || !channelPath.matches(page.encodedPath)) continue
            val slug = page.pathSegments.last()
            val title = item.attr("data-title").trim()
            val group = item.attr("data-sport").trim()
            val event = group != "TV"
            if (event && (!item.hasClass("live") || !eventSlug.containsMatchIn(slug))) continue
            if (group.isEmpty() || group.length > 80 || group.any(Char::isISOControl)) continue
            if (title.isEmpty() || title.length > 160 || title.any(Char::isISOControl) || !seen.add(slug)) continue
            val key = if (slug.length > 64) "match-" + java.util.UUID.nameUUIDFromBytes(slug.toByteArray()) else slug
            rows.add(JSONObject().put("id", key).put("name", title).put("group", group)
                .put("kind", if (event) "match" else "channel").put("url", page.toString()).put("logo", icon?.toString().orEmpty()))
            if (rows.size == 128) break
        }
        return rows
    }

    private fun stream(body: String): String {
        val urls = Jsoup.parse(body).select("script:not([src])").mapNotNull { script ->
            val unpacked = Literals.unpack(script.data())
            val wrapper = Regex("""(?m)^\s*eval\(decodeURIComponent\(escape\(atob\(""").find(unpacked)
                ?: return@mapNotNull null
            val literal = Literals.read(unpacked, wrapper.range.last + 1)
            val encoded = literal.value as? String ?: return@mapNotNull null
            if (encoded.length > 131072 || !unpacked.startsWith("))))", literal.end)) return@mapNotNull null
            val data = Literals.b64(encoded)
            Literals.after(data, """^window\.config\s*=\s*\{\s*match\s*:\s*\{\s*source\s*:\s*""") as? String
        }.distinct()
        return urls.single()
    }

    private fun checkedUrl(value: String): HttpUrl = requireNotNull(value.toHttpUrlOrNull()).also {
        require(it.scheme == "https" && it.port == 443 && it.fragment == null && it.username.isEmpty() && it.password.isEmpty())
    }

    private companion object {
        val channelPath = Regex("/canli-mac/[a-z0-9-]{1,200}")
        val eventSlug = Regex("-[0-9]{4}-[0-9]{2}-[0-9]{2}$")
        val matchApi = "https://streamsport365.com/cinema".toHttpUrl()
        val drm = Regex("""METHOD=SAMPLE-AES|KEYFORMAT\s*=\s*"(?:com\.|urn:)""", RegexOption.IGNORE_CASE)
    }
}
