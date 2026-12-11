package app.filmmerkezi.addon

import app.filmmerkezi.tv.core.*
import app.filmmerkezi.tv.pluginapi.Plugin
import app.filmmerkezi.tv.pluginapi.PluginHost
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.concurrent.CancellationException

internal class SinetopyaEntry : Plugin {
    override fun call(operation: String, payload: String, host: PluginHost): String {
        if (operation == "describe") return JSONObject().put("sdk", 1).toString()
        val input = JSONObject(payload)
        val site = PluginWire.site(input.getJSONObject("site"))
        require(site.id == "p025")
        val catalog = SinetopyaCatalog(site, host)
        val cursor = input.optJSONObject("next")?.let(PluginWire::cursor)
        fun card() = Contracts.readCard(input.getJSONObject("card"))
        val result = when (operation) {
            "search" -> PluginWire.page(catalog.search(input.getString("query"), cursor))
            "browse" -> PluginWire.page(catalog.browse(CatalogQuery(ContentKind.valueOf(input.getString("kind"))), cursor))
            "filtered" -> PluginWire.page(catalog.browse(PluginWire.query(input.getJSONObject("query")), cursor))
            "detail" -> catalog.detail(card()).let { detail ->
                PluginWire.detail(detail).put("episodes", catalog.episodeJson(detail.episodes))
            }
            "episodes" -> JSONObject().put("episodes", catalog.episodeJson(catalog.detail(card()).episodes))
            "collections" -> JSONObject().put("cards", JSONArray(catalog.collections().map(Contracts::card)))
            "options" -> PluginWire.options(catalog.filters())
            "parseList" -> PluginWire.page(catalog.parseList(input.getString("body"), input.getString("url")))
            "resolve" -> catalog.resolve(PluginWire.option(input.getJSONObject("option")))
            "trim" -> JSONObject()
            else -> throw DataFailure(FailureKind.UNSUPPORTED, "P025 işlemi desteklenmiyor.", operation)
        }
        return result.toString()
    }
}

private class SinetopyaCatalog(private val site: SiteSpec, private val host: PluginHost) {
    private val root = "${site.base}/club"
    private val titlePath = Regex("""/club/(film|dizi)/([0-9]+-[a-z0-9-]+)/?""")
    private val episodePath = Regex("""(/club/dizi/[0-9]+-[a-z0-9-]+)/sezon/([0-9]+)/bolum/([0-9]+)/?""")
    private val seasonPath = Regex("""(/club/dizi/[0-9]+-[a-z0-9-]+)/sezon/([0-9]+)/?""")
    private val collectionPath = Regex("""/club/(?:listeler/[0-9]+-[a-z0-9-]+|koleksiyon/[a-z0-9-]+)/?""")
    private val yearPattern = Regex("""(?<!\d)(?:18[89]\d|19\d{2}|20\d{2}|2100)(?!\d)""")
    private val youtubeId = Regex("[A-Za-z0-9_-]{11}")
    private val imdbId = Regex("""/title/(tt[0-9]{5,})/?""")
    private data class Video(val id: String, val label: String, val language: String = "")

    fun search(query: String, next: PageCursor?): CatalogPage {
        val cleaned = TextKey.clean(query)
        if (cleaned.isBlank()) return CatalogPage(emptyList())
        val term = cleaned.take(100)
        val first = "$root/ara".toHttpUrl().newBuilder()
            .addQueryParameter("q", term).addQueryParameter("bolum", "ucretsiz").build()
        val url = cursorUrl(first, next)
        return withAccessFallback(next == null, { parseList(get(url.toString()), url.toString()) }) {
            val suggestions = "$root/api/ara-onerileri".toHttpUrl().newBuilder()
                .addQueryParameter("q", term).build()
            CatalogPage(parseCards(JSONObject(get(suggestions.toString())), suggestions = true))
        }
    }

