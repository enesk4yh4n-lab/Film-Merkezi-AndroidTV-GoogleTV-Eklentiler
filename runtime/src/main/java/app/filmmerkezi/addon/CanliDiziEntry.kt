package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.*
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginHost
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject

class CanliDiziEntry : Plugin {
    override fun call(operation: String, payload: String, host: PluginHost): String = runBlocking {
        // The host can use another installed site's metadata when probing a resolver.
        if (operation == "describe") return@runBlocking JSONObject().put("sdk", 1).toString()
        val params = JSONObject(payload)
        val site = PluginWire.site(params.getJSONObject("site"))
        if (site.id != "p020") throw DataFailure(FailureKind.PARSE, "CanlıDizi site kimliği farklı", "plugin")
        val network = object : WebTransport {
            override suspend fun request(request: WebRequest): WebResponse {
                if (host.cancelled()) throw kotlinx.coroutines.CancellationException()
                val wire = JSONObject().put("url", request.url).put("referer", request.referer).put("method", request.method)
                    .put("fields", JSONObject(request.fields)).put("headers", JSONObject(request.headers))
                    .put("timeoutMs", request.timeoutMs).put("byteLimit", request.byteLimit)
                val response = JSONObject(host.request(wire.toString()))
                return WebResponse(response.getString("url"), response.getString("body"), response.optInt("code", 200), emptyMap())
            }
        }
        val parser = CanliDiziCatalog(site)
        val next = params.optJSONObject("next")?.let(PluginWire::cursor)
        suspend fun fetch(address: String): WebResponse {
            val page = site.catalogUrl(address) ?: throw DataFailure(FailureKind.PARSE, "CanlıDizi adresi site dışında", "request")
            return network.request(WebRequest(page, "${site.base}/"))
        }
        suspend fun detail(): Detail {
            val card = Contracts.readCard(params.getJSONObject("card"))
            if (card.ref.siteId != site.id) throw DataFailure(FailureKind.PARSE, "Başka bir sitenin kaydı", "detail")
            val page = fetch(card.ref.pageUrl)
            return parser.detail(page.body, page.url, card)
        }
        fun episode(e: Episode) = PluginWire.episode(e).apply {
            parser.explicitEpisode(e.card.title)?.let { put("verifiedNumber", JSONObject().put("season", it.season).put("number", it.number)) }
        }
        fun episodes(items: List<Episode>) = JSONArray(items.map(::episode))

        val result = when (operation) {
            "search" -> {
                val query = TextKey.clean(params.getString("query"))
                if (query.length !in 1..100) throw DataFailure(FailureKind.PARSE, "Arama 1–100 karakter olmalı", "search")
                if (next != null && (next.siteId != site.id || next.fields["query"] != query)) invalidCursor()
                val address = next?.url ?: "${site.base}/".toHttpUrl().newBuilder().addQueryParameter("s", query).build().toString()
                val page = fetch(address)
                val parsed = parser.list(page.body, page.url, next?.page ?: 1)
                PluginWire.page(parsed.copy(next = parsed.next?.copy(fields = mapOf("query" to query))))
            }
            "browse", "filtered" -> {
                val query = if (operation == "filtered") PluginWire.query(params.getJSONObject("query")) else CatalogQuery(ContentKind.valueOf(params.getString("kind")))
                PluginWire.page(browse(site, parser, query, next, ::fetch))
            }
            "detail" -> detail().let { PluginWire.detail(it).put("episodes", episodes(it.episodes)) }
            "episodes" -> JSONObject().put("episodes", episodes(detail().episodes))
            "options" -> {
                val page = fetch("${site.base}/dijital-diziler-izle")
                PluginWire.options(parser.filters(page.body, page.url))
            }
            "parseList" -> PluginWire.page(parser.list(params.getString("body"), params.getString("url")))
            "resolve" -> {
                val option = PluginWire.option(params.getJSONObject("option"))
                val youtube = YoutubeResolver { source, url ->
                    val request = JSONObject().put("option", Contracts.option(source)).put("url", url)
                    PluginWire.source(JSONObject(host.resolver("youtube", "resolve", request.toString())))
                }
                Contracts.source(CanliDiziPlayback.resolve(site, option, network, youtube))
            }
            "collections" -> JSONObject().put("cards", JSONArray())
            "trim" -> JSONObject()
            else -> throw DataFailure(FailureKind.UNSUPPORTED, "İşlem desteklenmiyor: $operation", "plugin")
        }
        result.toString()
    }

