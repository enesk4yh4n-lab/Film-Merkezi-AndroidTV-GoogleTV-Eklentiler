package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.*
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

class DizipalizmEntry : Plugin {
    override fun call(operation: String, payload: String, host: PluginHost): String = runBlocking {
        if (operation == "describe") return@runBlocking JSONObject().put("sdk", 1).toString()
        val request = JSONObject(payload)
        val site = PluginWire.site(request.getJSONObject("site"))
        require(site.id == "p021")
        val catalog = DizipalizmCatalog(site)
        val next = request.optJSONObject("next")?.let(PluginWire::cursor)

        fun fetch(url: String): WebResponse {
            if (host.cancelled()) throw CancellationException()
            val expected = site.catalogUrl(url) ?: invalid()
            val wire = JSONObject().put("url", expected).put("referer", "${site.base}/")
            val response = JSONObject(host.request(wire.toString()))
            val actual = site.catalogUrl(response.getString("url")) ?: invalid()
            if (actual.trimEnd('/') != expected.trimEnd('/')) invalid()
            return WebResponse(actual, response.getString("body"), response.optInt("code", 200), emptyMap())
        }

        fun detail(): Detail {
            val card = Contracts.readCard(request.getJSONObject("card"))
            if (card.ref.siteId != site.id) invalid()
            val response = fetch(card.ref.pageUrl)
            return catalog.detail(response.body, card)
        }

        val result = when (operation) {
            "search" -> {
                val query = TextKey.clean(request.getString("query"))
                if (query.length !in 1..100) invalid()
                val url = site.base.toHttpUrl().newBuilder().encodedPath("/search").addQueryParameter("q", query).build()
                val response = fetch(url.toString())
                PluginWire.page(catalog.list(response.body, response.url))
            }
            "browse", "filtered" -> {
                val query = if (operation == "filtered") PluginWire.query(request.getJSONObject("query"))
                    else CatalogQuery(ContentKind.valueOf(request.getString("kind")))
                PluginWire.page(catalog.browse(query, next, request.optBoolean("unverifiedCandidates")) { fetch(it) })
            }
            "parseList" -> PluginWire.page(catalog.list(request.getString("body"), request.getString("url"), section = true))
            "options" -> PluginWire.options(catalog.filters(fetch(site.base + "/filmler").body, fetch(site.base + "/diziler").body))
            "detail" -> PluginWire.detail(detail())
            "episodes" -> JSONObject().put("episodes", JSONArray(detail().episodes.map(PluginWire::episode)))
            "collections" -> {
                val response = fetch(site.base + "/koleksiyonlar")
                JSONObject().put("cards", JSONArray(catalog.collections(response.body).map(Contracts::card)))
            }
            "resolve" -> {
                val option = PluginWire.option(request.getJSONObject("option"))
                if (option.content.siteId != site.id) invalid()
                val response = fetch(option.content.pageUrl)
                val choices = catalog.sources(HtmlData.document(response.body, response.url), option.content)
                val poolPrefix = site.id + "|" + TextKey.hash(option.content.pageUrl) + "|"
                val sourceId = option.id.removePrefix(poolPrefix)
                val choice = choices.singleOrNull { it.id == sourceId && it.url == option.url }
                    ?: refreshedDirectSource(option, sourceId, choices) ?: invalid()
                if (choice.state != OptionState.AVAILABLE) throw DataFailure(FailureKind.UNSUPPORTED, choice.reason, "resolve")
                val type = DizipalizmCatalog.directType(choice.url) ?: invalid()
                Contracts.source(ResolvedSource(option.id, option.label, choice.url, type, referer = response.url))
            }
            "trim" -> JSONObject()
            else -> throw DataFailure(FailureKind.UNSUPPORTED, "İşlem desteklenmiyor", "plugin")
        }
        result.toString()
    }

    private fun refreshedDirectSource(option: SourceOption, sourceId: String, choices: List<SourceOption>): SourceOption? {
        if (sourceId != option.content.id + ":" + TextKey.hash(option.url)) return null
        val selected = directHlsIdentity(option.url) ?: return null
        // A fresh signature is accepted only when the same content page explicitly publishes it.
        return choices.singleOrNull { it.state == OptionState.AVAILABLE && directHlsIdentity(it.url) == selected }
    }

    private fun directHlsIdentity(value: String): HttpUrl? {
        val url = value.toHttpUrlOrNull() ?: return null
        if (!url.isHttps || url.host != "cdn1.blueflix.top" || url.port != 443 ||
            url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty() || url.fragment != null ||
            !drakkarMasterPath.matches(url.encodedPath) || url.queryParameterValues("t").singleOrNull().isNullOrBlank()) return null
        return url.newBuilder().removeAllQueryParameters("t").build()
    }

    private companion object {
        val drakkarMasterPath = Regex("/hls/videos/[0-9]+/master\\.m3u8")
    }

    private fun invalid(): Nothing = throw DataFailure(FailureKind.PARSE, "Dizipal isteği içerikle eşleşmiyor", "plugin")
}