    fun browse(query: CatalogQuery, next: PageCursor?): CatalogPage {
        if (query.kind == ContentKind.COLLECTION) return CatalogPage(collections())
        if (query.kind !in setOf(ContentKind.MOVIE, ContentKind.SERIES)) return CatalogPage(emptyList())
        val remote = mutableSetOf<String>()
        val first = root.toHttpUrl().newBuilder().apply {
            addQueryParameter("yapim", if (query.kind == ContentKind.MOVIE) "film" else "dizi")
            addQueryParameter("sirala", when (query.order) {
                CatalogOrder.YEAR -> "yil-yeni"
                CatalogOrder.RATING -> "imdb"
                CatalogOrder.TITLE -> "ad"
                CatalogOrder.DEFAULT -> "populer"
            })
            if (query.genre.isNotBlank()) {
                addQueryParameter("tur", query.genre)
                remote.add("genre")
            }
            if (query.language.isNotBlank()) {
                addQueryParameter("dil", query.language)
                remote.add("language")
            }
        }.build()
        val url = cursorUrl(first, next)
        val (page, coverage) = withAccessFallback(next == null, {
            parseList(get(url.toString()), url.toString()) to remote.toSet()
        }) {
            CatalogPage(parseCards(JSONObject(get("$root/api/ucretsiz-satir")), suggestions = false)) to emptySet()
        }
        val eligible = page.cards.filter { it.ref.kind == query.kind }
        val cards = eligible.filter { query.accepts(it, coverage) }
        val local = buildSet {
            if (query.year != null) add("year")
            if (query.minRating > 0) add("rating")
            if (query.genre.isNotBlank() && "genre" !in coverage) add("genre")
            if (query.language.isNotBlank() && "language" !in coverage) add("language")
        }
        return page.copy(cards = cards, coverage = FilterCoverage(site.id, coverage, local, omitted = eligible.size - cards.size))
    }

    fun parseList(body: String, address: String): CatalogPage {
        val url = clubUrl(address) ?: invalid("Katalog adresi geçersiz.", "catalog")
        if (body.trimStart().startsWith("{")) return CatalogPage(parseCards(JSONObject(body), url.encodedPath.endsWith("ara-onerileri")))
        val doc = Jsoup.parse(body, address)
        val data = SinetopyaPageData(doc)
        val rows = data.objects()
        val grid = rows.firstOrNull { it.opt("open") is Number && it.opt("total") is Number && it.has("children") }
        val children = data.dereference(grid?.opt("children")) as? JSONArray
        val current = url.queryParameter("sayfa")?.toIntOrNull() ?: 1
        val chunkSize = grid?.optInt("size")?.takeIf { it in 1..200 } ?: 60
        val visible = if (children != null) {
            val end = minOf(grid?.optInt("open")?.coerceAtLeast(0) ?: children.length(), children.length())
            val start = if (current > 1) (end - chunkSize).coerceAtLeast(0) else 0
            data.objects((start until minOf(end, start + chunkSize)).map(children::opt))
        } else rows
        val cards = visible.mapNotNull { row ->
            if (!Regex("""(?:^|\s)\S+_card(?:\s|$)""").containsMatchIn(row.optString("className"))) return@mapNotNull null
            val target = clubUrl(row.optString("href")) ?: return@mapNotNull null
            val match = titlePath.matchEntire(target.encodedPath) ?: return@mapNotNull null
            val fields = data.objects(listOf(row.opt("children")))
            val info = fields.firstOrNull { it.opt("title") is String && it.opt("src") is String } ?: return@mapNotNull null
            val title = info.optString("title").trim().ifBlank { return@mapNotNull null }
            val kind = if (match.groupValues[1] == "film") ContentKind.MOVIE else ContentKind.SERIES
            val meta = fields.firstOrNull { it.optString("className").contains("_meta") }?.optString("children").orEmpty()
            Card(ref(target, kind), title, poster(info.optString("src")), year = info.optInt("year").takeIf { it in 1888..2100 } ?: year(meta))
        }.distinctBy { it.ref.id }
        if (cards.isEmpty() && grid == null && !body.contains("ucretsiz-izle-baslik") && !body.contains("\"bolum\"")) {
            invalid("Sinetopya Club katalog biçimi okunamadı.", "catalog")
        }
        val more = sequenceOf(grid).plus(visible.asSequence()).mapNotNull { row ->
            val link = row?.optJSONObject("more")?.optString("href") ?: return@mapNotNull null
            val target = clubUrl(link, address) ?: return@mapNotNull null
            if (target.encodedPath != url.encodedPath || target.queryParameterValues("sayfa") != listOf((current + 1).toString()))
                return@mapNotNull null
            url.newBuilder().setQueryParameter("sayfa", (current + 1).toString()).build()
        }.firstOrNull()
        return CatalogPage(cards, more?.let { PageCursor(site.id, it.toString(), current + 1) })
    }