    private suspend fun browse(site: SiteSpec, parser: CanliDiziCatalog, query: CatalogQuery, next: PageCursor?,
        fetch: suspend (String) -> WebResponse): CatalogPage {
        val paths = when (query.kind) {
            ContentKind.MOVIE -> listOf("/filmler")
            ContentKind.SERIES -> listOf("/diziler", "/dijital-diziler-izle", "/dizi-arsivi")
            else -> return CatalogPage(emptyList())
        }
        val remote = mutableSetOf<String>()
        val local = mutableSetOf<String>()
        val parameters = linkedMapOf<String, String>()
        if (query.kind == ContentKind.SERIES) {
            query.year?.let { parameters["yil"] = it.toString(); remote.add("year") }
            if (query.minRating > 0) { parameters["imdb"] = query.minRating.toString(); remote.add("rating") }
            if (query.genre.isNotBlank()) { parameters["tur"] = query.genre; remote.add("genre") }
            val sort = when (query.order) {
                CatalogOrder.RATING -> "imdb"
                CatalogOrder.TITLE -> "alfabetik"
                else -> null
            }
            if (sort != null || parameters.isNotEmpty()) {
                parameters["filtrele"] = sort ?: "alfabetik"
                parameters["sirala"] = if (sort == "imdb") "DESC" else "ASC"
            }
            if (sort != null) remote.add("sort")
        }
        if (query.year != null && "year" !in remote) local.add("year")
        if (query.minRating > 0 && "rating" !in remote) local.add("rating")
        if (query.genre.isNotBlank() && "genre" !in remote) local.add("genre")
        if (query.language.isNotBlank()) local.add("language")
        if (query.order != CatalogOrder.DEFAULT && "sort" !in remote) local.add("sort")
        fun start(path: String): String = (site.base + path).toHttpUrl().newBuilder().apply {
            for ((key, value) in parameters) addQueryParameter(key, value)
        }.build().toString()

        val queue = if (next == null) paths.map(::start) else {
            if (next.siteId != site.id || next.fields["_query"] != query.signature) invalidCursor()
            val pending = next.fields["queue"]?.split('\n') ?: invalidCursor()
            if (pending.size !in 1..paths.size || pending.first() != next.url) invalidCursor()
            pending
        }
        if (queue.any { raw ->
            val url = site.catalogUrl(raw)?.toHttpUrl() ?: return@any true
            val route = url.encodedPath.trimEnd('/').replace(Regex("/page/\\d+$"), "")
            route !in paths || url.queryParameterNames != parameters.keys || parameters.any { (k, v) -> url.queryParameterValues(k) != listOf(v) }
        }) invalidCursor()
        val page = fetch(queue.first())
        val parsed = parser.list(page.body, page.url, next?.page ?: 1)
        val remaining = queue.drop(1) + listOfNotNull(parsed.next?.url)
        val cursor = remaining.firstOrNull()?.let {
            PageCursor(site.id, it, (next?.page ?: 1) + 1, mapOf("_query" to query.signature, "queue" to remaining.joinToString("\n")))
        }
        val eligible = parsed.cards.filter { it.ref.kind == query.kind }
        val cards = eligible.filter { query.accepts(it, remote) }
        val sorted = when {
            "sort" !in local -> cards
            query.order == CatalogOrder.YEAR -> cards.sortedByDescending { it.year }
            query.order == CatalogOrder.RATING -> cards.sortedByDescending { it.imdb }
            else -> cards.sortedBy { TextKey.fold(it.title) }
        }
        return CatalogPage(sorted, cursor, FilterCoverage(site.id, remote, local, omitted = eligible.size - cards.size))
    }

    private fun invalidCursor(): Nothing = throw DataFailure(FailureKind.PARSE, "CanlıDizi devam adresi bu kataloğa ait değil", "pagination")
}