    fun filters(): FilterOptions {
        val doc = Jsoup.parse(get("$root?sirala=populer"), root)
        val links = doc.select("nav[aria-label=Filtreler] a[href]")
        return FilterOptions(mapOf("genre" to links.mapNotNull { filter(it, "tur") }.distinctBy { it.value },
            "language" to links.mapNotNull { filter(it, "dil") }.distinctBy { it.value }))
    }

    private fun filter(link: Element, key: String): FilterValue? {
        val url = clubUrl(link.attr("href"))?.takeIf { it.encodedPath == "/club" } ?: return null
        val value = url.queryParameter(key)?.takeIf { it.isNotBlank() } ?: return null
        val label = link.text().ifBlank { return null }
        return FilterValue(value, label)
    }

    private fun cursorUrl(first: HttpUrl, next: PageCursor?): HttpUrl {
        if (next == null) return first
        val expected = first.newBuilder().setQueryParameter("sayfa", next.page.toString()).build()
        if (next.siteId != site.id || next.page !in 2..10_000 || clubUrl(next.url) != expected)
            invalid("Katalog devam adresi bu isteğe ait değil.", "catalog")
        return expected
    }

    private fun <T> withAccessFallback(enabled: Boolean, primary: () -> T, fallback: () -> T): T = try {
        primary()
    } catch (error: DataFailure) {
        if (!enabled || error.kind !in setOf(FailureKind.ACCESS, FailureKind.PARSE)) throw error
        fallback()
    } catch (error: app.filmmerkezi.tv.pluginapi.PluginException) {
        if (!enabled || error.kind != "ACCESS" && error.httpCode !in setOf(401, 403, 429)) throw error
        fallback()
    }

    fun parseCards(data: JSONObject, suggestions: Boolean): List<Card> {
        val rows = data.optJSONArray(if (suggestions) "rows" else "cards")
            ?: invalid("Katalog yanıtında yapım listesi yok.", "catalog")
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            if (suggestions && TextKey.fold(row.optString("free")) != "ucretsiz") return@mapNotNull null
            val address = clubUrl(row.optString("href")) ?: return@mapNotNull null
            val match = titlePath.matchEntire(address.encodedPath) ?: return@mapNotNull null
            val kind = if (match.groupValues[1] == "film") ContentKind.MOVIE else ContentKind.SERIES
            val name = row.optString(if (suggestions) "name" else "title").trim()
            if (name.isBlank()) return@mapNotNull null
            val meta = row.optString(if (suggestions) "detail" else "meta")
            val year = row.optInt("year").takeIf { it in 1888..2100 } ?: year(meta)
            val genres = if (suggestions) emptyList() else meta.split('·').drop(1).map(String::trim)
                .filterNot { it.isBlank() || it == "Dizi" || Regex("""\d+ dk""").matches(it) }
            Card(ref(address, kind), name, poster(row.optString(if (suggestions) "src" else "posterSrc")),
                year = year, genres = genres)
        }.distinctBy { it.ref.id }
    }

    fun collections(): List<Card> = document("$root/listeler").select("main a[href]").mapNotNull { link ->
        val address = clubUrl(link.attr("href"))?.takeIf { collectionPath.matches(it.encodedPath) }
            ?: return@mapNotNull null
        val title = link.attr("title").trim().ifBlank { link.selectFirst("h2, h3, strong")?.text().orEmpty() }
        if (title.isBlank()) return@mapNotNull null
        Card(ref(address, ContentKind.COLLECTION), title, poster(link.selectFirst("img")?.attr("src").orEmpty()))
    }.distinctBy { it.ref.id }

    fun detail(seed: Card): Detail {
        val url = contentUrl(seed.ref)
        val page = page(url)
        val main = page.selectFirst("main") ?: invalid("Sinetopya Club sayfa içeriği alınamadı.", "detail")
        val title = main.selectFirst("h1")?.text()?.takeIf(String::isNotBlank)
            ?: invalid("Yapım başlığı bulunamadı.", "detail")
        if (seed.ref.kind == ContentKind.COLLECTION) {
            val members = main.select("a[href]").mapNotNull { link ->
                val member = clubUrl(link.attr("href")) ?: return@mapNotNull null
                if (!titlePath.matches(member.encodedPath) || member.query != null) return@mapNotNull null
                val name = link.children().asSequence().flatMap { it.getAllElements().asSequence() }
                    .firstOrNull { node -> node.classNames().any { it.endsWith("_title") } }?.text()
                    ?: link.selectFirst("h2, h3, strong")?.text()
                    ?: link.selectFirst("img[alt]")?.attr("alt")?.removePrefix("Image: ")
                    ?: return@mapNotNull null
                if (name.isBlank()) return@mapNotNull null
                val meta = link.getAllElements().firstOrNull { node -> node.classNames().any { it.endsWith("_meta") } }
                Triple(member.encodedPath, name, meta?.text()?.let(::year))
            }.distinctBy { it.first }.mapIndexed { index, member ->
                CollectionEntry(index + 1, member.second, member.third ?: 0)
            }
            if (members.isEmpty()) invalid("Koleksiyon üyeleri okunamadı.", "detail")
            return Detail(seed.copy(title = title), collectionItems = members)
        }
        val heading = main.selectFirst("h1") ?: invalid("Yapım başlığı bulunamadı.", "detail")
        val info = heading.parent() ?: main
        val schema = schema(page, url, seed.ref.kind)
        val imdbUrl = schema?.optString("sameAs").orEmpty()
        val imdbLinks = if (imdbUrl.isBlank()) info.select("a[href]") else main.select("a[href]").filter { it.attr("href") == imdbUrl }
        val imdb = imdbLinks.firstNotNullOfOrNull { link ->
            val profile = runCatching { link.attr("href").toHttpUrl() }.getOrNull() ?: return@firstNotNullOfOrNull null
            if (!profile.isHttps || profile.host !in setOf("imdb.com", "www.imdb.com")) return@firstNotNullOfOrNull null
            val id = imdbId.matchEntire(profile.encodedPath)?.groupValues?.get(1) ?: return@firstNotNullOfOrNull null
            id to link.text().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.0..10.0 }
        }
        val data = SinetopyaPageData(page)
        val series = if (seed.ref.kind == ContentKind.MOVIE) null else seriesData(data, url)
        val genres = strings(schema?.opt("genre")).ifEmpty {
            info.select("a[href*=/tur/]").eachText().distinct().ifEmpty { seed.genres }
        }
        val description = schema?.optString("description").orEmpty().ifBlank {
            main.selectFirst("[itemprop=description], [data-description]")?.text().orEmpty()
        }
        val mediaTitle = if (seed.ref.kind == ContentKind.EPISODE) seed.title else schema?.optString("name").orEmpty().ifBlank { title }
        val detailYear = year(schema?.optString("datePublished").orEmpty().ifBlank { schema?.optString("startDate").orEmpty() })
        val detailImdb = runCatching { imdbUrl.toHttpUrl() }.getOrNull()?.takeIf {
            it.isHttps && it.host in setOf("imdb.com", "www.imdb.com")
        }?.let { imdbId.matchEntire(it.encodedPath)?.groupValues?.get(1) }
        val card = seed.copy(title = mediaTitle, year = detailYear ?: seed.year,
            poster = poster(schema?.optString("image").orEmpty()).ifBlank { seed.poster },
            genres = genres, imdbId = if (seed.ref.kind == ContentKind.EPISODE) seed.imdbId else detailImdb ?: imdb?.first ?: seed.imdbId,
            imdb = imdb?.second ?: seed.imdb,
            originalTitle = if (seed.ref.kind == ContentKind.EPISODE) seed.originalTitle else
                schema?.optString("alternateName").orEmpty().ifBlank { seed.originalTitle })
        val season = if (seed.ref.kind == ContentKind.SERIES) url.encodedPath.trimEnd('/') else ""
        val seasonLinks = if (season.isEmpty()) emptyList() else main.select("a[href]").mapNotNull {
            val link = clubUrl(it.attr("href")) ?: return@mapNotNull null
            val match = seasonPath.matchEntire(link.encodedPath) ?: return@mapNotNull null
            link.takeIf { match.groupValues[1] == season && link.query == null }
        }.distinct()
        val episodes = if (season.isEmpty() || series == null) emptyList() else episodes(series, data, card)
        val duration = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?""").matchEntire(schema?.optString("duration").orEmpty())
            ?.let { (it.groupValues[1].toIntOrNull() ?: 0) * 60 + (it.groupValues[2].toIntOrNull() ?: 0) }
            ?.takeIf { it > 0 }?.let { "$it dk" }.orEmpty()
        return Detail(card, description, genres, cast = strings(schema?.opt("actor")), duration = duration,
            episodes = episodes, episodePages = seasonLinks.map(HttpUrl::toString),
            options = if (seed.ref.kind == ContentKind.SERIES) emptyList() else sources(page, data, seed.ref),
            seasons = (episodes.map { it.number.season } + seasonLinks.mapNotNull {
                it.pathSegments.lastOrNull()?.toIntOrNull()
            }).distinct().sorted())
    }

    private fun episodes(series: JSONObject, data: SinetopyaPageData, seed: Card): List<Episode> = objects(series.optJSONArray("episodes")).mapNotNull { entry ->
        val number = episodeNumber(entry) ?: return@mapNotNull null
        if (episodeVideos(entry, series, data).isEmpty()) return@mapNotNull null
        val path = basePath(contentUrl(seed.ref))
        val parent = ContentRef(site.id, site.base + path, ContentKind.SERIES)
        // The unique app reference maps to the provider's public series page and verified episode coordinates.
        val address = "${site.base}$path/sezon/${number.season}/bolum/${number.number}"
        val title = entry.optString("n").ifBlank { "${number.season}. Sezon ${number.number}. Bölüm" }
        val card = Card(ContentRef(site.id, address, ContentKind.EPISODE), title, seed.poster,
            episodeNumber = number, seriesRef = parent)
        Episode(card, parent, number)
    }.distinctBy { it.number }.sortedWith(compareBy({ it.number.season }, { it.number.number }))

    fun episodeJson(episodes: List<Episode>) = JSONArray(episodes.map { episode ->
        PluginWire.episode(episode).put("verifiedNumber", JSONObject()
            .put("season", episode.number.season).put("number", episode.number.number))
    })

    private fun sources(page: Element, data: SinetopyaPageData, content: ContentRef): List<SourceOption> {
        val url = contentUrl(content)
        val videos = when (content.kind) {
            ContentKind.MOVIE -> {
                val id = mediaId(url)
                val result = mutableListOf<Video>()
                fun add(candidate: JSONObject, inPlayer: Boolean) {
                    val watched = data.dereference(candidate.opt("watched")) as? JSONObject ?: return
                    if (watched.optString("kind") != "film" || watched.optString("tmdbId") != id) return
                    val source = data.dereference(candidate.opt("source")) as? JSONObject ?: return
                    if (!source.optBoolean("playsInApp", inPlayer)) return
                    val key = source.optString("youtubeVideoId").takeIf(youtubeId::matches) ?: return
                    val language = when (source.optString("audioOption")) {
                        "tr_dub" -> "Türkçe Dublaj"
                        "tr_sub" -> "Türkçe Altyazılı"
                        else -> ""
                    }
                    result.add(Video(key, source.optString("name").ifBlank { source.optString("channelName", "YouTube") }, language))
                }
                for (entry in data.objects()) {
                    if (entry.optString("emphasis") == "page") add(entry, false)
                    if (youtubeId.matches(entry.optString("first"))) {
                        val group = data.dereference(entry.opt("sources")) as? JSONArray ?: continue
                        for (index in 0 until group.length()) {
                            val candidate = data.dereference(group.opt(index)) as? JSONObject ?: continue
                            add(candidate, true)
                        }
                    }
                }
                if (result.isNotEmpty()) result else page.select("main a[href*=izle=]").mapNotNull { link ->
                    val target = clubUrl(link.attr("href"), content.pageUrl) ?: return@mapNotNull null
                    if (target.encodedPath.trimEnd('/') != url.encodedPath.trimEnd('/') ||
                        target.queryParameterNames != setOf("izle")) return@mapNotNull null
                    target.queryParameterValues("izle").singleOrNull()?.takeIf(youtubeId::matches)?.let { Video(it, "YouTube") }
                }
            }
            ContentKind.EPISODE -> {
                val match = episodePath.matchEntire(url.encodedPath) ?: return emptyList()
                val series = seriesData(data, url) ?: return emptyList()
                val number = EpisodeNumber(match.groupValues[2].toInt(), match.groupValues[3].toInt())
                val episode = objects(series.optJSONArray("episodes")).firstOrNull { episodeNumber(it) == number }
                    ?: return emptyList()
                episodeVideos(episode, series, data)
            }
            else -> emptyList()
        }
        return videos.distinctBy { it.id }.map { video ->
            val label = listOf(video.label, video.language).filter(String::isNotBlank).joinToString(" · ")
            SourceOption("${content.id}:${video.id}", content, label, "https://www.youtube.com/watch?v=${video.id}", "youtube")
        }
    }

    fun resolve(option: SourceOption): JSONObject {
        val url = contentUrl(option.content)
        val page = page(url)
        val source = sources(page, SinetopyaPageData(page), option.content).singleOrNull { it.url == option.url }
            ?: invalid("Kaynak seçili yapımın sayfasında doğrulanamadı.", "resolve")
        val args = JSONObject().put("option", Contracts.option(option)).put("url", source.url)
        return JSONObject(host.resolver("component-youtube", "resolve", args.toString()))
    }

    private fun document(url: String): Element {
        val document = Jsoup.parse(get(url), url)
        return document.selectFirst("main") ?: invalid("Sinetopya Club sayfa içeriği alınamadı.", "detail")
    }

    private fun page(url: HttpUrl): Element {
        val address = url.newBuilder().encodedPath(basePath(url)).build().toString()
        return Jsoup.parse(get(address), address)
    }

    private fun basePath(url: HttpUrl): String = (episodePath.matchEntire(url.encodedPath)
        ?: seasonPath.matchEntire(url.encodedPath))?.groupValues?.get(1) ?: url.encodedPath.trimEnd('/')

    private fun mediaId(url: HttpUrl): String = titlePath.matchEntire(basePath(url))?.groupValues?.get(2)
        ?.substringBefore('-').orEmpty()

    private fun seriesData(data: SinetopyaPageData, url: HttpUrl): JSONObject? = data.objects().firstOrNull {
        it.optString("tmdbId") == mediaId(url) && it.optJSONArray("episodes") != null && it.optJSONArray("channels") != null
    }

    private fun episodeNumber(row: JSONObject): EpisodeNumber? = runCatching {
        EpisodeNumber(row.getInt("s"), row.getInt("e"))
    }.getOrNull()

    private fun episodeVideos(row: JSONObject, series: JSONObject, data: SinetopyaPageData): List<Video> =
        objects(data.dereference(row.opt("x")) as? JSONArray).mapNotNull { source ->
            val key = source.optString("v").takeIf(youtubeId::matches) ?: return@mapNotNull null
            val channel = series.optJSONArray("channels")?.optJSONObject(source.optInt("c", -1))
            Video(key, channel?.optString("name").orEmpty().ifBlank { "YouTube" })
        }

    private fun schema(page: Element, url: HttpUrl, kind: ContentKind): JSONObject? {
        val type = if (kind == ContentKind.MOVIE) "Movie" else "TVSeries"
        return page.select("script[type=application/ld+json]").asSequence().flatMap { script ->
            val item = runCatching { org.json.JSONTokener(script.data()).nextValue() }.getOrNull()
            when (item) {
                is JSONObject -> (listOf(item) + objects(item.optJSONArray("@graph"))).asSequence()
                is JSONArray -> objects(item).asSequence()
                else -> emptySequence()
            }
        }.firstOrNull { candidate ->
            if (type !in strings(candidate.opt("@type"))) return@firstOrNull false
            val target = clubUrl(candidate.optString("url")) ?: return@firstOrNull false
            val id = mediaId(url)
            id.isNotBlank() && mediaId(target) == id &&
                basePath(target).startsWith(if (kind == ContentKind.MOVIE) "/club/film/" else "/club/dizi/")
        }
    }

    private fun strings(value: Any?): List<String> {
        val items = if (value is JSONArray) (0 until value.length()).map { value.opt(it) } else listOf(value)
        return items.mapNotNull {
            when (it) { is String -> it; is JSONObject -> it.optString("name"); else -> null }
        }.map(String::trim).filter(String::isNotEmpty)
    }

    private fun objects(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull(array::optJSONObject)

    private fun get(url: String): String {
        if (host.cancelled()) throw CancellationException()
        val request = JSONObject().put("url", url).put("referer", "$root/")
            .put("method", "GET").put("byteLimit", 2_097_152)
        val reply = JSONObject(host.request(request.toString()))
        val code = reply.optInt("code", 200)
        if (code !in 200..299) {
            val kind = if (code in setOf(401, 403, 429)) FailureKind.ACCESS else FailureKind.HTTP
            throw DataFailure(kind, "Sinetopya Club HTTP $code", "request", code)
        }
        if (site.catalogUrl(reply.getString("url")) == null) invalid("Beklenmeyen yönlendirme.", "request")
        return reply.getString("body")
    }

    private fun contentUrl(content: ContentRef): HttpUrl {
        if (content.siteId != site.id) invalid("İçerik farklı bir siteye ait.", "detail")
        val address = clubUrl(content.pageUrl)?.takeIf { it.query == null }
            ?: invalid("Geçersiz yapım adresi.", "detail")
        val valid = when (content.kind) {
            ContentKind.MOVIE -> titlePath.matches(address.encodedPath) && address.encodedPath.startsWith("/club/film/")
            ContentKind.SERIES -> address.encodedPath.startsWith("/club/dizi/") &&
                (titlePath.matches(address.encodedPath) || seasonPath.matches(address.encodedPath))
            ContentKind.EPISODE -> episodePath.matches(address.encodedPath)
            ContentKind.COLLECTION -> collectionPath.matches(address.encodedPath)
        }
        if (!valid) invalid("Yapım türü adresle uyuşmuyor.", "detail")
        return address
    }

    private fun clubUrl(value: String, page: String = "$root/"): HttpUrl? {
        val path = when {
            value == "/" -> "/club"
            value.startsWith("/?") -> "/club" + value.drop(1)
            value.startsWith("/film/") || value.startsWith("/dizi/") || value.startsWith("/ara?") -> "/club$value"
            else -> value
        }
        return site.catalogUrl(path, page)?.toHttpUrl()
    }

    private fun ref(url: HttpUrl, kind: ContentKind) =
        ContentRef(site.id, url.newBuilder().query(null).build().toString().trimEnd('/'), kind)

    private fun poster(value: String): String {
        val path = if (value.startsWith('/')) value else runCatching { value.toHttpUrl() }.getOrNull()
            ?.takeIf { it.isHttps && it.host == "image.tmdb.org" }?.encodedPath.orEmpty()
        val file = Regex("""/t/p/(?:poster|original|w[0-9]+)/([A-Za-z0-9_-]+\.(?:jpg|png|webp))""").matchEntire(path)
            ?.groupValues?.get(1) ?: return ""
        return "https://image.tmdb.org/t/p/w342/$file"
    }

    private fun year(value: String): Int? = yearPattern.find(value)?.value?.toIntOrNull()
    private fun invalid(message: String, stage: String): Nothing = throw DataFailure(FailureKind.PARSE, message, stage)
}
